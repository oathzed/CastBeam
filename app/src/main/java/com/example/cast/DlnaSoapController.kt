package com.example.cast

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.util.Locale
import java.util.concurrent.TimeUnit

private const val AV_TRANSPORT_SERVICE = "urn:schemas-upnp-org:service:AVTransport:1"
private const val RENDERING_CONTROL_SERVICE = "urn:schemas-upnp-org:service:RenderingControl:1"

data class DlnaTransportInfo(
    val state: String,
    val status: String
)

data class DlnaPositionInfo(
    val positionMs: Long,
    val durationMs: Long
)

sealed class SoapResult<out T> {
    data class Success<T>(val value: T) : SoapResult<T>()
    data class Error(val message: String) : SoapResult<Nothing>()
}

/**
 * Real UPnP / DLNA SOAP 1.1 transport and volume controller for Samsung (Tizen),
 * LG (webOS), Sony Bravia, Hisense, Xbox, Kodi, and DLNA receiver apps on Fire TV.
 */
object DlnaSoapController {

    private val xmlMediaType = "text/xml; charset=\"utf-8\"".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    fun setAvTransportUriAndPlay(
        controlUrl: String,
        streamUrl: String,
        title: String,
        extension: String,
        isLive: Boolean
    ): SoapResult<Unit> {
        val didl = buildDidlMetadata(streamUrl, title, extension, isLive)
        val setBody = """
            <u:SetAVTransportURI xmlns:u="$AV_TRANSPORT_SERVICE">
                <InstanceID>0</InstanceID>
                <CurrentURI>${escapeXml(streamUrl)}</CurrentURI>
                <CurrentURIMetaData>${escapeXml(didl)}</CurrentURIMetaData>
            </u:SetAVTransportURI>
        """.trimIndent()

        val setResult = sendSoap(controlUrl, AV_TRANSPORT_SERVICE, "SetAVTransportURI", setBody)
        if (setResult is SoapResult.Error) {
            return setResult
        }
        return play(controlUrl)
    }

    fun play(controlUrl: String): SoapResult<Unit> {
        val body = """
            <u:Play xmlns:u="$AV_TRANSPORT_SERVICE">
                <InstanceID>0</InstanceID>
                <Speed>1</Speed>
            </u:Play>
        """.trimIndent()
        return sendSoap(controlUrl, AV_TRANSPORT_SERVICE, "Play", body).mapUnit()
    }

    fun pause(controlUrl: String): SoapResult<Unit> {
        val body = """
            <u:Pause xmlns:u="$AV_TRANSPORT_SERVICE">
                <InstanceID>0</InstanceID>
            </u:Pause>
        """.trimIndent()
        return sendSoap(controlUrl, AV_TRANSPORT_SERVICE, "Pause", body).mapUnit()
    }

    fun stop(controlUrl: String): SoapResult<Unit> {
        val body = """
            <u:Stop xmlns:u="$AV_TRANSPORT_SERVICE">
                <InstanceID>0</InstanceID>
            </u:Stop>
        """.trimIndent()
        return sendSoap(controlUrl, AV_TRANSPORT_SERVICE, "Stop", body).mapUnit()
    }

    fun seek(controlUrl: String, positionMs: Long): SoapResult<Unit> {
        val target = formatDlnaTime(positionMs.coerceAtLeast(0L))
        val body = """
            <u:Seek xmlns:u="$AV_TRANSPORT_SERVICE">
                <InstanceID>0</InstanceID>
                <Unit>REL_TIME</Unit>
                <Target>$target</Target>
            </u:Seek>
        """.trimIndent()
        return sendSoap(controlUrl, AV_TRANSPORT_SERVICE, "Seek", body).mapUnit()
    }

    fun getTransportInfo(controlUrl: String): SoapResult<DlnaTransportInfo> {
        val body = """
            <u:GetTransportInfo xmlns:u="$AV_TRANSPORT_SERVICE">
                <InstanceID>0</InstanceID>
            </u:GetTransportInfo>
        """.trimIndent()
        return when (val resp = sendSoap(controlUrl, AV_TRANSPORT_SERVICE, "GetTransportInfo", body)) {
            is SoapResult.Error -> resp
            is SoapResult.Success -> {
                val tags = extractXmlValues(resp.value, setOf("currenttransportstate", "currenttransportstatus"))
                SoapResult.Success(
                    DlnaTransportInfo(
                        state = tags["currenttransportstate"].orEmpty().uppercase(Locale.US),
                        status = tags["currenttransportstatus"].orEmpty().uppercase(Locale.US)
                    )
                )
            }
        }
    }

    fun getPositionInfo(controlUrl: String): SoapResult<DlnaPositionInfo> {
        val body = """
            <u:GetPositionInfo xmlns:u="$AV_TRANSPORT_SERVICE">
                <InstanceID>0</InstanceID>
            </u:GetPositionInfo>
        """.trimIndent()
        return when (val resp = sendSoap(controlUrl, AV_TRANSPORT_SERVICE, "GetPositionInfo", body)) {
            is SoapResult.Error -> resp
            is SoapResult.Success -> {
                val tags = extractXmlValues(resp.value, setOf("reltime", "trackduration"))
                SoapResult.Success(
                    DlnaPositionInfo(
                        positionMs = parseDlnaTimeMs(tags["reltime"]),
                        durationMs = parseDlnaTimeMs(tags["trackduration"])
                    )
                )
            }
        }
    }

    fun setVolume(renderingControlUrl: String, volumePercent: Int): SoapResult<Unit> {
        val clamped = volumePercent.coerceIn(0, 100)
        val body = """
            <u:SetVolume xmlns:u="$RENDERING_CONTROL_SERVICE">
                <InstanceID>0</InstanceID>
                <Channel>Master</Channel>
                <DesiredVolume>$clamped</DesiredVolume>
            </u:SetVolume>
        """.trimIndent()
        return sendSoap(renderingControlUrl, RENDERING_CONTROL_SERVICE, "SetVolume", body).mapUnit()
    }

    private fun sendSoap(
        controlUrl: String,
        serviceType: String,
        action: String,
        innerBody: String
    ): SoapResult<String> {
        val envelope = """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
                <s:Body>
                    $innerBody
                </s:Body>
            </s:Envelope>
        """.trimIndent()

        val request = Request.Builder()
            .url(controlUrl)
            .header("SOAPACTION", "\"$serviceType#$action\"")
            .header("Content-Type", "text/xml; charset=\"utf-8\"")
            .post(envelope.toRequestBody(xmlMediaType))
            .build()

        return try {
            client.newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    SoapResult.Success(text)
                } else {
                    val fault = extractXmlValues(text, setOf("faultstring", "errordescription"))
                    val detail = fault["errordescription"] ?: fault["faultstring"] ?: "HTTP ${resp.code}"
                    SoapResult.Error("TV rejected $action: $detail")
                }
            }
        } catch (t: Throwable) {
            SoapResult.Error(t.localizedMessage ?: "Unable to reach TV over DLNA.")
        }
    }

    private fun SoapResult<String>.mapUnit(): SoapResult<Unit> = when (this) {
        is SoapResult.Success -> SoapResult.Success(Unit)
        is SoapResult.Error -> this
    }

    private fun buildDidlMetadata(
        streamUrl: String,
        title: String,
        extension: String,
        isLive: Boolean
    ): String {
        val mime = mimeTypeForExtension(extension)
        val flags = if (isLive) {
            "DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        } else {
            "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        }
        val protocolInfo = "http-get:*:$mime:$flags"
        val cleanTitle = escapeXml(title.ifBlank { "CastBeam Video" })
        val escapedUrl = escapeXml(streamUrl)
        return """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns:dlna="urn:schemas-dlna-org:metadata-1-0/"><item id="0" parentID="-1" restricted="1"><dc:title>$cleanTitle</dc:title><upnp:class>object.item.videoItem.movie</upnp:class><res protocolInfo="$protocolInfo">$escapedUrl</res></item></DIDL-Lite>"""
    }

    fun mimeTypeForExtension(ext: String): String = when (ext.lowercase(Locale.US).trimStart('.')) {
        "m3u8", "m3u" -> "application/vnd.apple.mpegurl"
        "mpd" -> "application/dash+xml"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "avi" -> "video/x-msvideo"
        "mov" -> "video/quicktime"
        "ts", "m2ts", "mts" -> "video/mp2t"
        "flv", "f4v" -> "video/x-flv"
        "wmv", "asf" -> "video/x-ms-wmv"
        "mpeg", "mpg", "vob" -> "video/mpeg"
        else -> "video/mp4"
    }

    fun formatDlnaTime(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    }

    fun parseDlnaTimeMs(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val cleaned = raw.trim()
        if (cleaned.equals("NOT_IMPLEMENTED", ignoreCase = true) ||
            cleaned.equals("UNKNOWN", ignoreCase = true)
        ) {
            return 0L
        }
        val parts = cleaned.substringBefore('.').split(':')
        if (parts.size != 3) return 0L
        val h = parts[0].toLongOrNull() ?: return 0L
        val m = parts[1].toLongOrNull() ?: return 0L
        val s = parts[2].toLongOrNull() ?: return 0L
        return ((h * 3600L) + (m * 60L) + s) * 1000L
    }

    private fun escapeXml(input: String): String = input
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private fun extractXmlValues(xml: String, targetTags: Set<String>): Map<String, String> {
        val result = linkedMapOf<String, String>()
        if (xml.isBlank()) return result
        try {
            val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
            val parser = factory.newPullParser()
            parser.setInput(StringReader(xml))
            var currentTag = ""
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> currentTag = parser.name.orEmpty().lowercase(Locale.US)
                    XmlPullParser.TEXT -> {
                        val value = parser.text.orEmpty().trim()
                        if (value.isNotEmpty() && currentTag in targetTags) {
                            result[currentTag] = value
                        }
                    }
                    XmlPullParser.END_TAG -> currentTag = ""
                }
                event = parser.next()
            }
        } catch (_: Throwable) {
        }
        return result
    }
}
