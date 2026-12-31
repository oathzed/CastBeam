package com.example.browser

import android.util.Base64
import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Resolves extensionless / multi-hop / JSON-wrapped playlist endpoints
 * (e.g. `https://host/playlist/63030/load-playlist-multi`) into directly playable
 * stream URLs before handing them to LibVLC.
 */
object StreamResolver {

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    private val DIRECT_MEDIA_URL_REGEX = Regex(
        """https?:\\?/\\?/[^"'\s<>\\)\]]+?\.(?:m3u8|mpd|m3u|ism|isml|m2ts|mts|mp4|m4v|mkv|webm|flv|mov|avi)(?:\?[^"'\s<>\\)\]]*)?""",
        RegexOption.IGNORE_CASE
    )

    private val JSON_URL_FIELD_REGEX = Regex(
        """"(?:file|url|src|source|hls|mpd|stream|playlist|manifest|backup|link|video_url|stream_url)"\s*:\s*"([^"\\]*(?:\\.[^"\\]*)*)"""",
        RegexOption.IGNORE_CASE
    )

    private val BASE64_CANDIDATE_REGEX = Regex(
        """[A-Za-z0-9+/]{28,}={0,2}"""
    )

    data class ResolvedStream(
        val url: String,
        val extension: String,
        val isPlaylist: Boolean,
        val isLive: Boolean,
        val mimeType: String?,
        val needsProxy: Boolean,
        val referer: String?,
        val origin: String?,
        val userAgent: String?,
        val cookies: String?,
        val errorMessage: String? = null,
        val resolvedFromWrapper: Boolean = false,
        val suppressOrigin: Boolean = false,
        val suppressReferer: Boolean = false
    )

    /**
     * Pulls playable stream URLs out of JSON, text, or HTML wrapper bodies
     * such as `load-playlist-multi` endpoints.
     */
    fun extractPlayableUrlsFromPayload(body: String, baseUrl: String): List<String> {
        if (body.isBlank()) return emptyList()
        val found = linkedSetOf<String>()

        fun addCandidate(raw: String) {
            val unescaped = raw.trim()
                .replace("\\/", "/")
                .replace("\\u0026", "&")
                .replace("\\u003d", "=")
                .replace("\\u003f", "?")
                .replace("&amp;", "&")
                .trimEnd('"', '\'', ',', ';', ')', ']')
            if (unescaped.isBlank() ||
                unescaped.contains('{') ||
                unescaped.contains('}') ||
                unescaped.contains('*') ||
                unescaped.startsWith("data:", ignoreCase = true) ||
                unescaped.startsWith("blob:", ignoreCase = true)
            ) {
                return
            }
            val resolved = try {
                if (unescaped.startsWith("http://", ignoreCase = true) ||
                    unescaped.startsWith("https://", ignoreCase = true)
                ) {
                    unescaped
                } else if (unescaped.startsWith("//")) {
                    val scheme = runCatching { URI(baseUrl).scheme }.getOrNull() ?: "https"
                    "$scheme:$unescaped"
                } else {
                    URI(baseUrl).resolve(unescaped).toString()
                }
            } catch (_: Exception) {
                return
            }
            if (resolved.startsWith("http://", ignoreCase = true) ||
                resolved.startsWith("https://", ignoreCase = true)
            ) {
                found.add(resolved)
            }
        }

        // 1. Direct & JSON-escaped media URLs
        DIRECT_MEDIA_URL_REGEX.findAll(body).forEach { match ->
            addCandidate(match.value)
        }

        // 2. Named JSON properties (even if the nested URL is extensionless like /hls/live/123)
        JSON_URL_FIELD_REGEX.findAll(body).forEach { match ->
            val rawVal = match.groupValues.getOrNull(1).orEmpty()
            val lower = rawVal.lowercase(Locale.US)
            if (lower.contains("m3u8") || lower.contains("mpd") || lower.contains("hls") ||
                lower.contains("dash") || lower.contains("playlist") || lower.contains("stream") ||
                lower.contains("manifest") || lower.contains(".mp4") || lower.contains(".mkv") ||
                lower.contains(".m2ts") || lower.contains(".webm") || lower.contains(".flv")
            ) {
                addCandidate(rawVal)
            }
        }

        // 3. Common base64-encoded stream URLs inside obfuscated playlist wrappers
        if (found.isEmpty() && body.length <= 131_072) {
            BASE64_CANDIDATE_REGEX.findAll(body).take(40).forEach { match ->
                val token = match.value
                val decoded = try {
                    val bytes = Base64.decode(token, Base64.DEFAULT)
                    String(bytes, Charsets.UTF_8).trim()
                } catch (_: Exception) {
                    return@forEach
                }
                if ((decoded.startsWith("http://", ignoreCase = true) ||
                        decoded.startsWith("https://", ignoreCase = true)) &&
                    (decoded.contains("m3u8", ignoreCase = true) ||
                        decoded.contains("mpd", ignoreCase = true) ||
                        decoded.contains("playlist", ignoreCase = true) ||
                        decoded.contains(".mp4", ignoreCase = true))
                ) {
                    addCandidate(decoded)
                }
            }
        }

        // Prioritize master/m3u8/mpd playlists first
        return found.sortedByDescending { url ->
            val l = url.lowercase(Locale.US)
            when {
                l.contains("master") && l.contains("m3u8") -> 100
                l.contains(".m3u8") -> 90
                l.contains(".mpd") -> 88
                l.contains(".ism") -> 84
                l.contains("m3u8") || l.contains("mpd") || l.contains("hls") -> 75
                l.contains(".m2ts") || l.contains(".mp4") || l.contains(".mkv") || l.contains(".webm") -> 65
                else -> 40
            }
        }
    }

    /**
     * Checks an extracted browser URL right before casting:
     * - Follows HTTP redirects
     * - Detects real `#EXTM3U` / `<MPD` / video headers even without a file extension
     * - Drills down up to 2 hops if the URL is a JSON/HTML wrapper like `load-playlist-multi`
     * - Flags [ResolvedStream.needsProxy] whenever headers or extensionless URLs need our loopback relay
     */
    suspend fun resolveBeforeCast(
        url: String,
        fallbackExtension: String,
        referer: String?,
        origin: String?,
        userAgent: String?,
        cookies: String?
    ): ResolvedStream = withContext(Dispatchers.IO) {
        val effectiveOrigin = origin?.takeIf { it.isNotBlank() } ?: deriveOrigin(referer)
        var currentUrl = url
        var currentExt = fallbackExtension.lowercase(Locale.US)
        var resolvedFromWrapper = false
        var lastReferer = referer

        repeat(3) { hop ->
            val mergedCookies = cookies?.takeIf { it.isNotBlank() }
                ?: runCatching { CookieManager.getInstance().getCookie(currentUrl) }.getOrNull()

            val result = inspectHop(
                url = currentUrl,
                referer = lastReferer,
                origin = effectiveOrigin,
                userAgent = userAgent,
                cookies = mergedCookies
            )

            when (result) {
                is HopOutcome.DirectStream -> {
                    val ext = result.extension.ifBlank { currentExt.ifBlank { "mp4" } }
                    val urlHasMatchingExt = result.finalUrl.lowercase(Locale.US).contains(".$ext")
                    val effectiveRefererForStream = if (result.droppedReferer) null else lastReferer
                    val effectiveOriginForStream = if (result.droppedOrigin || result.droppedReferer) null else effectiveOrigin
                    val hasHeaders = !effectiveRefererForStream.isNullOrBlank() ||
                        !effectiveOriginForStream.isNullOrBlank() ||
                        !mergedCookies.isNullOrBlank()
                    val needsProxy = hasHeaders || result.isPlaylist || !urlHasMatchingExt
                    return@withContext ResolvedStream(
                        url = result.finalUrl,
                        extension = ext,
                        isPlaylist = result.isPlaylist,
                        isLive = result.isLive,
                        mimeType = result.mimeType,
                        needsProxy = needsProxy,
                        referer = effectiveRefererForStream,
                        origin = effectiveOriginForStream,
                        userAgent = userAgent,
                        cookies = mergedCookies,
                        resolvedFromWrapper = resolvedFromWrapper,
                        suppressOrigin = result.droppedOrigin || result.droppedReferer,
                        suppressReferer = result.droppedReferer
                    )
                }

                is HopOutcome.Wrapper -> {
                    val next = result.candidates.firstOrNull { it != currentUrl }
                    if (next == null || hop == 2) {
                        return@withContext ResolvedStream(
                            url = currentUrl,
                            extension = currentExt,
                            isPlaylist = false,
                            isLive = false,
                            mimeType = result.mimeType,
                            needsProxy = false,
                            referer = lastReferer,
                            origin = effectiveOrigin,
                            userAgent = userAgent,
                            cookies = mergedCookies,
                            errorMessage = "That link returned a page/playlist wrapper with no direct video inside."
                        )
                    }
                    // Keep wrapper URL as referer if none was set
                    if (lastReferer.isNullOrBlank()) lastReferer = result.finalUrl
                    currentUrl = next
                    currentExt = guessExtensionFromUrl(next).ifBlank { currentExt }
                    resolvedFromWrapper = true
                }

                is HopOutcome.HttpError -> {
                    val hint = when (result.code) {
                        401, 403 -> "Stream rejected access (HTTP ${result.code}). Try reloading the video in the Browser tab."
                        404, 410 -> "Stream link expired or was removed (HTTP ${result.code})."
                        else -> "Server returned HTTP ${result.code}."
                    }
                    return@withContext ResolvedStream(
                        url = currentUrl,
                        extension = currentExt,
                        isPlaylist = currentExt in setOf("m3u8", "m3u", "mpd", "ism"),
                        isLive = false,
                        mimeType = null,
                        needsProxy = false,
                        referer = lastReferer,
                        origin = effectiveOrigin,
                        userAgent = userAgent,
                        cookies = mergedCookies,
                        errorMessage = hint
                    )
                }

                is HopOutcome.NetworkFailure -> {
                    // Fall back to trying via proxy/LibVLC directly if preflight timed out
                    val hasHeaders = !lastReferer.isNullOrBlank() ||
                        !effectiveOrigin.isNullOrBlank() ||
                        !mergedCookies.isNullOrBlank()
                    return@withContext ResolvedStream(
                        url = currentUrl,
                        extension = currentExt.ifBlank { "m3u8" },
                        isPlaylist = currentExt in setOf("m3u8", "m3u", "mpd", "ism", ""),
                        isLive = false,
                        mimeType = null,
                        needsProxy = hasHeaders,
                        referer = lastReferer,
                        origin = effectiveOrigin,
                        userAgent = userAgent,
                        cookies = mergedCookies,
                        resolvedFromWrapper = resolvedFromWrapper
                    )
                }
            }
        }

        ResolvedStream(
            url = currentUrl,
            extension = currentExt.ifBlank { "m3u8" },
            isPlaylist = currentExt in setOf("m3u8", "m3u", "mpd", "ism"),
            isLive = false,
            mimeType = null,
            needsProxy = true,
            referer = lastReferer,
            origin = effectiveOrigin,
            userAgent = userAgent,
            cookies = cookies,
            resolvedFromWrapper = resolvedFromWrapper
        )
    }

    /**
     * Resolves redirect-based or wrapper addon URLs (e.g. Debrid / Stremio `/resolve/...` links)
     * into the underlying direct video URL without downloading the media file.
     * Falls back to [url] if resolution fails.
     */
    suspend fun resolveDirectUrl(
        url: String,
        fallbackExtension: String,
        referer: String?,
        origin: String?,
        userAgent: String?,
        cookies: String?
    ): String = withContext(Dispatchers.IO) {
        val effectiveOrigin = origin?.takeIf { it.isNotBlank() } ?: deriveOrigin(referer)
        val mergedCookies = cookies?.takeIf { it.isNotBlank() }
            ?: runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()

        // Fast 0-byte HEAD redirect follow first (handles most Debrid/addon 302 links cleanly)
        val headCandidate = runCatching {
            val builder = Request.Builder()
                .url(url)
                .header("Accept", "*/*")
            if (!referer.isNullOrBlank()) builder.header("Referer", referer)
            if (!effectiveOrigin.isNullOrBlank()) builder.header("Origin", effectiveOrigin)
            if (!userAgent.isNullOrBlank()) builder.header("User-Agent", userAgent)
            if (!mergedCookies.isNullOrBlank()) builder.header("Cookie", mergedCookies)
            client.newCall(builder.head().build()).execute().use { response ->
                val finalUrl = response.request.url.toString()
                val contentType = response.header("Content-Type")
                    ?.substringBefore(';')
                    ?.trim()
                    ?.lowercase(Locale.US)
                    .orEmpty()
                val isWrapperLike = contentType.startsWith("text/html") || contentType.contains("json")
                if (finalUrl != url && !isWrapperLike) {
                    finalUrl
                } else {
                    null
                }
            }
        }.getOrNull()
        if (!headCandidate.isNullOrBlank()) {
            return@withContext headCandidate
        }

        // Fall back to full GET redirect + JSON/HTML wrapper unwrapping
        val resolved = resolveBeforeCast(
            url = url,
            fallbackExtension = fallbackExtension,
            referer = referer,
            origin = origin,
            userAgent = userAgent,
            cookies = mergedCookies
        )
        if (resolved.errorMessage == null && resolved.url.isNotBlank()) {
            resolved.url
        } else {
            url
        }
    }

    private sealed class HopOutcome {
        data class DirectStream(
            val finalUrl: String,
            val extension: String,
            val mimeType: String?,
            val isPlaylist: Boolean,
            val isLive: Boolean,
            val droppedOrigin: Boolean = false,
            val droppedReferer: Boolean = false
        ) : HopOutcome()

        data class Wrapper(
            val finalUrl: String,
            val mimeType: String?,
            val candidates: List<String>
        ) : HopOutcome()

        data class HttpError(val code: Int) : HopOutcome()
        data object NetworkFailure : HopOutcome()
    }

    private fun inspectHop(
        url: String,
        referer: String?,
        origin: String?,
        userAgent: String?,
        cookies: String?
    ): HopOutcome {
        return try {
            fun sanitizeHeader(value: String?): String? =
                value?.replace("\r", "")?.replace("\n", "")?.trim()?.takeIf { it.isNotEmpty() }

            fun buildReq(includeOrigin: Boolean, includeReferer: Boolean): Request {
                val builder = Request.Builder()
                    .url(url)
                    .header("Accept", "*/*")
                    .header("Accept-Language", "en-US,en;q=0.9")
                if (includeReferer) sanitizeHeader(referer)?.let { builder.header("Referer", it) }
                if (includeOrigin) sanitizeHeader(origin)?.let { builder.header("Origin", it) }
                sanitizeHeader(userAgent)?.let { builder.header("User-Agent", it) }
                sanitizeHeader(cookies)?.let { builder.header("Cookie", it) }
                return builder.get().build()
            }

            var droppedOrigin = false
            var droppedReferer = false
            var respObj = client.newCall(
                buildReq(
                    includeOrigin = !origin.isNullOrBlank(),
                    includeReferer = !referer.isNullOrBlank()
                )
            ).execute()
            if ((respObj.code == 401 || respObj.code == 403) && !origin.isNullOrBlank()) {
                respObj.close()
                droppedOrigin = true
                respObj = client.newCall(
                    buildReq(
                        includeOrigin = false,
                        includeReferer = !referer.isNullOrBlank()
                    )
                ).execute()
            }
            if ((respObj.code == 401 || respObj.code == 403) && !referer.isNullOrBlank()) {
                respObj.close()
                droppedOrigin = true
                droppedReferer = true
                respObj = client.newCall(
                    buildReq(
                        includeOrigin = false,
                        includeReferer = false
                    )
                ).execute()
            }

            respObj.use { response ->
                if (!response.isSuccessful && response.code != 206) {
                    return HopOutcome.HttpError(response.code)
                }
                val finalUrl = response.request.url.toString()
                val contentType = response.header("Content-Type")
                    ?.substringBefore(';')
                    ?.trim()
                    ?.lowercase(Locale.US)
                    .orEmpty()

                val isTextLike = contentType.startsWith("text/") ||
                    contentType.contains("json") ||
                    contentType.contains("xml") ||
                    contentType.contains("javascript") ||
                    contentType.contains("mpegurl") ||
                    contentType.contains("ms-sstr") ||
                    contentType.isBlank() ||
                    contentType == "application/octet-stream"

                val maxBytes = if (isTextLike) 32_768 else 4_096
                val (bytes, len) = readUpTo(response, maxBytes)
                val sig = VideoStreamExtractor.detectManifestOrMediaFormat(bytes, len)

                if (sig != null) {
                    return HopOutcome.DirectStream(
                        finalUrl = finalUrl,
                        extension = sig.extension,
                        mimeType = sig.mimeType,
                        isPlaylist = sig.isPlaylist,
                        isLive = sig.isLive,
                        droppedOrigin = droppedOrigin,
                        droppedReferer = droppedReferer
                    )
                }

                val isDirectPlaylistMime = contentType == "application/vnd.apple.mpegurl" ||
                    contentType == "application/x-mpegurl" ||
                    contentType == "audio/mpegurl" ||
                    contentType == "audio/x-mpegurl" ||
                    contentType == "application/dash+xml" ||
                    contentType == "application/vnd.ms-sstr+xml"
                if (isDirectPlaylistMime) {
                    val ext = when {
                        contentType.contains("dash") -> "mpd"
                        contentType.contains("ms-sstr") -> "ism"
                        else -> "m3u8"
                    }
                    return HopOutcome.DirectStream(
                        finalUrl = finalUrl,
                        extension = ext,
                        mimeType = contentType,
                        isPlaylist = true,
                        isLive = true,
                        droppedOrigin = droppedOrigin,
                        droppedReferer = droppedReferer
                    )
                }

                if (contentType.startsWith("video/")) {
                    return HopOutcome.DirectStream(
                        finalUrl = finalUrl,
                        extension = guessExtensionFromMime(contentType)
                            .ifBlank { guessExtensionFromUrl(finalUrl) }
                            .ifBlank { "mp4" },
                        mimeType = contentType,
                        isPlaylist = false,
                        isLive = false,
                        droppedOrigin = droppedOrigin,
                        droppedReferer = droppedReferer
                    )
                }

                // Treat JSON / HTML / plain text that wasn't #EXTM3U as a potential playlist wrapper
                if (isTextLike && len > 0) {
                    val bodyText = String(bytes, 0, len, Charsets.UTF_8)
                    val candidates = extractPlayableUrlsFromPayload(bodyText, finalUrl)
                    return HopOutcome.Wrapper(
                        finalUrl = finalUrl,
                        mimeType = contentType.takeIf { it.isNotBlank() },
                        candidates = candidates
                    )
                }

                HopOutcome.DirectStream(
                    finalUrl = finalUrl,
                    extension = guessExtensionFromUrl(finalUrl).ifBlank { "mp4" },
                    mimeType = contentType.takeIf { it.isNotBlank() },
                    isPlaylist = false,
                    isLive = false,
                    droppedOrigin = droppedOrigin,
                    droppedReferer = droppedReferer
                )
            }
        } catch (_: Exception) {
            HopOutcome.NetworkFailure
        }
    }

    private fun readUpTo(response: okhttp3.Response, maxBytes: Int): Pair<ByteArray, Int> {
        val body = response.body ?: return ByteArray(0) to 0
        val buffer = ByteArray(maxBytes)
        var total = 0
        val stream = body.byteStream()
        while (total < maxBytes) {
            val count = stream.read(buffer, total, maxBytes - total)
            if (count <= 0) break
            total += count
        }
        return buffer to total
    }

    fun deriveOrigin(referer: String?): String? {
        if (referer.isNullOrBlank()) return null
        return try {
            val uri = URI(referer)
            val scheme = uri.scheme ?: return null
            val host = uri.host ?: return null
            val portPart = if (uri.port > 0 && uri.port != 80 && uri.port != 443) ":${uri.port}" else ""
            "$scheme://$host$portPart"
        } catch (_: Exception) {
            null
        }
    }

    private fun guessExtensionFromMime(mime: String): String = when (mime) {
        "video/mp4", "video/x-m4v" -> "mp4"
        "video/x-matroska" -> "mkv"
        "video/webm" -> "webm"
        "video/quicktime" -> "mov"
        "video/x-msvideo" -> "avi"
        "video/x-flv" -> "flv"
        "video/mp2t", "video/vnd.dlna.mpeg-tts" -> "ts"
        "video/mpeg" -> "mpg"
        else -> ""
    }

    private fun guessExtensionFromUrl(url: String): String {
        val lower = url.lowercase(Locale.US)
        val candidates = listOf("m3u8", "mpd", "m3u", "ism", "m2ts", "mts", "ts", "mp4", "mkv", "webm", "flv", "mov", "avi")
        return candidates.firstOrNull { ext ->
            Regex("""\.$ext(?:$|[/?#&])""").containsMatchIn(lower)
        }.orEmpty()
    }
}
