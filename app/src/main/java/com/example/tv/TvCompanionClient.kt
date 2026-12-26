package com.example.tv

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

sealed class TvWakeResult {
    data object Launched : TvWakeResult()
    data class Error(val message: String, val companionMissing: Boolean = false) : TvWakeResult()
}

/**
 * Phone-side HTTP client that signals CastBeam TV Companion on Android TV / Shield TV
 * to launch Kodi automatically when Kodi isn't already running.
 */
object TvCompanionClient {

    const val DEFAULT_PORT = 8765

    private val emptyBody = ByteArray(0).toRequestBody(null)
    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    private fun buildEndpoint(ipAddress: String, port: Int, path: String): String {
        val cleaned = ipAddress.trim().removePrefix("[").removeSuffix("]")
        val hostPart = if (cleaned.contains(':')) "[$cleaned]" else cleaned
        return "http://$hostPart:$port$path"
    }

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
}
