package com.example.browser

import android.webkit.CookieManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Collections
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Lightweight background HTTP prober that peeks at response `Content-Type`,
 * `Content-Length`, and the first 4 KB of ambiguous/disguised URLs and manifests
 * so CastBeam can verify real streams, drop tiny ad stubs, and parse HLS/DASH
 * resolution, live status, and variant counts.
 */
class NetworkStreamProber(
    private val onStreamFound: (DetectedStream) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val semaphore = Semaphore(4)
    private val probedUrls: MutableSet<String> =
        Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    fun maybeProbe(
        url: String,
        headers: Map<String, String>?,
        pageUrl: String?,
        pageTitle: String?,
        defaultUserAgent: String?
    ) {
        if (!VideoStreamExtractor.shouldProbeInBackground(url, headers, pageUrl)) return
        if (!probedUrls.add(url)) return
        if (probedUrls.size > 300) {
            probedUrls.clear()
            probedUrls.add(url)
        }

        val referer = headers?.entries
            ?.firstOrNull { it.key.equals("Referer", ignoreCase = true) }
            ?.value
            ?: pageUrl?.takeIf { it.isNotBlank() }
        val origin = headers?.entries
            ?.firstOrNull { it.key.equals("Origin", ignoreCase = true) }
            ?.value
        val userAgent = headers?.entries
            ?.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value
            ?: defaultUserAgent

        scope.launch {
            semaphore.withPermit {
                probeOnce(url, referer, origin, userAgent, pageTitle)
            }
        }
    }

    fun clearCache() {
        probedUrls.clear()
    }

    fun cancel() {
        probedUrls.clear()
        scope.coroutineContext[Job]?.let { job ->
            job.children.forEach { it.cancel() }
        }
    }

    private fun probeOnce(
        url: String,
        referer: String?,
        origin: String?,
        userAgent: String?,
        pageTitle: String?
    ) {
        try {
            val effectiveOrigin = origin?.takeIf { it.isNotBlank() } ?: StreamResolver.deriveOrigin(referer)
            val builder = Request.Builder()
                .url(url)
                .header("Accept", "*/*")
            if (!referer.isNullOrBlank()) builder.header("Referer", referer)
            if (!effectiveOrigin.isNullOrBlank()) builder.header("Origin", effectiveOrigin)
            if (!userAgent.isNullOrBlank()) builder.header("User-Agent", userAgent)
            val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
            if (!cookie.isNullOrBlank()) builder.header("Cookie", cookie)

            client.newCall(builder.get().build()).execute().use { response ->
                if (!response.isSuccessful && response.code != 206) return
                val finalUrl = response.request.url.toString()
                if (AdBlockEngine.isExplicitVideoAdUrl(finalUrl)) return
                val contentType = response.header("Content-Type")
                    ?.substringBefore(';')
                    ?.trim()
                    ?.lowercase(Locale.US)
                    .orEmpty()
                val contentLength = parseContentLength(
                    response.header("Content-Length"),
                    response.header("Content-Range")
                )

                val isTextStatic = contentType.startsWith("text/html") ||
                    contentType.startsWith("text/css") ||
                    contentType.startsWith("application/javascript") ||
                    contentType.startsWith("text/javascript") ||
                    contentType.startsWith("image/svg") ||
                    contentType.startsWith("font/")
                val isJsonOrWrapper = contentType.contains("json") ||
                    contentType.startsWith("text/plain") ||
                    finalUrl.contains("load-playlist", ignoreCase = true) ||
                    finalUrl.contains("/playlist/", ignoreCase = true)
                val isManifestCandidate = contentType.contains("mpegurl") ||
                    contentType.contains("dash+xml") ||
                    contentType.contains("ms-sstr") ||
                    finalUrl.contains(".m3u8", ignoreCase = true) ||
                    finalUrl.contains(".mpd", ignoreCase = true) ||
                    finalUrl.contains(".m3u", ignoreCase = true)

                val maxPeek = when {
                    isJsonOrWrapper -> 65_536
                    isManifestCandidate -> 32_768
                    isTextStatic -> 1_024
                    else -> 4_096
                }
                val (bytes, readLen) = readUpTo(response, maxPeek)
                val sig = VideoStreamExtractor.detectManifestOrMediaFormat(bytes, readLen)

                if (sig != null) {
                    val detected = VideoStreamExtractor.inspect(
                        rawUrl = finalUrl,
                        mimeType = sig.mimeType,
                        pageTitle = pageTitle,
                        referer = referer,
                        origin = effectiveOrigin,
                        userAgent = userAgent,
                        frameUrl = referer,
                        source = if (sig.isPlaylist) "Manifest" else "Probe",
                        forcePlaylist = sig.isPlaylist,
                        forceMasterPlaylist = sig.isMasterPlaylist,
                        forcedExtension = sig.extension,
                        verified = true,
                        isLive = sig.isLive,
                        durationSeconds = sig.durationSeconds,
                        resolution = sig.resolution,
                        bandwidthKbps = sig.bandwidthKbps,
                        variantCount = sig.variantCount,
                        contentLengthBytes = contentLength
                    ) ?: return
                    if (!detected.isJunk) {
                        onStreamFound(detected)
                    }
                    return
                }

                // Drill down into JSON / text playlist wrappers like `load-playlist-multi`
                if ((isJsonOrWrapper || contentType.startsWith("text/html")) && readLen > 0) {
                    val bodyText = String(bytes, 0, readLen, Charsets.UTF_8)
                    val innerUrls = StreamResolver.extractPlayableUrlsFromPayload(bodyText, finalUrl)
                    for (inner in innerUrls.take(8)) {
                        val sub = VideoStreamExtractor.inspect(
                            rawUrl = inner,
                            pageTitle = pageTitle,
                            referer = referer ?: finalUrl,
                            origin = effectiveOrigin,
                            userAgent = userAgent,
                            frameUrl = referer ?: finalUrl,
                            source = "Resolved",
                            verified = false
                        )
                        if (sub != null && !sub.isJunk) {
                            onStreamFound(sub)
                        }
                    }
                    if (innerUrls.isNotEmpty()) {
                        return
                    }
                }

                if (isTextStatic) return

                val isDirectPlaylistMime = contentType == "application/vnd.apple.mpegurl" ||
                    contentType == "application/x-mpegurl" ||
                    contentType == "audio/mpegurl" ||
                    contentType == "audio/x-mpegurl" ||
                    contentType == "application/dash+xml" ||
                    contentType == "application/vnd.ms-sstr+xml"
                val isDirectVideoMime = contentType.startsWith("video/")

                if (isDirectPlaylistMime || isDirectVideoMime) {
                    val detected = VideoStreamExtractor.inspect(
                        rawUrl = finalUrl,
                        mimeType = contentType,
                        pageTitle = pageTitle,
                        referer = referer,
                        origin = effectiveOrigin,
                        userAgent = userAgent,
                        source = "Probe",
                        forcePlaylist = isDirectPlaylistMime,
                        verified = true,
                        contentLengthBytes = contentLength
                    ) ?: return
                    if (!detected.isJunk) {
                        onStreamFound(detected)
                    }
                }
            }
        } catch (_: Exception) {
            // Silently ignore timeouts/canceled requests during browsing
        }
    }

    private fun parseContentLength(lengthHeader: String?, rangeHeader: String?): Long? {
        rangeHeader?.substringAfter('/', "")?.trim()?.toLongOrNull()?.let {
            if (it > 0L) return it
        }
        return lengthHeader?.trim()?.toLongOrNull()?.takeIf { it > 0L }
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
}
