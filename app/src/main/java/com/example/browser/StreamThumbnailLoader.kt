package com.example.browser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.LruCache
import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Generates and caches lightweight video preview thumbnails for extracted browser streams.
 * - For direct video files (MP4/MKV/M2TS/TS/WebM/etc.): extracts a keyframe via [MediaMetadataRetriever]
 *   forwarding Referer/Origin/User-Agent/Cookie headers.
 * - For HLS (`.m3u8`) playlists: follows master -> variant playlist, attempts direct
 *   retriever preview, and falls back to grabbing a frame from the latest `.ts`/`.mp4` segment
 *   into a tiny temporary cache file that is deleted immediately after decoding.
 * - Falls back to the page's `<video poster>` / `og:image` URL when frame extraction is unavailable.
 */
object StreamThumbnailLoader {

    private val cache = object : LruCache<String, Bitmap>(24) {}
    private val semaphore = Semaphore(2)
    private val failedUrls = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    fun getCached(url: String): Bitmap? = cache.get(url)

    suspend fun loadPreview(context: Context, stream: DetectedStream): Bitmap? {
        cache.get(stream.url)?.let { return it }
        if (stream.url in failedUrls) return null

        return withContext(Dispatchers.IO) {
            semaphore.withPermit {
                cache.get(stream.url)?.let { return@withPermit it }
                if (stream.url in failedUrls) return@withPermit null

                val headers = buildHeaders(stream)
                val bitmap = try {
                    when {
                        stream.extension.equals("m3u8", ignoreCase = true) ||
                            stream.extension.equals("m3u", ignoreCase = true) -> {
                            extractHlsThumbnail(context.cacheDir, stream.url, headers)
                                ?: extractViaRetriever(stream.url, headers)
                        }
                        stream.isPlaylist -> {
                            extractViaRetriever(stream.url, headers)
                        }
                        else -> {
                            extractViaRetriever(stream.url, headers)
                        }
                    } ?: stream.posterUrl?.let { fetchImage(it, headers) }
                } catch (_: Exception) {
                    null
                }

                if (bitmap != null) {
                    val scaled = scaleDown(bitmap, maxWidth = 320)
                    cache.put(stream.url, scaled)
                    scaled
                } else {
                    if (failedUrls.size > 150) failedUrls.clear()
                    failedUrls.add(stream.url)
                    null
                }
            }
        }
    }

    fun clearFailures() {
        failedUrls.clear()
    }

    private fun buildHeaders(stream: DetectedStream): Map<String, String> {
        val map = linkedMapOf<String, String>()
        if (!stream.referer.isNullOrBlank()) map["Referer"] = stream.referer
        if (!stream.origin.isNullOrBlank()) map["Origin"] = stream.origin
        if (!stream.userAgent.isNullOrBlank()) map["User-Agent"] = stream.userAgent
        val cookie = runCatching { CookieManager.getInstance().getCookie(stream.url) }.getOrNull()
        if (!cookie.isNullOrBlank()) map["Cookie"] = cookie
        return map
    }

    private fun extractViaRetriever(url: String, headers: Map<String, String>): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(url, headers)
            retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun extractViaFileRetriever(file: File): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.frameAtTime
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun extractHlsThumbnail(
        cacheDir: File,
        playlistUrl: String,
        headers: Map<String, String>
    ): Bitmap? {
        val (resolvedPlaylistUrl, text) = fetchText(playlistUrl, headers, maxBytes = 64 * 1024) ?: return null
        if (!text.trimStart().startsWith("#EXTM3U")) return null

        val variantUrl = pickBestVariantUrl(resolvedPlaylistUrl, text)
        val (mediaPlaylistUrl, mediaText) = if (variantUrl != null) {
            fetchText(variantUrl, headers, maxBytes = 64 * 1024) ?: return null
        } else {
            resolvedPlaylistUrl to text
        }

        // Try direct MediaMetadataRetriever on the variant playlist first (fast when supported)
        extractViaRetriever(mediaPlaylistUrl, headers)?.let { return it }

        // Otherwise grab the first/latest segment (capped at 2.5 MB) to decode a single keyframe
        val segmentUrl = pickSegmentUrl(mediaPlaylistUrl, mediaText) ?: return null
        val tempFile = File.createTempFile("cb_prev_", ".ts", cacheDir)
        return try {
            if (!downloadCapped(segmentUrl, headers, tempFile, maxBytes = 2_500_000)) {
                null
            } else {
                extractViaFileRetriever(tempFile)
            }
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    private fun pickBestVariantUrl(baseUrl: String, manifest: String): String? {
        val lines = manifest.lines().map { it.trim() }
        var bestUrl: String? = null
        var bestBw = Int.MAX_VALUE // Pick a modest quality variant for fast preview loading
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
                val bw = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)
                    .find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1_000_000
                val next = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                if (!next.isNullOrBlank()) {
                    // Prefer the lowest-to-mid variant (>= 300 kbps) so thumbnail loads quickly
                    val rank = if (bw in 300_000..1_800_000) bw else bw + 10_000_000
                    if (rank < bestBw) {
                        bestBw = rank
                        bestUrl = resolveUrl(baseUrl, next)
                    }
                }
            }
            i++
        }
        return bestUrl
    }

    private fun pickSegmentUrl(baseUrl: String, manifest: String): String? {
        val candidates = manifest.lines()
            .map { it.trim() }
            .filter { it.isNotBlank() && !it.startsWith("#") }
        val chosen = candidates.lastOrNull() ?: return null
        return resolveUrl(baseUrl, chosen)
    }

    private fun resolveUrl(baseUrl: String, ref: String): String {
        return try {
            java.net.URI(baseUrl).resolve(ref).toString()
        } catch (_: Exception) {
            if (ref.startsWith("http", ignoreCase = true)) ref else baseUrl
        }
    }

    private fun fetchText(
        url: String,
        headers: Map<String, String>,
        maxBytes: Int
    ): Pair<String, String>? {
        return try {
            val builder = Request.Builder().url(url).header("Accept", "*/*")
            headers.forEach { (k, v) -> builder.header(k, v) }
            client.newCall(builder.get().build()).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) return null
                val body = resp.body ?: return null
                val buf = ByteArray(maxBytes)
                var total = 0
                val stream = body.byteStream()
                while (total < maxBytes) {
                    val n = stream.read(buf, total, maxBytes - total)
                    if (n <= 0) break
                    total += n
                }
                resp.request.url.toString() to String(buf, 0, total, Charsets.UTF_8)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun downloadCapped(
        url: String,
        headers: Map<String, String>,
        target: File,
        maxBytes: Int
    ): Boolean {
        return try {
            val builder = Request.Builder().url(url).header("Accept", "*/*")
            headers.forEach { (k, v) -> builder.header(k, v) }
            client.newCall(builder.get().build()).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) return false
                val body = resp.body ?: return false
                target.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    val stream = body.byteStream()
                    while (total < maxBytes) {
                        val n = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        total += n
                    }
                    total > 8 * 1024
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun fetchImage(url: String, headers: Map<String, String>): Bitmap? {
        return try {
            val builder = Request.Builder().url(url)
            headers.forEach { (k, v) -> builder.header(k, v) }
            client.newCall(builder.get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun scaleDown(bitmap: Bitmap, maxWidth: Int): Bitmap {
        if (bitmap.width <= maxWidth) return bitmap
        val ratio = maxWidth.toFloat() / bitmap.width.toFloat()
        val height = (bitmap.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, maxWidth, height, true)
    }
}
