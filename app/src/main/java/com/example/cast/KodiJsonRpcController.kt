package com.example.cast

import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class KodiAppInfo(
    val name: String,
    val versionLabel: String?
)

data class KodiPlaybackStatus(
    val isActive: Boolean,
    val isPlaying: Boolean,
    val isPaused: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val canSeek: Boolean,
    val volumePercent: Int?
)

/**
 * Real Kodi JSON-RPC 2.0 HTTP client targeting `/jsonrpc` (default port 8080).
 * Supports optional HTTP Basic Auth and full playback / seek / volume control.
 */
object KodiJsonRpcController {

    const val DEFAULT_PORT = 8080

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val requestId = AtomicInteger(1)
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(7, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .build()

    fun normalizeHost(raw: String): String =
        raw.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore('/')
            .substringBefore('?')
            .trim()
            .let { host ->
                // Strip trailing :port only for non-bracketed single-colon host:port inputs
                if (host.startsWith("[")) {
                    host.substringBefore(']').removePrefix("[").trim()
                } else if (host.count { it == ':' } == 1) {
                    host.substringBefore(':').trim()
                } else {
                    host
                }
            }

    fun isValidHost(host: String): Boolean {
        val cleaned = host.trim()
        if (cleaned.isEmpty() || cleaned.length > 253) return false
        if (cleaned.any { it.isWhitespace() || it == '/' || it == '?' || it == '#' }) return false
        return true
    }

    fun isUnreachableMessage(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        return message.startsWith("Cannot reach Kodi") ||
            message.startsWith("Timed out connecting to Kodi") ||
            message.startsWith("Network error reaching Kodi")
    }

    fun pingAndGetInfo(
        ipAddress: String,
        port: Int,
        username: String? = null,
        password: String? = null
    ): SoapResult<KodiAppInfo> {
        val ping = call(
            ipAddress = ipAddress,
            port = port,
            method = "JSONRPC.Ping",
            params = null,
            username = username,
            password = password
        )
        if (ping is SoapResult.Error) return ping

        val propsRes = call(
            ipAddress = ipAddress,
            port = port,
            method = "Application.GetProperties",
            params = JSONObject().put("properties", JSONArray().put("name").put("version")),
            username = username,
            password = password
        )
        return when (propsRes) {
            is SoapResult.Success -> {
                val obj = propsRes.value.optJSONObject("result")
                val name = obj?.optString("name")?.takeIf { it.isNotBlank() } ?: "Kodi"
                val versionObj = obj?.optJSONObject("version")
                val versionLabel = versionObj?.let { v ->
                    val major = v.optInt("major", 0)
                    val minor = v.optInt("minor", 0)
                    if (major > 0) "v$major.$minor" else null
                }
                SoapResult.Success(KodiAppInfo(name = name, versionLabel = versionLabel))
            }
            is SoapResult.Error -> SoapResult.Success(KodiAppInfo(name = "Kodi", versionLabel = null))
        }
    }

    fun playVideo(
        ipAddress: String,
        port: Int,
        streamUrl: String,
        username: String? = null,
        password: String? = null
    ): SoapResult<Unit> {
        val params = JSONObject().put(
            "item",
            JSONObject().put("file", streamUrl)
        )
        val res = call(
            ipAddress = ipAddress,
            port = port,
            method = "Player.Open",
            params = params,
            username = username,
            password = password
        )
        return when (res) {
            is SoapResult.Success -> SoapResult.Success(Unit)
            is SoapResult.Error -> res
        }
    }

    fun togglePlayPause(
        ipAddress: String,
        port: Int,
        username: String? = null,
        password: String? = null
    ): SoapResult<Boolean> {
        val playerId = findActiveVideoPlayerId(ipAddress, port, username, password)
            ?: return SoapResult.Error("No active video player found on Kodi.")
        val res = call(
            ipAddress = ipAddress,
            port = port,
            method = "Player.PlayPause",
            params = JSONObject().put("playerid", playerId),
            username = username,
            password = password
        )
        return when (res) {
            is SoapResult.Success -> {
                val speed = res.value.optJSONObject("result")?.optInt("speed", 1) ?: 1
                SoapResult.Success(speed != 0)
            }
            is SoapResult.Error -> res
        }
    }

    fun stop(
        ipAddress: String,
        port: Int,
        username: String? = null,
        password: String? = null
    ): SoapResult<Unit> {
        val playerId = findActiveVideoPlayerId(ipAddress, port, username, password)
            ?: return SoapResult.Success(Unit)
        val res = call(
            ipAddress = ipAddress,
            port = port,
            method = "Player.Stop",
            params = JSONObject().put("playerid", playerId),
            username = username,
            password = password
        )
        return when (res) {
            is SoapResult.Success -> SoapResult.Success(Unit)
            is SoapResult.Error -> res
        }
    }

    fun seekTo(
        ipAddress: String,
        port: Int,
        positionMs: Long,
        username: String? = null,
        password: String? = null
    ): SoapResult<Unit> {
        val playerId = findActiveVideoPlayerId(ipAddress, port, username, password)
            ?: return SoapResult.Error("Kodi is not playing right now.")
        val safeMs = positionMs.coerceAtLeast(0L)
        val totalSeconds = safeMs / 1_000L
        val hours = (totalSeconds / 3_600L).toInt()
        val minutes = ((totalSeconds % 3_600L) / 60L).toInt()
        val seconds = (totalSeconds % 60L).toInt()
        val millis = (safeMs % 1_000L).toInt()

        val timeObj = JSONObject()
            .put("hours", hours)
            .put("minutes", minutes)
            .put("seconds", seconds)
            .put("milliseconds", millis)

        val params = JSONObject()
            .put("playerid", playerId)
            .put("value", JSONObject().put("time", timeObj))

        val res = call(
            ipAddress = ipAddress,
            port = port,
            method = "Player.Seek",
            params = params,
            username = username,
            password = password
        )
        return when (res) {
            is SoapResult.Success -> SoapResult.Success(Unit)
            is SoapResult.Error -> res
        }
    }

    fun setVolume(
        ipAddress: String,
        port: Int,
        volumePercent: Int,
        username: String? = null,
        password: String? = null
    ): SoapResult<Unit> {
        val clamped = volumePercent.coerceIn(0, 100)
        val res = call(
            ipAddress = ipAddress,
            port = port,
            method = "Application.SetVolume",
            params = JSONObject().put("volume", clamped),
            username = username,
            password = password
        )
        return when (res) {
            is SoapResult.Success -> SoapResult.Success(Unit)
            is SoapResult.Error -> res
        }
    }

    fun getPlaybackStatus(
        ipAddress: String,
        port: Int,
        username: String? = null,
        password: String? = null
    ): SoapResult<KodiPlaybackStatus> {
        val playerId = findActiveVideoPlayerId(ipAddress, port, username, password)
        if (playerId == null) {
            return SoapResult.Success(
                KodiPlaybackStatus(
                    isActive = false,
                    isPlaying = false,
                    isPaused = false,
                    positionMs = 0L,
                    durationMs = 0L,
                    canSeek = false,
                    volumePercent = null
                )
            )
        }

        val props = JSONArray()
            .put("speed")
            .put("time")
            .put("totaltime")
            .put("canseek")
        val playerRes = call(
            ipAddress = ipAddress,
            port = port,
            method = "Player.GetProperties",
            params = JSONObject()
                .put("playerid", playerId)
                .put("properties", props),
            username = username,
            password = password
        )
        if (playerRes is SoapResult.Error) return playerRes

        val pObj = (playerRes as SoapResult.Success).value.optJSONObject("result")
            ?: return SoapResult.Success(
                KodiPlaybackStatus(
                    isActive = false,
                    isPlaying = false,
                    isPaused = false,
                    positionMs = 0L,
                    durationMs = 0L,
                    canSeek = false,
                    volumePercent = null
                )
            )

        val speed = pObj.optInt("speed", 0)
        val positionMs = parseTimeMs(pObj.optJSONObject("time"))
        val durationMs = parseTimeMs(pObj.optJSONObject("totaltime"))
        val canSeek = pObj.optBoolean("canseek", durationMs > 0L)

        val volRes = call(
            ipAddress = ipAddress,
            port = port,
            method = "Application.GetProperties",
            params = JSONObject().put("properties", JSONArray().put("volume")),
            username = username,
            password = password
        )
        val volumePercent = if (volRes is SoapResult.Success) {
            volRes.value.optJSONObject("result")?.let { r ->
                if (r.has("volume")) r.optInt("volume").coerceIn(0, 100) else null
            }
        } else {
            null
        }

        return SoapResult.Success(
            KodiPlaybackStatus(
                isActive = true,
                isPlaying = speed != 0,
                isPaused = speed == 0,
                positionMs = positionMs,
                durationMs = durationMs,
                canSeek = canSeek || durationMs > 0L,
                volumePercent = volumePercent
            )
        )
    }

    private fun findActiveVideoPlayerId(
        ipAddress: String,
        port: Int,
        username: String?,
        password: String?
    ): Int? {
        val res = call(
            ipAddress = ipAddress,
            port = port,
            method = "Player.GetActivePlayers",
            params = null,
            username = username,
            password = password
        )
        if (res !is SoapResult.Success) return null
        val players = res.value.optJSONArray("result") ?: return null
        if (players.length() == 0) return null
        var fallbackId: Int? = null
        for (i in 0 until players.length()) {
            val item = players.optJSONObject(i) ?: continue
            val id = item.optInt("playerid", -1)
            if (id < 0) continue
            val type = item.optString("type").lowercase()
            if (type == "video") return id
            if (fallbackId == null) fallbackId = id
        }
        return fallbackId
    }

    private fun parseTimeMs(obj: JSONObject?): Long {
        if (obj == null) return 0L
        val hours = obj.optLong("hours", 0L).coerceAtLeast(0L)
        val minutes = obj.optLong("minutes", 0L).coerceAtLeast(0L)
        val seconds = obj.optLong("seconds", 0L).coerceAtLeast(0L)
        val millis = obj.optLong("milliseconds", 0L).coerceAtLeast(0L)
        return (((hours * 60L) + minutes) * 60L + seconds) * 1_000L + millis
    }

    private fun endpointUrl(ipAddress: String, port: Int): String {
        val cleaned = normalizeHost(ipAddress)
        val hostPart = if (cleaned.contains(':')) "[$cleaned]" else cleaned
        val safePort = port.takeIf { it in 1..65535 } ?: DEFAULT_PORT
        return "http://$hostPart:$safePort/jsonrpc"
    }

    private fun call(
        ipAddress: String,
        port: Int,
        method: String,
        params: JSONObject?,
        username: String?,
        password: String?
    ): SoapResult<JSONObject> {
        val host = normalizeHost(ipAddress)
        if (!isValidHost(host)) {
            return SoapResult.Error("Enter a valid Kodi IP address or hostname.")
        }
        val safePort = port.takeIf { it in 1..65535 } ?: DEFAULT_PORT
        val payload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", requestId.getAndIncrement())
            .put("method", method)
        if (params != null) {
            payload.put("params", params)
        }

        val reqBuilder = Request.Builder()
            .url(endpointUrl(host, safePort))
            .post(payload.toString().toRequestBody(jsonMediaType))
            .header("Accept", "application/json")

        val user = username.orEmpty()
        val pass = password.orEmpty()
        if (user.isNotEmpty() || pass.isNotEmpty()) {
            reqBuilder.header("Authorization", Credentials.basic(user, pass))
        }

        return try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                when {
                    resp.code == 401 -> SoapResult.Error(
                        "Kodi rejected login (HTTP 401). Check your username and password."
                    )
                    resp.code == 403 -> SoapResult.Error(
                        "Kodi blocked the request (HTTP 403). Check Kodi remote control permissions."
                    )
                    !resp.isSuccessful -> SoapResult.Error(
                        "Kodi returned HTTP ${resp.code} at $host:$safePort."
                    )
                    else -> {
                        val json = runCatching { JSONObject(rawBody) }.getOrNull()
                            ?: return SoapResult.Error("Unexpected response from $host:$safePort (not Kodi JSON-RPC).")
                        val errObj = json.optJSONObject("error")
                        if (errObj != null) {
                            val msg = errObj.optString("message").ifBlank { "JSON-RPC error" }
                            SoapResult.Error("Kodi error: $msg")
                        } else {
                            SoapResult.Success(json)
                        }
                    }
                }
            }
        } catch (_: ConnectException) {
            SoapResult.Error(
                "Cannot reach Kodi at $host:$safePort. Enable Settings → Services → Control → Allow remote control via HTTP."
            )
        } catch (_: SocketTimeoutException) {
            SoapResult.Error(
                "Timed out connecting to Kodi at $host:$safePort. Check the IP, port, and HTTP control setting."
            )
        } catch (io: IOException) {
            SoapResult.Error(
                io.localizedMessage?.takeIf { it.isNotBlank() }
                    ?: "Network error reaching Kodi at $host:$safePort."
            )
        } catch (t: Throwable) {
            SoapResult.Error(t.localizedMessage ?: "Unable to communicate with Kodi.")
        }
    }
}
