package com.example.tv

import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.example.BuildConfig
import com.example.browser.LocalStreamProxy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

private const val TV_TAG = "TvCompanionServer"
const val KODI_PACKAGE_NAME = "org.xbmc.kodi"
const val CASTBEAM_TV_SERVICE_TYPE = "_castbeam-tv._tcp."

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
 * Supports both:
 *  - Built-in CastBeam TV player (`/play`, `/pause`, `/seek`, `/volume`, `/stop`, `/status`)
 *  - Remote Kodi wake-up (`/launch-kodi`)
 *
 * Also advertises itself over mDNS (`_castbeam-tv._tcp.`) so phones discover it automatically.
 */
object TvCompanionServer {

    private val executor = Executors.newCachedThreadPool()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var nsdManager: NsdManager? = null

    @Volatile
    private var nsdRegistrationListener: NsdManager.RegistrationListener? = null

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
            registerMdnsService(appContext, existing.localPort)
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
            registerMdnsService(appContext, socket.localPort)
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
        unregisterMdnsService()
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

    fun openBuiltInPlayer(
        context: Context,
        streamUrl: String,
        title: String,
        startTimeMs: Long = 0L,
        httpReferer: String? = null,
        httpUserAgent: String? = null,
        httpCookies: String? = null
    ): Pair<Boolean, String?> {
        val appContext = context.applicationContext
        val cleanedUrl = streamUrl.trim()
        if (cleanedUrl.isEmpty()) return false to "Missing stream URL."

        val displayTitle = title.trim().ifBlank { "Cast Stream" }
        val intent = TvPlayerActivity.createIntent(
            context = appContext,
            streamUrl = cleanedUrl,
            title = displayTitle,
            startTimeMs = startTimeMs,
            httpReferer = httpReferer,
            httpUserAgent = httpUserAgent,
            httpCookies = httpCookies
        )
        TvPlayerManager.prepareForIncomingPlay(cleanedUrl, displayTitle, startTimeMs)
        return try {
            appContext.startActivity(intent)
            _status.update { it.copy(lastEvent = "Playing: $displayTitle") }
            true to null
        } catch (t: Throwable) {
            TvPlayerManager.stop(closedByUser = false)
            val msg = "Could not open CastBeam TV Player: enable Display over other apps on TV."
            _status.update { it.copy(lastEvent = msg) }
            Log.w(TV_TAG, "Failed opening TvPlayerActivity", t)
            false to msg
        }
    }

    fun findKodiLaunchIntent(context: Context): Intent? {
        val pm = context.packageManager
        return pm.getLeanbackLaunchIntentForPackage(KODI_PACKAGE_NAME)
            ?: pm.getLaunchIntentForPackage(KODI_PACKAGE_NAME)
    }

    private fun friendlyDeviceName(): String {
        val model = Build.MODEL.orEmpty().trim()
        return if (model.isNotBlank()) "CastBeam TV ($model)" else "CastBeam TV"
    }

    private fun registerMdnsService(appContext: Context, port: Int) {
        if (nsdRegistrationListener != null) return
        val manager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdManager = manager

        val serviceInfo = NsdServiceInfo().apply {
            serviceName = friendlyDeviceName()
            serviceType = CASTBEAM_TV_SERVICE_TYPE
            setPort(port)
            setAttribute("fn", friendlyDeviceName())
            setAttribute("player", "libvlc")
            setAttribute("v", BuildConfig.VERSION_NAME)
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(info: NsdServiceInfo?, errorCode: Int) {
                Log.w(TV_TAG, "CastBeam TV mDNS registration failed code=$errorCode")
                nsdRegistrationListener = null
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo?, errorCode: Int) {
                Log.d(TV_TAG, "CastBeam TV mDNS unregistration failed code=$errorCode")
            }

            override fun onServiceRegistered(info: NsdServiceInfo?) {
                Log.d(TV_TAG, "CastBeam TV mDNS registered as ${info?.serviceName}")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo?) {
                Log.d(TV_TAG, "CastBeam TV mDNS unregistered")
            }
        }

        nsdRegistrationListener = listener
        try {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (t: Throwable) {
            nsdRegistrationListener = null
            Log.w(TV_TAG, "Failed registering CastBeam TV mDNS service", t)
        }
    }

    private fun unregisterMdnsService() {
        val listener = nsdRegistrationListener ?: return
        val manager = nsdManager
        nsdRegistrationListener = null
        if (manager != null) {
            runCatching { manager.unregisterService(listener) }
        }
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
                sock.soTimeout = 6_000
                val input = BufferedInputStream(sock.getInputStream(), 8 * 1024)
                val requestLine = readAsciiLine(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val path = parts[1].substringBefore('?')

                var contentLength = 0
                while (true) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = line.substringAfter(':').trim().toIntOrNull()
                            ?.coerceIn(0, 64 * 1024) ?: 0
                    }
                }

                val requestBody = if (contentLength > 0) {
                    val buf = ByteArray(contentLength)
                    var offset = 0
                    while (offset < contentLength) {
                        val read = input.read(buf, offset, contentLength - offset)
                        if (read <= 0) break
                        offset += read
                    }
                    String(buf, 0, offset, Charsets.UTF_8)
                } else {
                    ""
                }

                val out = BufferedOutputStream(sock.getOutputStream(), 4 * 1024)
                when (path) {
                    "/ping" -> {
                        refreshDeviceStatus(appContext)
                        val snap = _status.value
                        val body = JSONObject()
                            .put("ok", true)
                            .put("app", "CastBeam TV Companion")
                            .put("deviceName", friendlyDeviceName())
                            .put("supportsPlayer", true)
                            .put("kodiInstalled", snap.kodiInstalled)
                            .put("overlayGranted", snap.overlayGranted)
                            .toString()
                        writeJson(out, 200, "OK", body)
                    }

                    "/status" -> {
                        val ps = TvPlayerManager.state.value
                        val body = JSONObject()
                            .put("ok", true)
                            .put("active", ps.isActive)
                            .put("phase", ps.phase.name)
                            .put("title", ps.title)
                            .put("positionMs", ps.positionMs)
                            .put("durationMs", ps.durationMs)
                            .put("isSeekable", ps.isSeekable)
                            .put("isLive", ps.isLive)
                            .put("volume", ps.volume)
                        if (!ps.errorMessage.isNullOrBlank()) {
                            body.put("error", ps.errorMessage)
                        }
                        writeJson(out, 200, "OK", body.toString())
                    }

                    "/play" -> {
                        val json = runCatching { JSONObject(requestBody) }.getOrNull()
                        val url = json?.optString("url").orEmpty().trim()
                        val title = json?.optString("title").orEmpty().trim()
                        val startTimeMs = json?.optLong("startTimeMs", 0L) ?: 0L
                        val referer = json?.optString("referer")?.takeIf { it.isNotBlank() }
                        val userAgent = json?.optString("userAgent")?.takeIf { it.isNotBlank() }
                        val cookies = json?.optString("cookies")?.takeIf { it.isNotBlank() }
                        val (ok, err) = openBuiltInPlayer(
                            appContext,
                            url,
                            title,
                            startTimeMs,
                            referer,
                            userAgent,
                            cookies
                        )
                        val body = JSONObject()
                            .put("ok", ok)
                            .put("playing", ok)
                        if (err != null) body.put("error", err)
                        writeJson(out, if (ok) 200 else 500, if (ok) "OK" else "Error", body.toString())
                    }

                    "/pause" -> {
                        val json = runCatching {
                            if (requestBody.isNotBlank()) JSONObject(requestBody) else null
                        }.getOrNull()
                        val isPlaying = if (json != null && json.has("playing")) {
                            val target = json.optBoolean("playing", true)
                            TvPlayerManager.setPlaying(target)
                            target
                        } else {
                            TvPlayerManager.togglePlayPause()
                        }
                        val body = JSONObject()
                            .put("ok", true)
                            .put("isPlaying", isPlaying)
                            .toString()
                        writeJson(out, 200, "OK", body)
                    }

                    "/seek" -> {
                        val json = runCatching { JSONObject(requestBody) }.getOrNull()
                        val posMs = json?.optLong("positionMs", -1L) ?: -1L
                        if (posMs < 0L) {
                            writeJson(
                                out,
                                400,
                                "Bad Request",
                                JSONObject().put("ok", false).put("error", "Missing positionMs").toString()
                            )
                        } else {
                            TvPlayerManager.seekTo(posMs)
                            writeJson(out, 200, "OK", JSONObject().put("ok", true).toString())
                        }
                    }

                    "/volume" -> {
                        val json = runCatching { JSONObject(requestBody) }.getOrNull()
                        val vol = json?.optInt("volume", -1) ?: -1
                        if (vol !in 0..100) {
                            writeJson(
                                out,
                                400,
                                "Bad Request",
                                JSONObject().put("ok", false).put("error", "Invalid volume").toString()
                            )
                        } else {
                            TvPlayerManager.setVolume(vol)
                            writeJson(
                                out,
                                200,
                                "OK",
                                JSONObject().put("ok", true).put("volume", vol).toString()
                            )
                        }
                    }

                    "/stop" -> {
                        TvPlayerManager.stop(closedByUser = true)
                        _status.update { it.copy(lastEvent = "Stopped playback") }
                        writeJson(out, 200, "OK", JSONObject().put("ok", true).toString())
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

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
            }
            if (b == '\n'.code) {
                return baos.toString("ISO-8859-1")
            }
            if (b != '\r'.code) {
                baos.write(b)
                if (baos.size() > 8 * 1024) break
            }
        }
        return baos.toString("ISO-8859-1")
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
