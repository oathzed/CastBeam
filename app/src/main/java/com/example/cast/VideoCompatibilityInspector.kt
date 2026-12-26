package com.example.cast

import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import com.example.browser.LocalStreamProxy
import com.example.vlc.CastEngineSettings
import com.example.vlc.CastProtocol
import com.example.vlc.ChromecastCapabilities
import com.example.vlc.ChromecastVideoMode
import com.example.vlc.DiscoveredRenderer
import com.example.vlc.VideoStreamInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

private const val INSPECTOR_TAG = "VideoCompatInspector"
private const val DEFAULT_CHROME_UA =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

/**
 * Inspects stream URLs, HLS/DASH manifests, and container headers to detect video codecs,
 * bit-depth, HDR, and resolutions (such as HEVC, AV1, 10-bit H.264, VP9, MPEG-4 ASP, or 4K)
 * that older Chromecasts silently drop (resulting in audio-only / black-screen playback).
 */
object VideoCompatibilityInspector {

    private val HEVC_HINT = Regex("""(?i)(?:^|[\s._\-\[\]()/+])(x265|h[\s._-]?265|hevc|hev1|hvc1)(?:$|[\s._\-\[\]()/+])""")
    private val AV1_HINT = Regex("""(?i)(?:^|[\s._\-\[\]()/+])(av1|av01)(?:$|[\s._\-\[\]()/+])""")
    private val VP9_HINT = Regex("""(?i)(?:^|[\s._\-\[\]()/+])(vp9|vp09)(?:$|[\s._\-\[\]()/+])""")
    private val H264_HINT = Regex("""(?i)(?:^|[\s._\-\[\]()/+])(x264|h[\s._-]?264|avc1?)(?:$|[\s._\-\[\]()/+])""")
    private val MPEG4_HINT = Regex("""(?i)(?:^|[\s._\-\[\]()/+])(xvid|divx|mp4v)(?:$|[\s._\-\[\]()/+])""")
    private val TEN_BIT_HINT = Regex("""(?i)(?:^|[\s._\-\[\]()/+])(10[\s._-]?bit|hi10p?|yuv420p10|p010|main10)(?:$|[\s._\-\[\]()/+])""")
    private val HDR_HINT = Regex("""(?i)(?:^|[\s._\-\[\]()/+])(hdr|hdr10\+?|dolby[\s._-]?vision|dovi|hlg)(?:$|[\s._\-\[\]()/+])""")
    private val RES_4K_HINT = Regex("""(?i)(?:^|[\s._\-\[\]()/+])(2160p|4k|uhd)(?:$|[\s._\-\[\]()/+])""")
    private val RES_1440_HINT = Regex("""(?i)(?:^|[\s._\-\[\]()/+])(1440p)(?:$|[\s._\-\[\]()/+])""")
    private val RES_1080_HINT = Regex("""(?i)(?:^|[\s._\-\[\]()/+])(1080p|fhd)(?:$|[\s._\-\[\]()/+])""")
    private val RES_720_HINT = Regex("""(?i)(?:^|[\s._\-\[\]()/+])(720p)(?:$|[\s._\-\[\]()/+])""")
    private val HLS_CODECS_REGEX = Regex("""CODECS="([^"]+)"""")
    private val HLS_RES_REGEX = Regex("""RESOLUTION=(\d+)x(\d+)""")

    fun inferFromHints(
        title: String? = null,
        url: String? = null,
        codecHint: String? = null,
        resolutionPixels: Int? = null
    ): VideoStreamInfo {
        val text = listOfNotNull(title, codecHint, url).joinToString(" ")
        val codec = when {
            HEVC_HINT.containsMatchIn(text) -> "hevc"
            AV1_HINT.containsMatchIn(text) -> "av1"
            VP9_HINT.containsMatchIn(text) -> "vp9"
            MPEG4_HINT.containsMatchIn(text) -> "mpeg4"
            H264_HINT.containsMatchIn(text) -> "h264"
            else -> null
        }
        val isHdr = HDR_HINT.containsMatchIn(text)
        val is10Bit = isHdr || TEN_BIT_HINT.containsMatchIn(text)
        val (w, h) = when {
            (resolutionPixels ?: 0) >= 2160 || RES_4K_HINT.containsMatchIn(text) -> 3840 to 2160
            (resolutionPixels ?: 0) >= 1440 || RES_1440_HINT.containsMatchIn(text) -> 2560 to 1440
            (resolutionPixels ?: 0) == 1080 || RES_1080_HINT.containsMatchIn(text) -> 1920 to 1080
            (resolutionPixels ?: 0) == 720 || RES_720_HINT.containsMatchIn(text) -> 1280 to 720
            else -> null to null
        }
        return VideoStreamInfo(
            codec = codec,
            width = w,
            height = h,
            is10Bit = is10Bit,
            isHdr = isHdr,
            h264HighProfileUnsupported = codec == "h264" && is10Bit,
            inspected = false
        )
    }

    fun normalizeCodec(raw: String?): String? {
        val c = raw?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            c.contains("hevc") || c.contains("h265") || c.contains("h.265") ||
                c.startsWith("hev1") || c.startsWith("hvc1") || c == "x265" -> "hevc"
            c.contains("av01") || c == "av1" || c.contains("video/av01") -> "av1"
            c.contains("vp9") || c.startsWith("vp09") || c == "vp90" -> "vp9"
            c.contains("vp8") || c.startsWith("vp08") || c == "vp80" -> "vp8"
            c.contains("avc") || c.contains("h264") || c.contains("h.264") || c == "x264" -> "h264"
            c.contains("mp4v") || c.contains("mpeg4") || c.contains("xvid") ||
                c.contains("divx") || c.startsWith("dx50") -> "mpeg4"
            c.contains("mp2v") || c.contains("mpeg2") || c == "mpgv" -> "mpeg2"
            c.contains("vc-1") || c.contains("vc1") || c.startsWith("wvc1") || c.startsWith("wmv") -> "vc1"
            c.contains("theora") || c == "theo" -> "theora"
            c.contains("3gpp") || c == "h263" -> "h263"
            else -> c
        }
    }

    fun requiresVideoTranscode(
        renderer: DiscoveredRenderer?,
        settings: CastEngineSettings,
        videoInfo: VideoStreamInfo?
    ): Boolean {
        if (renderer == null || renderer.protocol != CastProtocol.CHROMECAST) return false
        return when (settings.chromecastVideoMode) {
            ChromecastVideoMode.FORCE_H264 -> true
            ChromecastVideoMode.DIRECT -> false
            ChromecastVideoMode.AUTO -> {
                if (videoInfo == null) return false
                val caps = ChromecastCapabilities.forRenderer(renderer)
                val codec = normalizeCodec(videoInfo.codec)
                if (codec == "hevc" && !caps.supportsHevc) return true
                if (codec == "av1" && !caps.supportsAv1) return true
                if (codec == "vp9" && !caps.supportsVp9) return true
                if (codec in setOf("mpeg4", "mpeg2", "vc1", "theora", "h263")) return true
                if (videoInfo.h264HighProfileUnsupported) return true
                if (videoInfo.is10Bit && (codec == null || codec == "h264") && !caps.supports10BitH264) return true
                if (videoInfo.isHdr && !caps.supportsHevc) return true
                val w = videoInfo.width ?: 0
                val h = videoInfo.height ?: 0
                (w > caps.maxWidth || h > caps.maxHeight)
            }
        }
    }

    fun canUseDirectCastV2(
        renderer: DiscoveredRenderer?,
        extension: String,
        settings: CastEngineSettings,
        videoInfo: VideoStreamInfo?
    ): Boolean {
        // Route all Chromecast playback through LibVLC for consistent buffering,
        // reconnection, seeking, and codec compatibility handling.
        return false
    }

    suspend fun inspect(
        url: String,
        extension: String,
        title: String? = null,
        codecHint: String? = null,
        resolutionPixels: Int? = null,
        mimeType: String? = null,
        referer: String? = null,
        origin: String? = null,
        userAgent: String? = null,
        cookies: String? = null,
        renderer: DiscoveredRenderer? = null,
        settings: CastEngineSettings = CastEngineSettings()
    ): VideoStreamInfo {
        val hints = inferFromHints(
            title = title,
            url = url,
            codecHint = codecHint,
            resolutionPixels = resolutionPixels
        )

        if (settings.chromecastVideoMode != ChromecastVideoMode.AUTO) {
            return hints
        }
        if (renderer != null && requiresVideoTranscode(renderer, settings, hints)) {
            return hints
        }
        if (url.isBlank() || LocalStreamProxy.isProxyUrl(url)) {
            return hints
        }
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return hints
        }

        val inspected = withTimeoutOrNull(2_800L) {
            withContext(Dispatchers.IO) {
                val extLower = extension.lowercase(Locale.US)
                val isPlaylist = extLower == "m3u8" || extLower == "mpd" ||
                    mimeType?.contains("mpegurl", ignoreCase = true) == true ||
                    mimeType?.contains("dash+xml", ignoreCase = true) == true

                val probed = if (isPlaylist) {
                    inspectPlaylistManifest(url, referer, origin, userAgent, cookies)
                } else {
                    inspectWithMediaExtractor(url, referer, origin, userAgent, cookies)
                        ?: inspectMp4BoxesFallback(url, referer, origin, userAgent, cookies)
                }
                probed
            }
        }

        return mergeInfo(hints, inspected)
    }

    private fun mergeInfo(hints: VideoStreamInfo, probed: VideoStreamInfo?): VideoStreamInfo {
        if (probed == null) return hints
        val mergedCodec = probed.codec ?: hints.codec
        val mergedIs10Bit = probed.is10Bit || (hints.is10Bit && (mergedCodec == null || mergedCodec == "h264" || mergedCodec == "hevc"))
        val mergedHdr = probed.isHdr || hints.isHdr
        return VideoStreamInfo(
            codec = mergedCodec,
            width = probed.width ?: hints.width,
            height = probed.height ?: hints.height,
            is10Bit = mergedIs10Bit,
            isHdr = mergedHdr,
            h264HighProfileUnsupported = probed.h264HighProfileUnsupported ||
                (mergedCodec == "h264" && mergedIs10Bit),
            inspected = probed.inspected
        )
    }

    private fun inspectPlaylistManifest(
        url: String,
        referer: String?,
        origin: String?,
        userAgent: String?,
        cookies: String?
    ): VideoStreamInfo? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2_200
                readTimeout = 2_200
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_CHROME_UA)
                referer?.takeIf { it.isNotBlank() }?.let { setRequestProperty("Referer", it) }
                origin?.takeIf { it.isNotBlank() }?.let { setRequestProperty("Origin", it) }
                cookies?.takeIf { it.isNotBlank() }?.let { setRequestProperty("Cookie", it) }
            }
            if (conn.responseCode !in 200..299) return null
            val bytes = conn.inputStream.use { input ->
                val buf = ByteArray(64 * 1024)
                var total = 0
                while (total < buf.size) {
                    val n = input.read(buf, total, buf.size - total)
                    if (n <= 0) break
                    total += n
                }
                String(buf, 0, total, Charsets.UTF_8)
            }
            if (bytes.isBlank()) return null

            var hasAvc = false
            var hasHevc = false
            var hasAv1 = false
            var hasVp9 = false
            var unsupportedH264 = false
            var maxW = 0
            var maxH = 0

            HLS_CODECS_REGEX.findAll(bytes).forEach { m ->
                val codecs = m.groupValues[1].lowercase(Locale.US)
                if (codecs.contains("hvc1") || codecs.contains("hev1")) hasHevc = true
                if (codecs.contains("av01")) hasAv1 = true
                if (codecs.contains("vp09") || codecs.contains("vp9")) hasVp9 = true
                if (codecs.contains("avc1")) {
                    hasAvc = true
                    if (codecs.contains("avc1.6e") || codecs.contains("avc1.7a") || codecs.contains("avc1.f4")) {
                        unsupportedH264 = true
                    }
                    // High/Main/Baseline level >= 5.0 (0x32 = 50)
                    val levelMatch = Regex("""avc1\.[0-9a-f]{4}([0-9a-f]{2})""").find(codecs)
                    val levelHex = levelMatch?.groupValues?.getOrNull(1)?.toIntOrNull(16)
                    if (levelHex != null && levelHex > 42) {
                        unsupportedH264 = true
                    }
                }
            }

            // DASH MPD codecs="hvc1..." or width="3840" height="2160"
            if (bytes.contains("<MPD", ignoreCase = true)) {
                val mpdCodecs = Regex("""codecs="([^"]+)"""", RegexOption.IGNORE_CASE).findAll(bytes)
                mpdCodecs.forEach { m ->
                    val c = m.groupValues[1].lowercase(Locale.US)
                    if (c.contains("hvc1") || c.contains("hev1")) hasHevc = true
                    if (c.contains("av01")) hasAv1 = true
                    if (c.contains("vp09") || c.contains("vp9")) hasVp9 = true
                    if (c.contains("avc1")) hasAvc = true
                }
                Regex("""width="(\d+)"[^>]*height="(\d+)"""").findAll(bytes).forEach { m ->
                    val w = m.groupValues[1].toIntOrNull() ?: 0
                    val h = m.groupValues[2].toIntOrNull() ?: 0
                    if (w > maxW) maxW = w
                    if (h > maxH) maxH = h
                }
            }

            HLS_RES_REGEX.findAll(bytes).forEach { m ->
                val w = m.groupValues[1].toIntOrNull() ?: 0
                val h = m.groupValues[2].toIntOrNull() ?: 0
                if (w > maxW) maxW = w
                if (h > maxH) maxH = h
            }

            // If playlist has ONLY HEVC/AV1/VP9 without any AVC fallback, report that codec;
            // if master playlist only has 4K variants (e.g. single-variant >1080p), preserve max resolution.
            val effectiveCodec = when {
                hasAv1 && !hasAvc -> "av1"
                hasHevc && !hasAvc -> "hevc"
                hasVp9 && !hasAvc -> "vp9"
                hasAvc -> "h264"
                else -> null
            }

            VideoStreamInfo(
                codec = effectiveCodec,
                width = maxW.takeIf { it > 0 },
                height = maxH.takeIf { it > 0 },
                is10Bit = unsupportedH264,
                isHdr = bytes.contains("VIDEO-RANGE=PQ", ignoreCase = true) ||
                    bytes.contains("VIDEO-RANGE=HLG", ignoreCase = true),
                h264HighProfileUnsupported = unsupportedH264,
                inspected = effectiveCodec != null || maxW > 0
            )
        } catch (t: Throwable) {
            Log.d(INSPECTOR_TAG, "Playlist inspection skipped for $url: ${t.message}")
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun inspectWithMediaExtractor(
        url: String,
        referer: String?,
        origin: String?,
        userAgent: String?,
        cookies: String?
    ): VideoStreamInfo? {
        val extractor = MediaExtractor()
        return try {
            val headers = buildMap<String, String> {
                put("User-Agent", userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_CHROME_UA)
                referer?.takeIf { it.isNotBlank() }?.let { put("Referer", it) }
                origin?.takeIf { it.isNotBlank() }?.let { put("Origin", it) }
                cookies?.takeIf { it.isNotBlank() }?.let { put("Cookie", it) }
            }
            extractor.setDataSource(url, headers)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME)?.lowercase(Locale.US).orEmpty()
                if (!mime.startsWith("video/")) continue

                val codec = when {
                    mime == MediaFormat.MIMETYPE_VIDEO_HEVC || mime.contains("hevc") -> "hevc"
                    mime == "video/av01" || mime.contains("av01") -> "av1"
                    mime == MediaFormat.MIMETYPE_VIDEO_VP9 || mime.contains("vp9") -> "vp9"
                    mime == MediaFormat.MIMETYPE_VIDEO_VP8 || mime.contains("vp8") -> "vp8"
                    mime == MediaFormat.MIMETYPE_VIDEO_AVC || mime.contains("avc") -> "h264"
                    mime == MediaFormat.MIMETYPE_VIDEO_MPEG4 || mime.contains("mp4v") -> "mpeg4"
                    mime == MediaFormat.MIMETYPE_VIDEO_MPEG2 -> "mpeg2"
                    mime == MediaFormat.MIMETYPE_VIDEO_H263 -> "h263"
                    else -> normalizeCodec(mime)
                }

                val width = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else null
                val height = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else null
                val profile = if (format.containsKey(MediaFormat.KEY_PROFILE)) format.getInteger(MediaFormat.KEY_PROFILE) else -1
                val level = if (format.containsKey(MediaFormat.KEY_LEVEL)) format.getInteger(MediaFormat.KEY_LEVEL) else -1
                val colorTransfer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                    format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                } else {
                    -1
                }

                val isAvc10Bit = codec == "h264" && profile in setOf(
                    MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileHigh422,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileHigh444
                )
                val isAvcLevelTooHigh = codec == "h264" && level > MediaCodecInfo.CodecProfileLevel.AVCLevel42
                val isHevc10Bit = codec == "hevc" && profile in setOf(
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10,
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
                )
                val isHdr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084 ||
                        colorTransfer == MediaFormat.COLOR_TRANSFER_HLG
                } else {
                    false
                }

                return VideoStreamInfo(
                    codec = codec,
                    width = width,
                    height = height,
                    is10Bit = isAvc10Bit || isHevc10Bit || isHdr,
                    isHdr = isHdr,
                    h264HighProfileUnsupported = isAvc10Bit || isAvcLevelTooHigh,
                    inspected = true
                )
            }
            null
        } catch (t: Throwable) {
            Log.d(INSPECTOR_TAG, "MediaExtractor failed for $url: ${t.message}")
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    /**
     * Lightweight fallback when [MediaExtractor] cannot parse an MP4/M4V/MOV over HTTP:
     * requests the first 256 KB to read `hvc1`/`hev1`/`av01`/`vp09`/`avc1`/`avcC` atoms.
     */
    private fun inspectMp4BoxesFallback(
        url: String,
        referer: String?,
        origin: String?,
        userAgent: String?,
        cookies: String?
    ): VideoStreamInfo? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2_000
                readTimeout = 2_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_CHROME_UA)
                setRequestProperty("Range", "bytes=0-262143")
                referer?.takeIf { it.isNotBlank() }?.let { setRequestProperty("Referer", it) }
                origin?.takeIf { it.isNotBlank() }?.let { setRequestProperty("Origin", it) }
                cookies?.takeIf { it.isNotBlank() }?.let { setRequestProperty("Cookie", it) }
            }
            if (conn.responseCode !in 200..299) return null
            val bytes = conn.inputStream.use { input ->
                val out = ByteArray(262144)
                var total = 0
                while (total < out.size) {
                    val n = input.read(out, total, out.size - total)
                    if (n <= 0) break
                    total += n
                }
                out.copyOf(total)
            }
            if (bytes.size < 32) return null

            val hasHevc = containsFourCc(bytes, "hvc1") || containsFourCc(bytes, "hev1") || containsFourCc(bytes, "hvcC")
            val hasAv1 = containsFourCc(bytes, "av01") || containsFourCc(bytes, "av1C")
            val hasVp9 = containsFourCc(bytes, "vp09") || containsFourCc(bytes, "vpcC")
            val hasMpeg4 = containsFourCc(bytes, "mp4v")
            val avcCIdx = indexOfFourCc(bytes, "avcC")

            var is10Bit = false
            var avcUnsupported = false
            if (avcCIdx >= 0 && avcCIdx + 8 < bytes.size) {
                // ISO 14496-15 AVCDecoderConfigurationRecord immediately follows 'avcC':
                // [0]=configurationVersion(1), [1]=AVCProfileIndication, [2]=profile_compat, [3]=AVCLevelIndication
                val profile = bytes[avcCIdx + 5].toInt() and 0xFF
                val level = bytes[avcCIdx + 7].toInt() and 0xFF
                if (profile == 110 || profile == 122 || profile == 244) {
                    is10Bit = true
                    avcUnsupported = true
                }
                if (level > 42) {
                    avcUnsupported = true
                }
            }

            val codec = when {
                hasHevc -> "hevc"
                hasAv1 -> "av1"
                hasVp9 -> "vp9"
                hasMpeg4 -> "mpeg4"
                avcCIdx >= 0 || containsFourCc(bytes, "avc1") -> "h264"
                else -> null
            } ?: return null

            VideoStreamInfo(
                codec = codec,
                is10Bit = is10Bit,
                h264HighProfileUnsupported = avcUnsupported,
                inspected = true
            )
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun containsFourCc(data: ByteArray, fourCc: String): Boolean =
        indexOfFourCc(data, fourCc) >= 0

    private fun indexOfFourCc(data: ByteArray, fourCc: String): Int {
        val needle = fourCc.toByteArray(Charsets.US_ASCII)
        if (needle.size != 4 || data.size < 4) return -1
        for (i in 0..(data.size - 4)) {
            if (data[i] == needle[0] &&
                data[i + 1] == needle[1] &&
                data[i + 2] == needle[2] &&
                data[i + 3] == needle[3]
            ) {
                return i
            }
        }
        return -1
    }
}
