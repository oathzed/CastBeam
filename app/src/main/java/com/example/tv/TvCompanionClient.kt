package com.example.tv

import com.example.cast.SoapResult
import com.example.vlc.PlaybackPhase
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

sealed class TvWakeResult {
    data object Launched : TvWakeResult()
    data class Error(val message: String, val companionMissing: Boolean = false) : TvWakeResult()
}

data class TvPlayerStatus(
    val isActive: Boolean,
    val phase: PlaybackPhase,
    val title: String,
    val positionMs: Long,
    val durationMs: Long,
    val isSeekable: Boolean,
    val isLive: Boolean,
    val volume: Int,
    val errorMessage: String?
)

/**
 * Phone-side HTTP client for CastBeam TV Companion on Android TV / Shield TV.
 * Supports waking Kodi as well as controlling the built-in CastBeam TV LibVLC player.
 */
object TvCompanionClient {

    const val DEFAULT_PORT = 8765

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val emptyBody = ByteArray(0).toRequestBody(null)
    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    private fun buildEndpoint(ipAddress: String, port: Int, path: String): String {
        val cleaned = ipAddress.trim().removePrefix("[").removeSuffix("]")
        val hostPart = if (cleaned.contains(':')) "[$cleaned]" else cleaned
        return "http://$hostPart:$port$path"
    }

    private fun JSONObject.toJsonBody() = toString().toRequestBody(jsonMediaType)

    fun launchKodi(ipAddress: String, port: Int = DEFAULT_PORT): TvWakeResult {
        val req = Request.Builder()
            .url(buildEndpoint(ipAddress, port, "/launch-kodi"))
            .post(emptyBody)
            .header("Accept", "application/json")
            .build()

        return try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val json = runCatching { JSONObject(raw) }.getOrNull()
                if (resp.isSuccessful && json?.optBoolean("ok", false) == true) {
                    TvWakeResult.Launched
                } else {
                    val err = json?.optString("error")?.takeIf { it.isNotBlank() }
                        ?: "CastBeam TV Companion returned HTTP ${resp.code}."
                    TvWakeResult.Error(err, companionMissing = false)
                }
            }
        } catch (_: Throwable) {
            TvWakeResult.Error(
                message = "CastBeam TV Companion not detected at $ipAddress:$port.",
                companionMissing = true
            )
        }
    }

    fun playVideo(
        ipAddress: String,
        port: Int = DEFAULT_PORT,
        streamUrl: String,
        title: String,
        startTimeMs: Long = 0L,
        httpReferer: String? = null,
        httpUserAgent: String? = null,
        httpCookies: String? = null
    ): SoapResult<Unit> {
        val payload = JSONObject()
            .put("url", streamUrl)
            .put("title", title)
            .put("startTimeMs", startTimeMs.coerceAtLeast(0L))
        httpReferer?.takeIf { it.isNotBlank() }?.let { payload.put("referer", it) }
        httpUserAgent?.takeIf { it.isNotBlank() }?.let { payload.put("userAgent", it) }
        httpCookies?.takeIf { it.isNotBlank() }?.let { payload.put("cookies", it) }
        val req = Request.Builder()
            .url(buildEndpoint(ipAddress, port, "/play"))
            .post(payload.toJsonBody())
            .header("Accept", "application/json")
            .build()

        return executeSimple(req, "CastBeam TV Player")
    }

    fun togglePlayPause(ipAddress: String, port: Int = DEFAULT_PORT): SoapResult<Boolean> {
        val req = Request.Builder()
            .url(buildEndpoint(ipAddress, port, "/pause"))
            .post(emptyBody)
            .header("Accept", "application/json")
            .build()

        return try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val json = runCatching { JSONObject(raw) }.getOrNull()
                if (resp.isSuccessful && json?.optBoolean("ok", false) == true) {
                    SoapResult.Success(json.optBoolean("isPlaying", false))
                } else {
                    val err = json?.optString("error")?.takeIf { it.isNotBlank() }
                        ?: "CastBeam TV Player returned HTTP ${resp.code}."
                    SoapResult.Error(err)
                }
            }
        } catch (t: Throwable) {
            SoapResult.Error(t.localizedMessage ?: "Lost connection to CastBeam TV Player.")
        }
    }

    fun seekTo(
        ipAddress: String,
        port: Int = DEFAULT_PORT,
        positionMs: Long
    ): SoapResult<Unit> {
        val payload = JSONObject().put("positionMs", positionMs.coerceAtLeast(0L))
        val req = Request.Builder()
            .url(buildEndpoint(ipAddress, port, "/seek"))
            .post(payload.toJsonBody())
            .header("Accept", "application/json")
            .build()

        return executeSimple(req, "CastBeam TV Player")
    }

    fun setVolume(
        ipAddress: String,
        port: Int = DEFAULT_PORT,
        volumePercent: Int
    ): SoapResult<Unit> {
        val payload = JSONObject().put("volume", volumePercent.coerceIn(0, 100))
        val req = Request.Builder()
            .url(buildEndpoint(ipAddress, port, "/volume"))
            .post(payload.toJsonBody())
            .header("Accept", "application/json")
            .build()

        return executeSimple(req, "CastBeam TV Player")
    }

    fun stop(ipAddress: String, port: Int = DEFAULT_PORT): SoapResult<Unit> {
        val req = Request.Builder()
            .url(buildEndpoint(ipAddress, port, "/stop"))
            .post(emptyBody)
            .header("Accept", "application/json")
            .build()

        return executeSimple(req, "CastBeam TV Player")
    }

    fun getPlaybackStatus(
        ipAddress: String,
        port: Int = DEFAULT_PORT
    ): SoapResult<TvPlayerStatus> {
        val req = Request.Builder()
            .url(buildEndpoint(ipAddress, port, "/status"))
            .get()
            .header("Accept", "application/json")
            .build()

        return try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val json = runCatching { JSONObject(raw) }.getOrNull()
                if (resp.isSuccessful && json?.optBoolean("ok", false) == true) {
                    val phaseName = json.optString("phase", PlaybackPhase.IDLE.name)
                    val phase = runCatching { PlaybackPhase.valueOf(phaseName) }
                        .getOrDefault(PlaybackPhase.IDLE)
                    SoapResult.Success(
                        TvPlayerStatus(
                            isActive = json.optBoolean("active", false),
                            phase = phase,
                            title = json.optString("title"),
                            positionMs = json.optLong("positionMs", 0L).coerceAtLeast(0L),
                            durationMs = json.optLong("durationMs", 0L).coerceAtLeast(0L),
                            isSeekable = json.optBoolean("isSeekable", false),
                            isLive = json.optBoolean("isLive", false),
                            volume = json.optInt("volume", 100).coerceIn(0, 100),
                            errorMessage = json.optString("error").takeIf { it.isNotBlank() }
                        )
                    )
                } else {
                    SoapResult.Error("CastBeam TV status failed (HTTP ${resp.code}).")
                }
            }
        } catch (t: Throwable) {
            SoapResult.Error(t.localizedMessage ?: "Unable to reach CastBeam TV Player.")
        }
    }

    private fun executeSimple(req: Request, label: String): SoapResult<Unit> {
        return try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val json = runCatching { JSONObject(raw) }.getOrNull()
                if (resp.isSuccessful && json?.optBoolean("ok", false) == true) {
                    SoapResult.Success(Unit)
                } else {
                    val err = json?.optString("error")?.takeIf { it.isNotBlank() }
                        ?: "$label returned HTTP ${resp.code}."
                    SoapResult.Error(err)
                }
            }
        } catch (t: Throwable) {
            SoapResult.Error(t.localizedMessage ?: "Unable to reach $label.")
        }
    }
}
