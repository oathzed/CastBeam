package com.example.cast

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.OutputStreamWriter
import java.io.StringReader
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

data class AirPlayPlaybackInfo(
    val positionMs: Long,
    val durationMs: Long,
    val isPlaying: Boolean,
    val readyToPlay: Boolean,
    val parsedXml: Boolean
)

/**
 * AirPlay HTTP/1.1 media playback controller for AirPlay-enabled TVs and receivers
 * (Apple TV compat mode, AirScreen, Kodi, and smart TVs supporting HTTP AirPlay `/play`).
 */
object AirPlayController {

    private const val USER_AGENT = "MediaControl/1.0"
    private val textParamsMediaType = "text/parameters; charset=utf-8".toMediaType()
    private val plistMediaType = "text/x-apple-plist+xml; charset=utf-8".toMediaType()
    private val emptyMediaType = "application/octet-stream".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var currentSessionId: String = UUID.randomUUID().toString()

    @Volatile
    private var reverseSocket: Socket? = null

    fun playVideo(
        ipAddress: String,
        port: Int,
        streamUrl: String,
        startPositionFraction: Double = 0.0
    ): SoapResult<Unit> {
        val targetPort = port.takeIf { it in 1..65535 } ?: 7000
        closeReverseConnection()
        val sessionId = UUID.randomUUID().toString()
        currentSessionId = sessionId

        // Open optional PTTH reverse channel; some AirPlay 1 receivers keep playback alive
        // only while this session socket remains open.
        openReverseConnectionQuietly(ipAddress, targetPort, sessionId)

        val baseUrl = "http://$ipAddress:$targetPort"
        val startStr = String.format(Locale.US, "%.6f", startPositionFraction.coerceIn(0.0, 1.0))
        val textBody = "Content-Location: $streamUrl\nStart-Position: $startStr\n"

        val primaryResult = postRaw(
            url = "$baseUrl/play",
            sessionId = sessionId,
            body = textBody.toRequestBody(textParamsMediaType)
        )

        if (primaryResult is AirPlayHttpResult.Ok) {
            return SoapResult.Success(Unit)
        }

        val errCode = (primaryResult as? AirPlayHttpResult.HttpFailure)?.code
        if (errCode == 400 || errCode == 415) {
            val plistBody = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
                <plist version="1.0">
                <dict>
                    <key>Content-Location</key>
                    <string>${escapeXml(streamUrl)}</string>
                    <key>Start-Position</key>
                    <real>${startPositionFraction.coerceIn(0.0, 1.0)}</real>
                </dict>
                </plist>
            """.trimIndent()
            val fallback = postRaw(
                url = "$baseUrl/play",
                sessionId = sessionId,
                body = plistBody.toRequestBody(plistMediaType)
            )
            return fallback.toSoapResult()
        }

        return primaryResult.toSoapResult()
    }

    fun setRate(ipAddress: String, port: Int, playing: Boolean): SoapResult<Unit> {
        val targetPort = port.takeIf { it in 1..65535 } ?: 7000
        val rate = if (playing) "1.000000" else "0.000000"
        val url = "http://$ipAddress:$targetPort/rate?value=$rate"
        return postRaw(url, currentSessionId, ByteArray(0).toRequestBody(emptyMediaType)).toSoapResult()
    }

    fun seek(ipAddress: String, port: Int, positionMs: Long): SoapResult<Unit> {
        val targetPort = port.takeIf { it in 1..65535 } ?: 7000
        val seconds = positionMs.coerceAtLeast(0L) / 1000.0
        val secStr = String.format(Locale.US, "%.3f", seconds)
        val url = "http://$ipAddress:$targetPort/scrub?position=$secStr"
        return postRaw(url, currentSessionId, ByteArray(0).toRequestBody(emptyMediaType)).toSoapResult()
    }

    fun setVolume(ipAddress: String, port: Int, volumePercent: Int): SoapResult<Unit> {
        val targetPort = port.takeIf { it in 1..65535 } ?: 7000
        val level = String.format(Locale.US, "%.2f", volumePercent.coerceIn(0, 100) / 100f)
        val url = "http://$ipAddress:$targetPort/volume?value=$level"
        return postRaw(url, currentSessionId, ByteArray(0).toRequestBody(emptyMediaType)).toSoapResult()
    }

    fun stop(ipAddress: String, port: Int): SoapResult<Unit> {
        val targetPort = port.takeIf { it in 1..65535 } ?: 7000
        val url = "http://$ipAddress:$targetPort/stop"
        val result = postRaw(url, currentSessionId, ByteArray(0).toRequestBody(emptyMediaType)).toSoapResult()
        closeReverseConnection()
        return result
    }

    fun getPlaybackInfo(ipAddress: String, port: Int): SoapResult<AirPlayPlaybackInfo> {
        val targetPort = port.takeIf { it in 1..65535 } ?: 7000
        val url = "http://$ipAddress:$targetPort/playback-info"
        return try {
            val request = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", USER_AGENT)
                .header("X-Apple-Session-ID", currentSessionId)
                .build()
            client.newCall(request).execute().use { response ->
                val bytes = response.body?.bytes() ?: ByteArray(0)
                if (!response.isSuccessful) {
                    return SoapResult.Error("AirPlay status failed (${response.code})")
                }
                if (bytes.size >= 6 && String(bytes, 0, 6, StandardCharsets.US_ASCII) == "bplist") {
                    return SoapResult.Success(
                        AirPlayPlaybackInfo(
                            positionMs = -1L,
                            durationMs = -1L,
                            isPlaying = true,
                            readyToPlay = true,
                            parsedXml = false
                        )
                    )
                }
                val xml = String(bytes, StandardCharsets.UTF_8)
                SoapResult.Success(parsePlaybackInfoXml(xml))
            }
        } catch (t: Throwable) {
            SoapResult.Error(t.localizedMessage ?: "Unable to query AirPlay playback state")
        }
    }

    private fun openReverseConnectionQuietly(ipAddress: String, port: Int, sessionId: String) {
        try {
            val socket = Socket()
            socket.connect(InetSocketAddress(ipAddress, port), 2500)
            socket.soTimeout = 2000
            val req = buildString {
                append("POST /reverse HTTP/1.1\r\n")
                append("Host: ").append(ipAddress).append(':').append(port).append("\r\n")
                append("Upgrade: PTTH/1.0\r\n")
                append("Connection: Upgrade\r\n")
                append("X-Apple-Purpose: event\r\n")
                append("X-Apple-Session-ID: ").append(sessionId).append("\r\n")
                append("User-Agent: ").append(USER_AGENT).append("\r\n")
                append("Content-Length: 0\r\n\r\n")
            }
            val writer = OutputStreamWriter(socket.getOutputStream(), StandardCharsets.US_ASCII)
            writer.write(req)
            writer.flush()
            reverseSocket = socket
        } catch (_: Throwable) {
            closeReverseConnection()
        }
    }

    private fun closeReverseConnection() {
        val sock = reverseSocket
        reverseSocket = null
        if (sock != null) {
            runCatching { sock.close() }
        }
    }

    private sealed interface AirPlayHttpResult {
        data object Ok : AirPlayHttpResult
        data class HttpFailure(val code: Int, val message: String) : AirPlayHttpResult
        data class NetworkFailure(val message: String) : AirPlayHttpResult
    }

    private fun AirPlayHttpResult.toSoapResult(): SoapResult<Unit> = when (this) {
        AirPlayHttpResult.Ok -> SoapResult.Success(Unit)
        is AirPlayHttpResult.HttpFailure -> SoapResult.Error(message)
        is AirPlayHttpResult.NetworkFailure -> SoapResult.Error(message)
    }

    private fun postRaw(
        url: String,
        sessionId: String,
        body: okhttp3.RequestBody
    ): AirPlayHttpResult {
        return try {
            val request = Request.Builder()
                .url(url)
                .post(body)
                .header("User-Agent", USER_AGENT)
                .header("X-Apple-Session-ID", sessionId)
                .build()
            client.newCall(request).execute().use { response ->
                response.body?.close()
                if (response.isSuccessful) {
                    AirPlayHttpResult.Ok
                } else {
                    val code = response.code
                    val msg = when (code) {
                        401, 403, 470 ->
                            "This AirPlay TV requires Apple HomeKit / PIN pairing. Turn off AirPlay passcode on the TV or use AirScreen / DLNA / Chromecast."
                        404 ->
                            "AirPlay receiver rejected video URL playback (HTTP 404)."
                        else ->
                            "AirPlay request failed (HTTP $code)."
                    }
                    AirPlayHttpResult.HttpFailure(code, msg)
                }
            }
        } catch (t: Throwable) {
            AirPlayHttpResult.NetworkFailure(t.localizedMessage ?: "Unable to reach AirPlay device")
        }
    }

    private fun parsePlaybackInfoXml(xml: String): AirPlayPlaybackInfo {
        var durationSec = -1.0
        var positionSec = -1.0
        var rate = 0.0
        var readyToPlay = false
        var hasData = false

        try {
            val factory = XmlPullParserFactory.newInstance()
            val parser = factory.newPullParser()
            parser.setInput(StringReader(xml))
            var event = parser.eventType
            var currentKey: String? = null
            var inDictLevel = 0

            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        val tag = parser.name.lowercase(Locale.US)
                        when (tag) {
                            "dict" -> inDictLevel++
                            "key" -> if (inDictLevel == 1) {
                                currentKey = runCatching { parser.nextText().trim().lowercase(Locale.US) }.getOrNull()
                            }
                            "real", "integer" -> if (inDictLevel == 1 && currentKey != null) {
                                val num = runCatching { parser.nextText().trim().toDouble() }.getOrNull()
                                if (num != null) {
                                    hasData = true
                                    when (currentKey) {
                                        "duration" -> durationSec = num
                                        "position" -> positionSec = num
                                        "rate" -> rate = num
                                    }
                                }
                                currentKey = null
                            }
                            "true" -> if (inDictLevel == 1 && currentKey != null) {
                                hasData = true
                                if (currentKey == "readytoplay") readyToPlay = true
                                currentKey = null
                            }
                            "false" -> if (inDictLevel == 1 && currentKey != null) {
                                hasData = true
                                if (currentKey == "readytoplay") readyToPlay = false
                                currentKey = null
                            }
                            else -> if (inDictLevel == 1) {
                                currentKey = null
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name.equals("dict", ignoreCase = true)) {
                            inDictLevel = (inDictLevel - 1).coerceAtLeast(0)
                        }
                    }
                }
                event = parser.next()
            }
        } catch (_: Throwable) {
        }

        val durationMs = if (durationSec > 0.0) (durationSec * 1000.0).toLong() else 0L
        val positionMs = if (positionSec >= 0.0) (positionSec * 1000.0).toLong() else -1L
        return AirPlayPlaybackInfo(
            positionMs = positionMs,
            durationMs = durationMs,
            isPlaying = rate > 0.01,
            readyToPlay = readyToPlay,
            parsedXml = hasData
        )
    }

    private fun escapeXml(input: String): String = input
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
