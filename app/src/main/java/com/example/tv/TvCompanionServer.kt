package com.example.tv

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import com.example.browser.LocalStreamProxy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

private const val TV_TAG = "TvCompanionServer"
const val KODI_PACKAGE_NAME = "org.xbmc.kodi"

data class TvCompanionStatus(
    val isRunning: Boolean = false,
    val port: Int = TvCompanionClient.DEFAULT_PORT,
    val localIp: String? = null,
    val kodiInstalled: Boolean = false,
    val overlayGranted: Boolean = false,
    val lastEvent: String = "Idle"
)

/**
 * Lightweight LAN-only HTTP server running inside [TvCompanionService] on Android TV / Shield TV.
 * Allows CastBeam on your phone to remotely wake Kodi when Kodi isn't open yet.
 */
object TvCompanionServer {

    private val executor = Executors.newCachedThreadPool()

    @Volatile
    private var serverSocket: ServerSocket? = null

    private val _status = MutableStateFlow(TvCompanionStatus())
    val status: StateFlow<TvCompanionStatus> = _status.asStateFlow()

    fun refreshDeviceStatus(context: Context) {
        val kodiInstalled = findKodiLaunchIntent(context) != null
        val overlayGranted = Settings.canDrawOverlays(context)
        val localIp = LocalStreamProxy.getLocalWifiIpv4()
        _status.update {
            it.copy(
                localIp = localIp,
                kodiInstalled = kodiInstalled,
                overlayGranted = overlayGranted
            )
        }
    }

    @Synchronized
    fun start(context: Context) {
        val appContext = context.applicationContext
        refreshDeviceStatus(appContext)
        val existing = serverSocket
        if (existing != null && !existing.isClosed) {
            _status.update { it.copy(isRunning = true) }
            return
        }
        try {
            val socket = ServerSocket(
                TvCompanionClient.DEFAULT_PORT,
                16,
                InetAddress.getByName("0.0.0.0")
            )
            serverSocket = socket
            _status.update {
                it.copy(
                    isRunning = true,
                    port = socket.localPort,
                    localIp = LocalStreamProxy.getLocalWifiIpv4(),
                    lastEvent = "Listening on port ${socket.localPort}"
                )
            }
            executor.execute { acceptLoop(appContext, socket) }
            Log.d(TV_TAG, "Companion server listening on port ${socket.localPort}")
        } catch (t: Throwable) {
            Log.w(TV_TAG, "Failed to start TV companion server", t)
            _status.update {
                it.copy(
                    isRunning = false,
                    lastEvent = t.localizedMessage ?: "Failed to bind port ${TvCompanionClient.DEFAULT_PORT}"
                )
            }
        }
    }

    @Synchronized
    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        _status.update {
            it.copy(
                isRunning = false,
                lastEvent = "Stopped"
            )
        }
    }

    fun launchKodi(context: Context): Pair<Boolean, String?> {
        val appContext = context.applicationContext
        refreshDeviceStatus(appContext)
        val intent = findKodiLaunchIntent(appContext)
            ?: return false to "Kodi is not installed on this Android TV device."

        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        )

        return try {
            appContext.startActivity(intent)
            val note = if (!Settings.canDrawOverlays(appContext)) {
                "Launch requested (grant Display over other apps if Kodi stays in the background)"
            } else {
                "Launched Kodi"
            }
            _status.update { it.copy(lastEvent = note) }
            true to null
        } catch (t: Throwable) {
            val msg = "Could not open Kodi: enable Display over other apps for CastBeam on TV."
            _status.update { it.copy(lastEvent = msg) }
            Log.w(TV_TAG, "Failed launching Kodi", t)
            false to msg
        }
    }

    fun findKodiLaunchIntent(context: Context): Intent? {
        val pm = context.packageManager
        return pm.getLeanbackLaunchIntentForPackage(KODI_PACKAGE_NAME)
            ?: pm.getLaunchIntentForPackage(KODI_PACKAGE_NAME)
    }

    private fun isPrivateClient(addr: InetAddress?): Boolean {
        if (addr == null) return false
        return addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress
    }

    private fun acceptLoop(appContext: Context, socket: ServerSocket) {
        while (!socket.isClosed) {
            try {
                val client = socket.accept()
                if (!isPrivateClient(client.inetAddress)) {
                    runCatching { client.close() }
                    continue
                }
                executor.execute { handleClient(appContext, client) }
            } catch (_: Exception) {
                break
            }
        }
    }

    private fun handleClient(appContext: Context, socket: Socket) {
        socket.use { sock ->
            try {
                sock.soTimeout = 5_000
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val path = parts[1].substringBefore('?')
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }

                val out = BufferedOutputStream(sock.getOutputStream(), 4 * 1024)
                when (path) {
                    "/ping" -> {
                        refreshDeviceStatus(appContext)
                        val snap = _status.value
                        val body = JSONObject()
                            .put("ok", true)
                            .put("app", "CastBeam TV Companion")
                            .put("kodiInstalled", snap.kodiInstalled)
                            .put("overlayGranted", snap.overlayGranted)
                            .toString()
                        writeJson(out, 200, "OK", body)
                    }
                    "/launch-kodi" -> {
                        val (ok, err) = launchKodi(appContext)
                        val body = JSONObject()
                            .put("ok", ok)
                            .put("launched", ok)
                        if (err != null) body.put("error", err)
                        writeJson(out, if (ok) 200 else 500, if (ok) "OK" else "Error", body.toString())
                    }
                    else -> {
                        val body = JSONObject()
                            .put("ok", false)
                            .put("error", "Not found")
                            .toString()
                        writeJson(out, 404, "Not Found", body)
                    }
                }
            } catch (_: Exception) {
                // Ignore transient socket disconnects
            }
        }
    }

    private fun writeJson(out: BufferedOutputStream, code: Int, message: String, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 $code $message\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.ISO_8859_1))
        out.write(bytes)
        out.flush()
    }
}
