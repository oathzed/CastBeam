package com.example.cast

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Real Roku External Control Protocol (ECP) controller over HTTP port 8060.
 * Uses the built-in Roku Media Player / Play on Roku endpoint (`POST /input/15985`)
 * and standard `/keypress/<key>` transport commands.
 */
object RokuEcpController {

    private val emptyBody = ByteArray(0).toRequestBody(null)
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    fun playVideo(
        ipAddress: String,
        port: Int,
        streamUrl: String,
        title: String,
        extension: String
    ): SoapResult<Unit> {
        val format = when (extension.lowercase(Locale.US).trimStart('.')) {
            "m3u8", "m3u" -> "hls"
            "mpd" -> "dash"
            "mkv" -> "mkv"
            "webm" -> "webm"
            else -> "mp4"
        }
        val encUrl = URLEncoder.encode(streamUrl, Charsets.UTF_8.name())
        val encTitle = URLEncoder.encode(title.ifBlank { "CastBeam Video" }, Charsets.UTF_8.name())
        val endpoint = "http://$ipAddress:$port/input/15985?t=v&u=$encUrl&videoName=$encTitle&videoFormat=$format&k="

        val result = postEmpty(endpoint)
        return if (result is SoapResult.Error) {
            SoapResult.Error(
                "Could not launch video on Roku (${result.message}). " +
                    "Check Settings > System > Advanced system settings > Control by mobile apps."
            )
        } else {
            result
        }
    }

    fun togglePlayPause(ipAddress: String, port: Int): SoapResult<Unit> =
        sendKeypress(ipAddress, port, "Play")

    fun stop(ipAddress: String, port: Int): SoapResult<Unit> =
        sendKeypress(ipAddress, port, "Home")

    fun seekForward(ipAddress: String, port: Int): SoapResult<Unit> =
        sendKeypress(ipAddress, port, "Fwd")

    fun seekBack(ipAddress: String, port: Int): SoapResult<Unit> =
        sendKeypress(ipAddress, port, "Rev")

    fun nudgeVolume(ipAddress: String, port: Int, increase: Boolean): SoapResult<Unit> =
        sendKeypress(ipAddress, port, if (increase) "VolumeUp" else "VolumeDown")

    private fun sendKeypress(ipAddress: String, port: Int, key: String): SoapResult<Unit> =
        postEmpty("http://$ipAddress:$port/keypress/$key")

    private fun postEmpty(url: String): SoapResult<Unit> {
        val req = Request.Builder()
            .url(url)
            .post(emptyBody)
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    SoapResult.Success(Unit)
                } else {
                    SoapResult.Error("HTTP ${resp.code}")
                }
            }
        } catch (t: Throwable) {
            SoapResult.Error(t.localizedMessage ?: "Roku unreachable")
        }
    }
}
