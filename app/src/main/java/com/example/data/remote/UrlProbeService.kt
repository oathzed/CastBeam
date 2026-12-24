package com.example.data.remote

import android.net.Uri
import com.example.vlc.UrlProbeResult
import com.example.vlc.VlcCastEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Inspects direct video URLs using lightweight HTTP HEAD / Range(0-0) requests
 * without downloading the video file to device storage.
 */
class UrlProbeService {

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    fun isValidHttpUrl(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return false
        val uri = try {
            Uri.parse(trimmed)
        } catch (_: Exception) {
            return false
        }
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        if (scheme != "http" && scheme != "https") return false
        return !uri.host.isNullOrBlank()
    }

    fun extractFirstUrl(text: String): String? {
        val regex = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)
        return regex.find(text)?.value?.trimEnd('.', ',', ';', ')', ']')
    }

    fun quickParse(rawUrl: String): UrlProbeResult {
        val clean = rawUrl.trim()
        val ext = extractExtension(clean, null)
        val title = extractTitle(clean, null)
        val isHls = ext == "m3u8" || ext == "mpd"
        val isVideo = ext in VlcCastEngine.ALL_VIDEO_EXTENSIONS
        val needsTranscode = ext in VlcCastEngine.TRANSCODE_EXTENSIONS
        return UrlProbeResult(
            originalUrl = clean,
            resolvedUrl = clean,
            title = title,
            extension = ext,
            contentType = null,
            contentLengthBytes = null,
            isLikelyVideo = isVideo,
            needsTranscode = needsTranscode,
            isHlsOrDash = isHls,
            probeSucceeded = false
        )
    }

    suspend fun probe(rawUrl: String): UrlProbeResult = withContext(Dispatchers.IO) {
        val clean = rawUrl.trim()
        if (!isValidHttpUrl(clean)) {
            return@withContext quickParse(clean).copy(
                errorMessage = "Only http:// and https:// URLs are supported."
            )
        }

        val headResult = tryRequest(clean, useRangeGet = false)
        val best = if (headResult != null && (headResult.contentType != null || headResult.contentLengthBytes != null)) {
            headResult
        } else {
            tryRequest(clean, useRangeGet = true) ?: headResult
        }

        best ?: quickParse(clean).copy(
            probeSucceeded = false,
            errorMessage = "Could not inspect headers — link may still stream via LibVLC."
        )
    }

    private fun tryRequest(url: String, useRangeGet: Boolean): UrlProbeResult? {
        return try {
            val builder = Request.Builder()
                .url(url)
                .header("User-Agent", "CastBeam/1.0 (LibVLC)")
            val request = if (useRangeGet) {
                builder.header("Range", "bytes=0-0").get().build()
            } else {
                builder.head().build()
            }

            client.newCall(request).execute().use { response ->
                val resolvedUrl = response.request.url.toString()
                val contentType = response.header("Content-Type")
                    ?.substringBefore(';')
                    ?.trim()
                    ?.lowercase(Locale.US)
                val disposition = response.header("Content-Disposition")
                val contentLength = parseContentLength(
                    contentLengthHeader = response.header("Content-Length"),
                    contentRangeHeader = response.header("Content-Range")
                )

                val ext = extractExtension(resolvedUrl, contentType)
                val title = extractTitle(resolvedUrl, disposition)
                val isHlsOrDash = ext in setOf("m3u8", "m3u", "mpd", "ism", "isml") ||
                    contentType?.contains("mpegurl") == true ||
                    contentType?.contains("dash+xml") == true ||
                    contentType?.contains("ms-sstr+xml") == true
                val isVideoMime = contentType?.startsWith("video/") == true ||
                    contentType == "application/octet-stream" ||
                    isHlsOrDash
                val isVideo = ext in VlcCastEngine.ALL_VIDEO_EXTENSIONS || isVideoMime
                val needsTranscode = ext in VlcCastEngine.TRANSCODE_EXTENSIONS ||
                    contentType in TRANSCODE_MIMES

                UrlProbeResult(
                    originalUrl = url,
                    resolvedUrl = resolvedUrl,
                    title = title,
                    extension = ext,
                    contentType = contentType,
                    contentLengthBytes = contentLength,
                    isLikelyVideo = isVideo,
                    needsTranscode = needsTranscode,
                    isHlsOrDash = isHlsOrDash,
                    probeSucceeded = response.isSuccessful || response.code == 206,
                    errorMessage = if (!response.isSuccessful && response.code != 206) {
                        "Server responded HTTP ${response.code}"
                    } else null
                )
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun parseContentLength(
        contentLengthHeader: String?,
        contentRangeHeader: String?
    ): Long? {
        // Content-Range: bytes 0-0/123456789
        contentRangeHeader?.substringAfter('/', "")?.trim()?.toLongOrNull()?.let {
            if (it > 0L) return it
        }
        return contentLengthHeader?.trim()?.toLongOrNull()?.takeIf { it > 1L }
    }

    private fun extractExtension(url: String, contentType: String?): String {
        val path = try {
            Uri.parse(url).lastPathSegment.orEmpty()
        } catch (_: Exception) {
            ""
        }
        val fromPath = path.substringAfterLast('.', "").lowercase(Locale.US)
            .takeIf { it.length in 2..5 && it.all { ch -> ch.isLetterOrDigit() } }
        if (fromPath != null && fromPath in VlcCastEngine.ALL_VIDEO_EXTENSIONS) {
            return fromPath
        }
        return when (contentType) {
            "video/mp4", "video/x-m4v" -> "mp4"
            "video/x-matroska" -> "mkv"
            "video/webm" -> "webm"
            "video/quicktime" -> "mov"
            "video/x-msvideo" -> "avi"
            "video/x-flv" -> "flv"
            "video/mp2t", "video/vnd.dlna.mpeg-tts" -> "m2ts"
            "video/mpeg" -> "mpg"
            "video/3gpp" -> "3gp"
            "video/x-ms-wmv", "video/x-ms-asf" -> "wmv"
            "application/vnd.apple.mpegurl", "application/x-mpegurl" -> "m3u8"
            "application/dash+xml" -> "mpd"
            "application/vnd.ms-sstr+xml" -> "ism"
            else -> fromPath.orEmpty()
        }
    }

    private fun extractTitle(url: String, contentDisposition: String?): String {
        // Try Content-Disposition filename first
        if (!contentDisposition.isNullOrBlank()) {
            val match = Regex("""filename\*?=(?:UTF-8''|")?([^";]+)""", RegexOption.IGNORE_CASE)
                .find(contentDisposition)
            val rawName = match?.groupValues?.getOrNull(1)?.trim('"')
            if (!rawName.isNullOrBlank()) {
                return prettifyFilename(safeDecode(rawName))
            }
        }
        val lastSegment = try {
            Uri.parse(url).lastPathSegment.orEmpty()
        } catch (_: Exception) {
            ""
        }
        if (lastSegment.isNotBlank()) {
            return prettifyFilename(safeDecode(lastSegment))
        }
        return try {
            Uri.parse(url).host.orEmpty().ifBlank { "Video Stream" }
        } catch (_: Exception) {
            "Video Stream"
        }
    }

    private fun prettifyFilename(name: String): String {
        val withoutExt = name.substringBeforeLast('.', name)
        return withoutExt
            .replace('.', ' ')
            .replace('_', ' ')
            .replace('-', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()
            .ifBlank { name }
            .take(80)
    }

    private fun safeDecode(value: String): String {
        return try {
            URLDecoder.decode(value, "UTF-8")
        } catch (_: Exception) {
            value
        }
    }

    companion object {
        private val TRANSCODE_MIMES = setOf(
            "video/x-matroska",
            "video/x-msvideo",
            "video/x-flv",
            "video/x-ms-wmv",
            "video/mp2t",
            "video/ogg"
        )
    }
}
