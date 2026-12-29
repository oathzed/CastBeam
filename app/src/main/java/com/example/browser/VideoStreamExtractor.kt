package com.example.browser

import android.net.Uri
import com.example.vlc.VlcCastEngine
import java.net.URLDecoder
import java.util.Locale

/**
 * Classifies, filters out ads/junk/segments, parses manifest metadata, and ranks
 * video URLs discovered in the built-in browser.
 */
object VideoStreamExtractor {

    private val PLAYLIST_EXTENSIONS = setOf("m3u8", "m3u", "mpd", "ism", "isml")
    private val SEGMENT_EXTENSIONS = setOf("m4s", "cmfv", "cmfa")
    private val AUDIO_ONLY_EXTENSIONS = setOf("aac", "m4a", "mp3", "opus", "flac", "wav", "weba")
    private val STATIC_NEVER_STREAM_EXTENSIONS = setOf(
        "woff", "woff2", "ttf", "otf", "eot", "svg", "ico", "map", "wasm"
    )
    private val IGNORED_EXTENSIONS = setOf(
        "js", "mjs", "css", "png", "jpg", "jpeg", "gif", "webp", "svg", "ico",
        "woff", "woff2", "ttf", "otf", "eot", "html", "htm", "php", "xml",
        "json", "map", "txt", "vtt", "srt", "ass", "ssa", "wasm", "avif"
    )
    private val DISGUISABLE_EXTENSIONS = setOf(
        "txt", "php", "json", "xml", "png", "jpg", "jpeg", "webp", "gif", "bin", "dat", "aspx", "jsp", "cgi"
    )

    // Analytics, telemetry, captcha, fonts, and ad networks that never host the main video
    private val JUNK_HOST_SUBSTRINGS = listOf(
        "google-analytics.",
        "googletagmanager.",
        "googlesyndication.",
        "doubleclick.",
        "googleadservices.",
        "imasdk.googleapis.",
        "adservice.google.",
        "facebook.net",
        "connect.facebook.",
        "fonts.googleapis.",
        "fonts.gstatic.",
        "cloudflareinsights.",
        "histats.",
        "statcounter.",
        "hotjar.",
        "clarity.ms",
        "sentry.io",
        "datadoghq.",
        "adnxs.",
        "pubmatic.",
        "criteo.",
        "taboola.",
        "outbrain.",
        "mgid.",
        "popads.",
        "popcash.",
        "propellerads.",
        "exoclick.",
        "juicyads.",
        "trafficjunky.",
        "adsterra.",
        "hilltopads.",
        "monetag.",
        "clickadu.",
        "syndication.",
        "rubiconproject.",
        "openx.net",
        "casalemedia.",
        "smartadserver.",
        "adroll.",
        "spotxchange.",
        "springserve.",
        "innovid.",
        "moatads.",
        "scorecardresearch.",
        "quantserve.",
        "demdex.",
        "omtrdc.",
        "recaptcha.",
        "hcaptcha.",
        "challenges.cloudflare.",
        "exosrv.",
        "realsrv.",
        "magsrv.",
        "tsyndicate.",
        "pemsrv.",
        "traffichaus.",
        "freewheel.",
        "fwmrm.",
        "serving-sys.",
        "flashtalking.",
        "teads.",
        "lkqd.",
        "vidible.",
        "aniview.",
        "primis.",
        "connatix.",
        "beachfront.",
        "sizmek.",
        "celtra.",
        "spotx.",
        "adcolony.",
        "applovin.",
        "vungle.",
        "unityads."
    )

    private val JUNK_PATH_REGEX = Regex(
        """(/(ads?|adserver|advert|adunit|adbreak|ad[_-]?pod|banners?|vast|vpaid|vmap|ima3?|preroll|pre[-_]?roll|midroll|postroll|commercial|bumper|sponsor|promo|clicktag|tracking|tracker|track|analytics|telemetry|beacon|pixel|stat|stats|metrics|heartbeat|ping|collect|log|logs|cdn-cgi|favicon|captcha|recaptcha|emoji|stickers?|avatars?|icons?|logos?|loaders?|spinners?|blank|spacer|dummy|silence|silent|watermark|storyboard|sprites?|thumbnails?|thumbs?|hover[_-]?(?:preview|video)|mini[_-]?preview|preview[_-]?clip|teaser|trailer[_-]?ad|video[_-]?ad)([/?#._-]|$)|1x1\.(mp4|gif|png|webm)|no[_-]?video|placeholder\.(mp4|webm))""",
        RegexOption.IGNORE_CASE
    )

    private val AUDIO_OR_SUB_PLAYLIST_REGEX = Regex(
        """(tracks-a\d+|audio[_-]?only|[_/-]audio([._/-]|$)|subtitles?|webvtt|[_/-]vtt([._/-]|$)|captions?|iframes?\.m3u8|thumbnails?\.m3u8|trickplay)""",
        RegexOption.IGNORE_CASE
    )

    private val CHILD_VARIANT_REGEX = Regex(
        """(chunklist|tracks-v\d+a?\d*/|/(240|360|480|540|720|1080)p?[-_]|[_-](240|360|480|540|720|1080)p\.(m3u8|mpd)|/mono\.m3u8|/variant\d*|/bw\d+|/bitrate)""",
        RegexOption.IGNORE_CASE
    )

    private val SEGMENT_NAME_REGEX = Regex(
        """(^|[/_.-])(seg(ment)?|chunk|frag(ment)?|part|media|hls)[_.-]?\d+($|[/_.-])|\binit\.(mp4|m4s)\b|^\d{5,}\.(ts|m2ts|m4s)$|\d{2}-\d{4,}\.ts$|\d{9,}[_-]\d+\.ts$|\bsq=\d+\b""",
        RegexOption.IGNORE_CASE
    )

    private val EXTENSION_IN_PATH_REGEX = Regex(
        """\.(m3u8|m3u|mpd|ism|isml|mp4|m4v|mkv|avi|mov|webm|wmv|flv|f4v|ts|mts|m2ts|mpegts|vob|divx|ogv|ogg|3gp|3g2|asf|mpeg|mpg|mxf|rm|rmvb|fmp4|m4s)(?:$|[/?#&;,]|%3f|%26|%23)""",
        RegexOption.IGNORE_CASE
    )

    private val PLAYLIST_HINT_REGEX = Regex(
        """/(master|playlist|index|manifest|stream|hls|dash|live)(\.(m3u8|m3u|mpd|ism|txt))?($|[/?#&])|/ism/manifest""",
        RegexOption.IGNORE_CASE
    )

    private val PROBE_HINT_REGEX = Regex(
        """(m3u8|m3u|mpd|hls|dash|ism|manifest|playlist|chunklist|mono|master|livestream|live/|/live|/stream|stream\?|wmsauthsign|hdnts|md5=|expires=|token=|auth=|playback|get_stream|load-playlist|m2ts|mpegts|fmp4)""",
        RegexOption.IGNORE_CASE
    )

    private val EMBEDDED_URL_KEYS = listOf(
        "url", "src", "file", "stream", "source", "link", "m3u8", "hls", "mpd", "manifest", "play", "v"
    )

    private val PLACEHOLDER_CHARS = setOf('{', '}', '$', '*')

    private val CACHE_BUST_PARAMS = setOf("_", "cb", "cachebust", "t", "ts", "rand", "r", "nocache", "vts")
    private val QUALITY_DIR_REGEX = Regex(
        """/(?:240|360|480|540|720|1080|1440|2160|4k)p?|/tracks-[va]\d+(?:a\d+)?|/audio|/video|/sub(?:s|titles?)?|/chunks?|/seg(?:s|ments?)?""",
        RegexOption.IGNORE_CASE
    )

    private const val MIN_REAL_VIDEO_BYTES = 60_000L
    private const val SHORT_CLIP_MAX_SECONDS = 44

    fun inspect(
        rawUrl: String,
        mimeType: String? = null,
        pageTitle: String? = null,
        referer: String? = null,
        origin: String? = null,
        userAgent: String? = null,
        frameUrl: String? = null,
        source: String = "Network",
        forcePlaylist: Boolean = false,
        forceMasterPlaylist: Boolean = false,
        forcedExtension: String? = null,
        verified: Boolean = false,
        isLive: Boolean = false,
        isActivePlayer: Boolean = false,
        durationSeconds: Int? = null,
        segmentHits: Int = 0,
        resolution: String? = null,
        bandwidthKbps: Int? = null,
        variantCount: Int = 0,
        contentLengthBytes: Long? = null,
        posterUrl: String? = null
    ): DetectedStream? {
        val cleanUrl = sanitizeCandidateUrl(rawUrl) ?: return null
        // Skip template / placeholder URLs scraped out of JS library source code
        if (cleanUrl.any { it in PLACEHOLDER_CHARS } ||
            cleanUrl.contains("%s") ||
            cleanUrl.contains("example.com", ignoreCase = true) ||
            cleanUrl.contains("...", ignoreCase = true)
        ) {
            return null
        }

        val uri = try {
            Uri.parse(cleanUrl)
        } catch (_: Exception) {
            return null
        }
        val host = uri.host.orEmpty().lowercase(Locale.US)
        if (host.isBlank() || host == "localhost" || host == "127.0.0.1") return null

        // Hard drop known analytics/ad/captcha hosts and explicit video ad networks
        if (JUNK_HOST_SUBSTRINGS.any { host.contains(it) } ||
            AdBlockEngine.isExplicitVideoAdUrl(cleanUrl)
        ) {
            return null
        }

        val lowerMime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()
        val path = uri.encodedPath.orEmpty().lowercase(Locale.US)
        val decodedUrl = safeDecode(cleanUrl)
        val lastSeg = uri.lastPathSegment.orEmpty().lowercase(Locale.US)
        val directExt = lastSeg.substringAfterLast('.', "")
            .takeIf { it.length in 2..6 && it.all(Char::isLetterOrDigit) }
            .orEmpty()

        // Skip TypeScript / source files misread as MPEG-TS
        if (directExt == "ts" && (lowerMime.contains("javascript") || lowerMime.startsWith("text/"))) {
            return null
        }
        if (directExt in AUDIO_ONLY_EXTENSIONS && !forcePlaylist) {
            return null
        }

        val hasPlaylistMime = lowerMime == "application/vnd.apple.mpegurl" ||
            lowerMime == "application/x-mpegurl" ||
            lowerMime == "audio/mpegurl" ||
            lowerMime == "audio/x-mpegurl" ||
            lowerMime == "application/dash+xml" ||
            lowerMime == "application/vnd.ms-sstr+xml"

        val hasVideoMime = lowerMime.startsWith("video/") || hasPlaylistMime

        if (!forcePlaylist && !hasVideoMime && forcedExtension.isNullOrBlank() && directExt in IGNORED_EXTENSIONS) {
            val embeddedExt = EXTENSION_IN_PATH_REGEX.find(decodedUrl)?.groupValues?.getOrNull(1)
            if (embeddedExt.isNullOrBlank()) {
                return null
            }
        }

        val regexExt = (EXTENSION_IN_PATH_REGEX.find(cleanUrl) ?: EXTENSION_IN_PATH_REGEX.find(decodedUrl))
            ?.groupValues?.getOrNull(1)
            ?.lowercase(Locale.US).orEmpty()

        val mimeExt = when (lowerMime) {
            "application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl", "audio/x-mpegurl" -> "m3u8"
            "application/dash+xml" -> "mpd"
            "application/vnd.ms-sstr+xml" -> "ism"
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
            else -> ""
        }

        val queryFormat = listOfNotNull(
            uri.getQueryParameter("format"),
            uri.getQueryParameter("ext"),
            uri.getQueryParameter("type"),
            uri.getQueryParameter("mime"),
            uri.getQueryParameter("output")
        ).firstNotNullOfOrNull { param ->
            val p = param.lowercase(Locale.US)
            when {
                p.contains("m3u8") || p.contains("mpegurl") || p == "hls" -> "m3u8"
                p.contains("mpd") || p.contains("dash") -> "mpd"
                p.contains("m2ts") || p.contains("mpegts") -> "m2ts"
                p.contains("mp4") -> "mp4"
                p.contains("mkv") || p.contains("matroska") -> "mkv"
                p.contains("webm") -> "webm"
                p.contains("video/") -> p.substringAfter("video/").take(5)
                else -> null
            }
        }.orEmpty()

        val normalizedForcedExt = forcedExtension?.lowercase(Locale.US)?.trim().orEmpty()
        val resolvedExt = when {
            normalizedForcedExt.isNotBlank() -> normalizedForcedExt
            directExt in PLAYLIST_EXTENSIONS || directExt in VlcCastEngine.ALL_VIDEO_EXTENSIONS || directExt in SEGMENT_EXTENSIONS -> directExt
            regexExt.isNotBlank() -> if (regexExt == "mpegts") "m2ts" else regexExt
            mimeExt.isNotBlank() -> mimeExt
            queryFormat.isNotBlank() -> queryFormat
            cleanUrl.contains("/ism/manifest", ignoreCase = true) -> "ism"
            forcePlaylist -> "m3u8"
            else -> ""
        }

        val isKnownVideoExt = resolvedExt in VlcCastEngine.ALL_VIDEO_EXTENSIONS ||
            resolvedExt in PLAYLIST_EXTENSIONS ||
            resolvedExt in SEGMENT_EXTENSIONS
        val isSmoothManifest = cleanUrl.contains("/ism/manifest", ignoreCase = true)

        if (!forcePlaylist && !isKnownVideoExt && !hasVideoMime && !isSmoothManifest && normalizedForcedExt.isBlank()) {
            return null
        }

        if (!forcePlaylist && !hasPlaylistMime && (lowerMime.startsWith("image/") || lowerMime.startsWith("audio/"))) {
            return null
        }

        val isPlaylist = forcePlaylist ||
            resolvedExt in PLAYLIST_EXTENSIONS ||
            isSmoothManifest ||
            hasPlaylistMime

        val isAudioOrSubOnly = isPlaylist && AUDIO_OR_SUB_PLAYLIST_REGEX.containsMatchIn(decodedUrl)
        val isSegment = !isPlaylist && (
            resolvedExt in SEGMENT_EXTENSIONS ||
                ((resolvedExt == "ts" || resolvedExt == "m2ts" || resolvedExt == "mp4") &&
                    SEGMENT_NAME_REGEX.containsMatchIn(lastSeg)) ||
                ((resolvedExt == "ts" || resolvedExt == "m2ts") &&
                    SEGMENT_NAME_REGEX.containsMatchIn(path)) ||
                (cleanUrl.contains("sq=", ignoreCase = true) && (resolvedExt == "ts" || resolvedExt == "m4s"))
            )

        val isMasterPlaylist = forceMasterPlaylist ||
            (isPlaylist && !isAudioOrSubOnly && path.contains("master"))
        val isChildVariant = isPlaylist && !isMasterPlaylist &&
            CHILD_VARIANT_REGEX.containsMatchIn(decodedUrl)

        val isTinyDirectFile = !isPlaylist && !isSegment &&
            contentLengthBytes != null && contentLengthBytes in 1L until MIN_REAL_VIDEO_BYTES
        val matchesJunkPath = JUNK_PATH_REGEX.containsMatchIn(decodedUrl)
        val isJunk = matchesJunkPath || isTinyDirectFile ||
            (lowerMime.startsWith("text/html") && !forcePlaylist)

        val inferredRes = resolution ?: inferResolutionFromUrl(decodedUrl)
        val inferredLive = isLive || (isPlaylist && (
            path.contains("/live") || path.contains("livestream") ||
                decodedUrl.contains("live=1", ignoreCase = true)
            ))

        val cleanDuration = durationSeconds?.takeIf { it > 0 }
        val isShortClip = !inferredLive && cleanDuration != null && cleanDuration in 1..SHORT_CLIP_MAX_SECONDS

        val score = computeScore(
            isMasterPlaylist = isMasterPlaylist,
            isPlaylist = isPlaylist,
            isChildVariant = isChildVariant,
            isAudioOrSubOnly = isAudioOrSubOnly,
            isSegment = isSegment,
            isJunk = isJunk,
            verified = verified,
            isKnownVideoExt = resolvedExt in VlcCastEngine.ALL_VIDEO_EXTENSIONS,
            hasVideoMime = hasVideoMime,
            hasAuthHeaders = !referer.isNullOrBlank() || !origin.isNullOrBlank(),
            isActivePlayer = isActivePlayer,
            isShortClip = isShortClip,
            isLive = inferredLive,
            durationSeconds = cleanDuration,
            segmentHits = segmentHits,
            resolution = inferredRes,
            contentLengthBytes = contentLengthBytes,
            urlPath = path,
            source = source
        )

        val title = buildTitle(uri, pageTitle, resolvedExt)
        val needsTranscode = resolvedExt in VlcCastEngine.TRANSCODE_EXTENSIONS

        return DetectedStream(
            url = cleanUrl,
            title = title,
            extension = resolvedExt.ifBlank { if (isPlaylist) "m3u8" else "mp4" },
            mimeType = lowerMime.takeIf { it.isNotBlank() },
            source = source,
            referer = referer?.takeIf { it.isNotBlank() },
            origin = origin?.takeIf { it.isNotBlank() },
            userAgent = userAgent?.takeIf { it.isNotBlank() },
            frameUrl = frameUrl?.takeIf { it.isNotBlank() } ?: referer?.takeIf { it.isNotBlank() },
            isPlaylist = isPlaylist,
            isMasterPlaylist = isMasterPlaylist,
            isChildVariant = isChildVariant,
            isAudioOrSubOnly = isAudioOrSubOnly,
            isSegment = isSegment,
            isJunk = isJunk,
            isLive = inferredLive,
            isShortClip = isShortClip,
            isActivePlayer = isActivePlayer,
            segmentHits = segmentHits,
            durationSeconds = cleanDuration,
            verified = verified,
            resolution = inferredRes,
            bandwidthKbps = bandwidthKbps,
            variantCount = variantCount,
            contentLengthBytes = contentLengthBytes,
            posterUrl = sanitizeCandidateUrl(posterUrl.orEmpty()),
            needsTranscode = needsTranscode,
            priority = score
        )
    }

    fun computeScore(
        isMasterPlaylist: Boolean,
        isPlaylist: Boolean,
        isChildVariant: Boolean,
        isAudioOrSubOnly: Boolean,
        isSegment: Boolean,
        isJunk: Boolean,
        verified: Boolean,
        isKnownVideoExt: Boolean,
        hasVideoMime: Boolean,
        hasAuthHeaders: Boolean,
        isActivePlayer: Boolean = false,
        isShortClip: Boolean = false,
        isLive: Boolean = false,
        durationSeconds: Int? = null,
        segmentHits: Int = 0,
        resolution: String?,
        contentLengthBytes: Long?,
        urlPath: String,
        source: String
    ): Int {
        if (isJunk) return -100
        if (isSegment) return 5
        if (isAudioOrSubOnly) return 12

        var score = 40
        if (isMasterPlaylist) score += 45
        else if (isPlaylist) score += 28
        else if (isKnownVideoExt) score += 16
        else if (hasVideoMime) score += 10

        if (isActivePlayer) score += 55
        if (segmentHits > 0) score += (segmentHits * 12).coerceAtMost(48)
        if (verified) score += 22
        if (source == "Manifest") score += 10
        if (PLAYLIST_HINT_REGEX.containsMatchIn(urlPath)) score += 8
        if (hasAuthHeaders) score += 6
        if (isLive) score += 12

        if (durationSeconds != null) {
            when {
                durationSeconds >= 180 -> score += 18
                durationSeconds >= 60 -> score += 10
                durationSeconds in 1..SHORT_CLIP_MAX_SECONDS && !isLive -> score -= 55
            }
        } else if (isShortClip && !isLive) {
            score -= 55
        }

        when {
            resolution == "4K" || resolution == "2160p" -> score += 16
            resolution == "1440p" -> score += 14
            resolution == "1080p" -> score += 12
            resolution == "720p" -> score += 9
            resolution == "540p" || resolution == "480p" -> score += 4
        }

        if (contentLengthBytes != null) {
            when {
                contentLengthBytes >= 20_000_000L -> score += 14
                contentLengthBytes >= 2_000_000L -> score += 9
                contentLengthBytes >= 500_000L -> score += 4
            }
        }

        if (isChildVariant) score -= 28
        if (source == "Resource" && !verified) score -= 8
        if (source == "Script" && !verified && !isActivePlayer && segmentHits == 0) score -= 18

        return score.coerceIn(1, 260)
    }

    /**
     * Normalizes a stream URL for deduplication by removing fragment identifiers
     * and common cache-busting query parameters while keeping auth/signature params intact.
     */
    fun canonicalStreamKey(rawUrl: String): String {
        val clean = rawUrl.trim().substringBefore('#')
        return try {
            val uri = Uri.parse(clean)
            val scheme = uri.scheme?.lowercase(Locale.US) ?: return clean
            val host = uri.host?.lowercase(Locale.US) ?: return clean
            val path = uri.encodedPath.orEmpty().trimEnd('/')
            val params = uri.queryParameterNames
                .filter { it.lowercase(Locale.US) !in CACHE_BUST_PARAMS }
                .sorted()
                .mapNotNull { key ->
                    val v = uri.getQueryParameter(key) ?: return@mapNotNull null
                    "$key=$v"
                }
            if (params.isEmpty()) "$scheme://$host$path" else "$scheme://$host$path?${params.joinToString("&")}"
        } catch (_: Exception) {
            clean
        }
    }

    /**
     * Computes a "stream family" key (host + normalized base directory) so master playlists,
     * child quality variants (720p/1080p), and live `.ts`/`.m4s` segments from the same video
     * correlate cleanly into a single video entry.
     */
    fun streamFamilyKey(rawUrl: String): String {
        return try {
            val uri = Uri.parse(rawUrl.trim().substringBefore('#'))
            val host = uri.host?.lowercase(Locale.US).orEmpty()
            if (host.isBlank()) return ""
            var dir = uri.encodedPath.orEmpty()
            val lastSlash = dir.lastIndexOf('/')
            if (lastSlash >= 0) {
                dir = dir.substring(0, lastSlash)
            }
            dir = QUALITY_DIR_REGEX.replace(dir, "").trimEnd('/')
            "$host$dir"
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * Returns true when [segmentFamily] matches [playlistFamily] (either exact or child directory).
     */
    fun isSegmentInFamily(segmentFamily: String, playlistFamily: String): Boolean {
        if (segmentFamily.isBlank() || playlistFamily.isBlank()) return false
        return segmentFamily == playlistFamily || segmentFamily.startsWith("$playlistFamily/")
    }

    /**
     * Collapses duplicate quality variants / child playlists belonging to the same stream family
     * so each distinct video on a page appears only once (represented by its best URL).
     */
    fun collapseStreamFamilies(streams: List<DetectedStream>): List<DetectedStream> {
        val watchable = streams.filter { it.isWatchableCandidate && !it.isJunk }
        val nonWatchable = streams.filter { !it.isWatchableCandidate && !it.isJunk }
        if (watchable.size <= 1) return watchable + nonWatchable

        val byBest = watchable.sortedWith(
            compareByDescending<DetectedStream> { !it.isShortClip }
                .thenByDescending { it.priority }
                .thenByDescending { it.segmentHits }
                .thenByDescending { it.isActivePlayer }
                .thenByDescending { it.isMasterPlaylist }
                .thenByDescending { it.verified }
                .thenByDescending { it.detectedAtMs }
        )

        val kept = mutableListOf<DetectedStream>()
        val keptFamilies = mutableMapOf<String, Int>()
        for (stream in byBest) {
            val family = streamFamilyKey(stream.url)
            if (family.isBlank() || !stream.isPlaylist) {
                kept.add(stream)
                continue
            }
            val existingIdx = keptFamilies[family]
            if (existingIdx == null) {
                keptFamilies[family] = kept.size
                kept.add(stream)
            } else {
                // Keep the higher-ranked stream for this playlist family, merging useful metadata
                val existing = kept[existingIdx]
                val merged = existing.copy(
                    segmentHits = maxOf(existing.segmentHits, stream.segmentHits),
                    isActivePlayer = existing.isActivePlayer || stream.isActivePlayer,
                    durationSeconds = existing.durationSeconds ?: stream.durationSeconds,
                    resolution = existing.resolution ?: stream.resolution,
                    posterUrl = existing.posterUrl ?: stream.posterUrl,
                    referer = existing.referer ?: stream.referer,
                    origin = existing.origin ?: stream.origin,
                    userAgent = existing.userAgent ?: stream.userAgent,
                    frameUrl = existing.frameUrl ?: stream.frameUrl
                )
                kept[existingIdx] = merged
            }
        }
        return kept + nonWatchable
    }

    /**
     * Picks the single best watchable stream representing the main video on the page.
     */
    fun selectBestStream(streams: List<DetectedStream>): DetectedStream? {
        return collapseStreamFamilies(streams)
            .firstOrNull { it.isWatchableCandidate && !it.isJunk }
    }

    private fun inferResolutionFromUrl(url: String): String? {
        val match = Regex("""\b(2160|1440|1080|720|540|480|360)p\b""", RegexOption.IGNORE_CASE)
            .find(url)
            ?.groupValues?.getOrNull(1)
        return when (match) {
            "2160" -> "4K"
            null -> if (url.contains("4k", ignoreCase = true) && url.contains("stream", ignoreCase = true)) "4K" else null
            else -> "${match}p"
        }
    }

    fun extractEmbeddedStreamUrls(rawUrl: String): List<String> {
        val uri = try {
            Uri.parse(rawUrl)
        } catch (_: Exception) {
            return emptyList()
        }
        val queryNames = try {
            uri.queryParameterNames
        } catch (_: Exception) {
            return emptyList()
        }
        if (queryNames.isEmpty()) return emptyList()

        val found = mutableListOf<String>()
        for (name in queryNames) {
            if (name.lowercase(Locale.US) !in EMBEDDED_URL_KEYS) continue
            val value = uri.getQueryParameter(name) ?: continue
            val decoded = safeDecode(value)
            if (decoded.startsWith("http://", ignoreCase = true) ||
                decoded.startsWith("https://", ignoreCase = true)
            ) {
                found.add(decoded)
            }
        }
        return found
    }

    fun shouldProbeInBackground(
        rawUrl: String,
        headers: Map<String, String>?,
        pageUrl: String?
    ): Boolean {
        val cleanUrl = sanitizeCandidateUrl(rawUrl) ?: return false
        val uri = try {
            Uri.parse(cleanUrl)
        } catch (_: Exception) {
            return false
        }
        val host = uri.host?.lowercase(Locale.US) ?: return false
        if (JUNK_HOST_SUBSTRINGS.any { host.contains(it) }) return false
        if (JUNK_PATH_REGEX.containsMatchIn(cleanUrl)) return false

        val lastSeg = uri.lastPathSegment.orEmpty().lowercase(Locale.US)
        val ext = lastSeg.substringAfterLast('.', "")
            .takeIf { it.length in 2..6 && it.all(Char::isLetterOrDigit) }
            .orEmpty()

        if (ext in STATIC_NEVER_STREAM_EXTENSIONS || ext == "css" || ext == "js" || ext == "mjs") {
            return false
        }
        if (ext in SEGMENT_EXTENSIONS) {
            return false
        }
        // Probe .m3u8/.mpd too only if we haven't parsed their manifest metadata yet? Handled in prober.
        if (ext in PLAYLIST_EXTENSIONS) {
            return true
        }

        val lowerUrl = cleanUrl.lowercase(Locale.US)
        if (PROBE_HINT_REGEX.containsMatchIn(lowerUrl)) {
            return true
        }

        val accept = headers?.entries
            ?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }
            ?.value.orEmpty()
        val isGenericFetch = accept.isBlank() || accept.contains("*/*") || accept.contains("video/") ||
            accept.contains("mpegurl", ignoreCase = true) || accept.contains("dash", ignoreCase = true)
        val pageHost = pageUrl?.let { runCatching { Uri.parse(it).host?.lowercase(Locale.US) }.getOrNull() }
        val isCrossOrigin = !pageHost.isNullOrBlank() && host != pageHost
        val isExtensionless = ext.isBlank()
        val isDisguisable = ext in DISGUISABLE_EXTENSIONS

        if (accept.contains("text/html", ignoreCase = true) && !PROBE_HINT_REGEX.containsMatchIn(lowerUrl)) {
            return false
        }

        return isGenericFetch && (isExtensionless || (isCrossOrigin && isDisguisable))
    }

    /**
     * Inspects the start of an HTTP response body to detect HLS (`#EXTM3U`),
     * DASH (`<MPD`), Smooth Streaming (`<SmoothStreamingMedia`), or binary video headers,
     * and parses quality/live/variant metadata from manifests.
     */
    fun detectManifestOrMediaFormat(bytes: ByteArray, length: Int): MediaSignature? {
        if (length <= 0) return null
        val start = if (length >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            3
        } else {
            0
        }
        val snippet = try {
            String(bytes, start, (length - start).coerceAtMost(32_768), Charsets.UTF_8).trimStart()
        } catch (_: Exception) {
            ""
        }

        if (snippet.startsWith("#EXTM3U")) {
            val streamInfRegex = Regex("""#EXT-X-STREAM-INF:([^\r\n]+)""", RegexOption.IGNORE_CASE)
            val matches = streamInfRegex.findAll(snippet).toList()
            val isMaster = matches.isNotEmpty()
            var maxHeight = 0
            var maxBw = 0
            for (m in matches) {
                val attrs = m.groupValues[1]
                val resMatch = Regex("""RESOLUTION=(\d+)x(\d+)""", RegexOption.IGNORE_CASE).find(attrs)
                val height = resMatch?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
                if (height > maxHeight) maxHeight = height
                val bwMatch = Regex("""(?:AVERAGE-)?BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE).find(attrs)
                val bw = bwMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                if (bw > maxBw) maxBw = bw
            }
            val resolutionLabel = heightToLabel(maxHeight)
            val hasEndList = snippet.contains("#EXT-X-ENDLIST", ignoreCase = true)
            val isLive = isMaster || !hasEndList
            val vodDurationSec = if (!isMaster && hasEndList) {
                parseHlsTotalDurationSeconds(snippet)
            } else {
                null
            }
            return MediaSignature(
                extension = "m3u8",
                mimeType = "application/vnd.apple.mpegurl",
                isPlaylist = true,
                isMasterPlaylist = isMaster,
                isLive = isLive,
                durationSeconds = vodDurationSec,
                resolution = resolutionLabel,
                bandwidthKbps = (maxBw / 1000).takeIf { it > 0 },
                variantCount = matches.size
            )
        }
        if (snippet.contains("<MPD", ignoreCase = true) &&
            (snippet.contains("urn:mpeg:dash:schema:mpd", ignoreCase = true) ||
                snippet.startsWith("<?xml", ignoreCase = true) ||
                snippet.startsWith("<MPD", ignoreCase = true))
        ) {
            val isLive = snippet.contains("""type="dynamic"""", ignoreCase = true) ||
                snippet.contains("""type='dynamic'""", ignoreCase = true)
            val heights = Regex("""height="(\d+)"""", RegexOption.IGNORE_CASE)
                .findAll(snippet)
                .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
                .maxOrNull() ?: 0
            val dashDurationSec = if (!isLive) {
                Regex("""mediaPresentationDuration="([^"]+)"""", RegexOption.IGNORE_CASE)
                    .find(snippet)?.groupValues?.getOrNull(1)
                    ?.let(::parseIso8601DurationSeconds)
            } else {
                null
            }
            return MediaSignature(
                extension = "mpd",
                mimeType = "application/dash+xml",
                isPlaylist = true,
                isMasterPlaylist = true,
                isLive = isLive,
                durationSeconds = dashDurationSec,
                resolution = heightToLabel(heights)
            )
        }
        if (snippet.contains("<SmoothStreamingMedia", ignoreCase = true)) {
            return MediaSignature(
                extension = "ism",
                mimeType = "application/vnd.ms-sstr+xml",
                isPlaylist = true,
                isMasterPlaylist = true,
                isLive = snippet.contains("""IsLive="TRUE"""", ignoreCase = true)
            )
        }

        // MPEG-TS sync byte 0x47 every 188 bytes
        if (length >= 377 &&
            bytes[0] == 0x47.toByte() &&
            bytes[188] == 0x47.toByte() &&
            bytes[376] == 0x47.toByte()
        ) {
            return MediaSignature(
                extension = "ts",
                mimeType = "video/mp2t",
                isPlaylist = false,
                isMasterPlaylist = false
            )
        }

        // MP4 / ISO BMFF `ftyp`
        if (length >= 8 &&
            bytes[4] == 'f'.code.toByte() &&
            bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() &&
            bytes[7] == 'p'.code.toByte()
        ) {
            return MediaSignature(
                extension = "mp4",
                mimeType = "video/mp4",
                isPlaylist = false,
                isMasterPlaylist = false
            )
        }

        // Matroska / WebM EBML header
        if (length >= 4 &&
            bytes[0] == 0x1A.toByte() &&
            bytes[1] == 0x45.toByte() &&
            bytes[2] == 0xDF.toByte() &&
            bytes[3] == 0xA3.toByte()
        ) {
            val isWebm = snippet.contains("webm", ignoreCase = true)
            return MediaSignature(
                extension = if (isWebm) "webm" else "mkv",
                mimeType = if (isWebm) "video/webm" else "video/x-matroska",
                isPlaylist = false,
                isMasterPlaylist = false
            )
        }

        // FLV header
        if (length >= 4 &&
            bytes[0] == 'F'.code.toByte() &&
            bytes[1] == 'L'.code.toByte() &&
            bytes[2] == 'V'.code.toByte()
        ) {
            return MediaSignature(
                extension = "flv",
                mimeType = "video/x-flv",
                isPlaylist = false,
                isMasterPlaylist = false
            )
        }

        return null
    }

    private fun parseHlsTotalDurationSeconds(playlist: String): Int? {
        var total = 0.0
        var count = 0
        Regex("""#EXTINF:(\d+(?:\.\d+)?)""").findAll(playlist).forEach { match ->
            val v = match.groupValues.getOrNull(1)?.toDoubleOrNull() ?: return@forEach
            if (v > 0.0 && v < 3600.0) {
                total += v
                count++
            }
        }
        return if (count > 0) total.toInt().takeIf { it > 0 } else null
    }

    private fun parseIso8601DurationSeconds(raw: String): Int? {
        val m = Regex("""PT(?:(\d+(?:\.\d+)?)H)?(?:(\d+(?:\.\d+)?)M)?(?:(\d+(?:\.\d+)?)S)?""", RegexOption.IGNORE_CASE)
            .find(raw.trim()) ?: return null
        val h = m.groupValues.getOrNull(1)?.toDoubleOrNull() ?: 0.0
        val min = m.groupValues.getOrNull(2)?.toDoubleOrNull() ?: 0.0
        val s = m.groupValues.getOrNull(3)?.toDoubleOrNull() ?: 0.0
        val total = (h * 3600.0 + min * 60.0 + s).toInt()
        return total.takeIf { it > 0 }
    }

    private fun heightToLabel(height: Int): String? = when {
        height >= 2000 -> "4K"
        height >= 1400 -> "1440p"
        height >= 1000 -> "1080p"
        height >= 700 -> "720p"
        height >= 500 -> "540p"
        height >= 400 -> "480p"
        height >= 300 -> "360p"
        else -> null
    }

    data class MediaSignature(
        val extension: String,
        val mimeType: String,
        val isPlaylist: Boolean,
        val isMasterPlaylist: Boolean,
        val isLive: Boolean = false,
        val durationSeconds: Int? = null,
        val resolution: String? = null,
        val bandwidthKbps: Int? = null,
        val variantCount: Int = 0
    )

    private fun sanitizeCandidateUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .substringBefore('#')
            .trimEnd('"', '\'', ',', ';', ')')
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        return trimmed
    }

    private fun safeDecode(value: String): String {
        return try {
            URLDecoder.decode(value, "UTF-8")
        } catch (_: Exception) {
            value
        }
    }

    private fun buildTitle(uri: Uri, pageTitle: String?, ext: String): String {
        val rawSeg = safeDecode(uri.lastPathSegment.orEmpty())
        val cleanedSeg = rawSeg.substringBeforeLast('.', rawSeg)
            .replace(Regex("""[._-]+"""), " ")
            .trim()
        val isGeneric = cleanedSeg.isBlank() ||
            cleanedSeg.lowercase(Locale.US) in setOf(
                "index", "master", "playlist", "manifest", "video", "stream", "play",
                "chunklist", "media", "mono", "live", "hls", "dash", "playlist txt"
            )
        val cleanPage = pageTitle?.trim()?.take(60).orEmpty()
        return when {
            !isGeneric && cleanedSeg.length <= 42 -> cleanedSeg
            cleanPage.isNotBlank() -> cleanPage
            !isGeneric -> cleanedSeg.take(64)
            else -> "${uri.host.orEmpty().ifBlank { "Stream" }} ${ext.uppercase(Locale.US)}".trim()
        }
    }

    /**
     * Injected into the WebView (and same-origin iframes) to observe `<video>`/`<source>`
     * elements, posters, inline `<script>` stream configs, `performance` resource timings,
     * and live `fetch` / `XMLHttpRequest` **responses** without blocking playback.
     */
    const val SNIFFER_JAVASCRIPT: String = """
        (function() {
          function installInWindow(win) {
            try {
              if (!win || !win.document) return;
              if (win.__castbeamSnifferInstalled) {
                if (win.__castbeamScanAll) win.__castbeamScanAll();
                return;
              }
              win.__castbeamSnifferInstalled = true;
              var doc = win.document;

              function getPoster() {
                try {
                  var vids = queryAllDeep(doc, 'video[poster]');
                  if (vids.length > 0 && vids[0].poster) return vids[0].poster;
                  var og = doc.querySelector('meta[property="og:image"]');
                  if (og && og.content) return og.content;
                } catch (e) {}
                return '';
              }

              function queryAllDeep(root, selector) {
                var results = [];
                try {
                  var list = root.querySelectorAll(selector);
                  for (var i = 0; i < list.length; i++) results.push(list[i]);
                  var all = root.querySelectorAll('*');
                  for (var j = 0; j < all.length; j++) {
                    var sr = all[j].shadowRoot;
                    if (sr) {
                      var sub = queryAllDeep(sr, selector);
                      for (var k = 0; k < sub.length; k++) results.push(sub[k]);
                    }
                  }
                } catch (e) {}
                return results;
              }

              function normalizeCandidate(rawUrl) {
                if (!rawUrl || typeof rawUrl !== 'string') return '';
                var c = rawUrl.trim()
                  .replace(/\\\//g, '/')
                  .replace(/\\u0026/gi, '&')
                  .replace(/\\u003d/gi, '=')
                  .replace(/\\u003f/gi, '?')
                  .replace(/&amp;/g, '&');
                if (c.indexOf('//') === 0) {
                  c = (win.location && win.location.protocol ? win.location.protocol : 'https:') + c;
                }
                return c;
              }

              function report(rawUrl, mime, hint, posterOverride) {
                try {
                  var cleaned = normalizeCandidate(rawUrl);
                  if (!cleaned || cleaned.indexOf('blob:') === 0 || cleaned.indexOf('data:') === 0) return;
                  var abs = new win.URL(cleaned, win.location.href).href;
                  if (abs.indexOf('http://') === 0 || abs.indexOf('https://') === 0) {
                    if (window.CastBeamSniffer && window.CastBeamSniffer.onMediaUrl) {
                      window.CastBeamSniffer.onMediaUrl(
                        abs,
                        mime || '',
                        doc.title || '',
                        win.location.href || '',
                        hint || '',
                        posterOverride || getPoster()
                      );
                    }
                  }
                } catch (e) {}
              }

              function checkManifestText(url, mime, text) {
                try {
                  if (!text || typeof text !== 'string') return;
                  var trimmed = text.replace(/^\uFEFF/, '').trimLeft();
                  if (trimmed.indexOf('#EXTM3U') === 0) {
                    var isMaster = trimmed.indexOf('#EXT-X-STREAM-INF') >= 0;
                    report(url, 'application/vnd.apple.mpegurl', isMaster ? 'MASTER' : 'PLAYLIST', '');
                    return;
                  }
                  if (trimmed.indexOf('<MPD') >= 0 && trimmed.length < 250000) {
                    report(url, 'application/dash+xml', 'MASTER', '');
                    return;
                  }
                  if (trimmed.indexOf('<SmoothStreamingMedia') >= 0) {
                    report(url, 'application/vnd.ms-sstr+xml', 'MASTER', '');
                    return;
                  }
                  if (trimmed.length < 300000) {
                    var rx = /(?:https?:\\?\/\\?\/|\\?\/\\?\/[a-z0-9.-]+\.[a-z]{2,}\/?)[^"'\s<>\\)\]]+?\.(m3u8|mpd|m3u|ism|m2ts|mp4|mkv|flv|webm)(?:\?[^"'\s<>\\)\]]*)?/gi;
                    var match;
                    var count = 0;
                    while ((match = rx.exec(trimmed)) !== null && count < 12) {
                      count++;
                      report(match[0], '', '', '');
                    }
                  }
                } catch (e) {}
              }

              function decodeArrayBufferSnippet(buf) {
                try {
                  if (!buf || !buf.byteLength) return '';
                  var len = Math.min(buf.byteLength, 4096);
                  var bytes = new win.Uint8Array(buf, 0, len);
                  if (win.TextDecoder) {
                    return new win.TextDecoder('utf-8').decode(bytes);
                  }
                  var s = '';
                  for (var i = 0; i < len; i++) s += String.fromCharCode(bytes[i]);
                  return s;
                } catch (e) {
                  return '';
                }
              }

              function shouldInspectText(ct, url) {
                var c = (ct || '').toLowerCase();
                if (c.indexOf('mpegurl') >= 0 || c.indexOf('dash+xml') >= 0 || c.indexOf('ms-sstr') >= 0) return true;
                if (c.indexOf('text/plain') >= 0 || c.indexOf('application/octet-stream') >= 0 || c.indexOf('binary/') >= 0) return true;
                if (c.indexOf('json') >= 0 && /(playlist|stream|load|source|manifest|api|embed|channel|live|video|media|play|watch)/i.test(url || '')) return true;
                if (c === '' && /(m3u8|m3u|mpd|hls|manifest|playlist|chunklist|mono|live|stream)/i.test(url || '')) return true;
                return false;
              }

              function reportActiveFrame(durationSec, width, height) {
                try {
                  if (window.CastBeamSniffer && window.CastBeamSniffer.onActiveVideoFrame) {
                    window.CastBeamSniffer.onActiveVideoFrame(
                      win.location.href || '',
                      durationSec || 0,
                      width || 0,
                      height || 0
                    );
                  }
                } catch (e) {}
              }

              function isVisibleLargeVideo(el) {
                try {
                  if (!el || el.tagName !== 'VIDEO') return false;
                  var rect = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
                  if (rect && (rect.width >= 160 && rect.height >= 90)) return true;
                  if (el.videoWidth >= 240 && el.videoHeight >= 135) return true;
                  return false;
                } catch (e) {
                  return false;
                }
              }

              function readDurationSec(el) {
                try {
                  var d = el && el.duration;
                  if (typeof d === 'number' && isFinite(d) && d > 0) return Math.round(d);
                } catch (e) {}
                return 0;
              }

              function makeActiveHint(baseHint, durSec, isActive) {
                var parts = [];
                if (baseHint) parts.push(baseHint);
                if (isActive) parts.push('ACTIVE');
                if (durSec > 0) parts.push('DUR=' + durSec);
                return parts.join('|');
              }

              function scanPlayerApis() {
                try {
                  if (typeof win.jwplayer === 'function') {
                    var jw = win.jwplayer();
                    if (jw && typeof jw.getPlaylist === 'function') {
                      var jwState = (typeof jw.getState === 'function') ? String(jw.getState() || '').toLowerCase() : '';
                      var jwActive = jwState === 'playing' || jwState === 'buffering';
                      var jwDur = (typeof jw.getDuration === 'function' && isFinite(jw.getDuration()) && jw.getDuration() > 0) ? Math.round(jw.getDuration()) : 0;
                      var pl = jw.getPlaylist() || [];
                      for (var i = 0; i < pl.length; i++) {
                        var item = pl[i];
                        if (!item) continue;
                        var hint = makeActiveHint('MASTER', jwDur, jwActive);
                        if (item.file) report(item.file, item.type || '', hint, item.image || '');
                        if (Array.isArray(item.sources)) {
                          for (var s = 0; s < item.sources.length; s++) {
                            if (item.sources[s] && item.sources[s].file) {
                              report(item.sources[s].file, item.sources[s].type || '', makeActiveHint('', jwDur, jwActive), item.image || '');
                            }
                          }
                        }
                      }
                    }
                  }
                } catch (e) {}
                try {
                  if (win.videojs && typeof win.videojs.getAllPlayers === 'function') {
                    var players = win.videojs.getAllPlayers() || [];
                    for (var p = 0; p < players.length; p++) {
                      var vp = players[p];
                      if (!vp) continue;
                      var vpActive = (typeof vp.paused === 'function' && !vp.paused()) || false;
                      var vpDur = (typeof vp.duration === 'function' && isFinite(vp.duration()) && vp.duration() > 0) ? Math.round(vp.duration()) : 0;
                      var vpHint = makeActiveHint('', vpDur, vpActive);
                      if (typeof vp.currentSrc === 'function') report(vp.currentSrc(), '', vpHint, '');
                      if (typeof vp.currentSources === 'function') {
                        var srcs = vp.currentSources() || [];
                        for (var si = 0; si < srcs.length; si++) {
                          if (srcs[si] && srcs[si].src) report(srcs[si].src, srcs[si].type || '', vpHint, '');
                        }
                      }
                    }
                  }
                } catch (e) {}
                try {
                  var vids = queryAllDeep(doc, 'video');
                  for (var vi = 0; vi < vids.length; vi++) {
                    var v = vids[vi];
                    var vDur = readDurationSec(v);
                    var vActive = isVisibleLargeVideo(v) && (!v.paused || v.currentTime > 0 || v.readyState >= 2) && !v.ended;
                    if (vActive) {
                      reportActiveFrame(vDur, v.videoWidth || 0, v.videoHeight || 0);
                    }
                    var vHint = makeActiveHint('', vDur, vActive);
                    if (v && v.player) {
                      if (typeof v.player.currentSrc === 'function') report(v.player.currentSrc(), '', vHint, '');
                      if (v.player.source) report(typeof v.player.source === 'string' ? v.player.source : '', '', vHint, '');
                    }
                    if (v && v.hls && v.hls.url) {
                      report(v.hls.url, 'application/vnd.apple.mpegurl', makeActiveHint('MASTER', vDur, vActive), '');
                    }
                  }
                } catch (e) {}
              }

              function scanDom() {
                try {
                  var nodes = queryAllDeep(doc, 'video, source, [data-hls], [data-stream], [data-file], [data-m3u8], [data-mpd]');
                  for (var i = 0; i < nodes.length; i++) {
                    var el = nodes[i];
                    var mime = el.getAttribute('type') || '';
                    var poster = el.getAttribute('poster') || (el.parentElement && el.parentElement.getAttribute && el.parentElement.getAttribute('poster')) || '';
                    var isVid = el.tagName === 'VIDEO';
                    var durSec = isVid ? readDurationSec(el) : 0;
                    var isActive = isVid && isVisibleLargeVideo(el) && (!el.paused || el.currentTime > 0 || el.readyState >= 2) && !el.ended;
                    var hint = makeActiveHint('', durSec, isActive);
                    if (isActive) {
                      reportActiveFrame(durSec, el.videoWidth || 0, el.videoHeight || 0);
                    }
                    if (el.currentSrc) report(el.currentSrc, mime, hint, poster);
                    if (el.src) report(el.src, mime, hint, poster);
                    var attrs = ['data-src', 'data-hls', 'data-stream', 'data-file', 'data-url', 'data-source', 'data-m3u8', 'data-mpd', 'data-video-src'];
                    for (var a = 0; a < attrs.length; a++) {
                      var v = el.getAttribute(attrs[a]);
                      if (v) report(v, mime, hint, poster);
                    }
                  }
                } catch (e) {}
              }

              function scanScripts() {
                try {
                  var scripts = doc.querySelectorAll('script:not([src])');
                  var rx = /https?:\\?\/\\?\/[^"'\s<>\\)\]]+?\.(m3u8|mpd|m3u|ism|m2ts|mp4|mkv|flv|webm)(?:\?[^"'\s<>\\)\]]*)?/gi;
                  for (var i = 0; i < scripts.length; i++) {
                    var txt = scripts[i].textContent || '';
                    if (txt.length > 300000) continue;
                    var match;
                    rx.lastIndex = 0;
                    while ((match = rx.exec(txt)) !== null) {
                      report(match[0], '', 'SCRIPT', '');
                    }
                  }
                } catch (e) {}
              }

              function scanPerformance() {
                try {
                  if (!win.performance || !win.performance.getEntriesByType) return;
                  var entries = win.performance.getEntriesByType('resource');
                  for (var i = 0; i < entries.length; i++) {
                    var name = entries[i].name;
                    if (!name) continue;
                    if (/\.(m3u8|m3u|mpd|ism|isml|m2ts|mts|mp4|mkv|webm|flv)(\?|&|$)/i.test(name) ||
                        /(playlist|manifest|master|chunklist|get_stream|load-playlist|hls\/|dash\/)/i.test(name)) {
                      report(name, '', '', '');
                    }
                  }
                } catch (e) {}
              }

              var AD_IFRAME_RX = /(doubleclick|googlesyndication|exoclick|juicyads|trafficjunky|adserver|popads|popcash|adsterra|monetag|hilltopads|clickadu|highperformanceformat|effectivegatecpm|profitableratecpm|recaptcha|hcaptcha|turnstile|challenges\.cloudflare|googletagmanager|google-analytics|facebook\.com\/plugins|platform\.twitter)/i;

              function isAdIframeSrc(src) {
                return !!(src && AD_IFRAME_RX.test(String(src)));
              }

              function isLikelyVideoIframe(frame, rawSrc, sandboxVal) {
                try {
                  if (!frame || isAdIframeSrc(rawSrc)) return false;
                  var meta = ((frame.id || '') + ' ' + (typeof frame.className === 'string' ? frame.className : '') + ' ' + (frame.getAttribute && frame.getAttribute('name') || '')).toLowerCase();
                  if (/(recaptcha|hcaptcha|captcha|analytics|tracking|pixel|ad[-_]?frame|adsbox)/i.test(meta)) return false;
                  if (frame.getBoundingClientRect) {
                    var rect = frame.getBoundingClientRect();
                    if (rect.width > 0 && rect.height > 0 && rect.width <= 16 && rect.height <= 16) return false;
                  }
                  if (rawSrc && /^javascript:/i.test(rawSrc)) return false;
                  return true;
                } catch (e) {}
                return false;
              }

              function replaceWithUnsandboxedClone(frame) {
                try {
                  var parent = frame.parentNode;
                  if (!parent || !doc.createElement) return false;
                  var fresh = doc.createElement('iframe');
                  if (frame.attributes) {
                    for (var a = 0; a < frame.attributes.length; a++) {
                      var attr = frame.attributes[a];
                      if (!attr || !attr.name) continue;
                      if (attr.name.toLowerCase() === 'sandbox') continue;
                      try { fresh.setAttribute(attr.name, attr.value); } catch (e) {}
                    }
                  }
                  try { fresh.setAttribute('data-cb-unsandboxed', '1'); } catch (e) {}
                  parent.replaceChild(fresh, frame);
                  return true;
                } catch (e) {}
                return false;
              }

              function unsandboxVideoIframes() {
                try {
                  var sandboxed = queryAllDeep(doc, 'iframe[sandbox]');
                  for (var i = 0; i < sandboxed.length; i++) {
                    var frame = sandboxed[i];
                    try {
                      var rawSrc = (frame.getAttribute && frame.getAttribute('src') || '').trim();
                      var hasSrcDoc = !!(frame.hasAttribute && frame.hasAttribute('srcdoc') && (frame.getAttribute('srcdoc') || '').length > 0);
                      var sb = (frame.getAttribute && frame.getAttribute('sandbox') || '').toLowerCase();
                      if (!isLikelyVideoIframe(frame, rawSrc, sb)) continue;
                      frame.removeAttribute('sandbox');
                      if (frame.getAttribute && frame.getAttribute('data-cb-unsandboxed') === '1') continue;
                      if (rawSrc || hasSrcDoc) {
                        if (!replaceWithUnsandboxedClone(frame)) {
                          if (frame.setAttribute) frame.setAttribute('data-cb-unsandboxed', '1');
                          if (rawSrc) {
                            frame.removeAttribute('src');
                            frame.setAttribute('src', rawSrc);
                          } else if (hasSrcDoc) {
                            var sd = frame.getAttribute('srcdoc');
                            if (sd) frame.setAttribute('srcdoc', sd);
                          }
                        }
                      }
                    } catch (err) {}
                  }
                } catch (e) {}
              }

              function scanIframes() {
                try {
                  unsandboxVideoIframes();
                  var frames = queryAllDeep(doc, 'iframe');
                  for (var i = 0; i < frames.length; i++) {
                    var frame = frames[i];
                    try {
                      if (frame.contentWindow) {
                        installInWindow(frame.contentWindow);
                      }
                    } catch (err) {}
                  }
                } catch (e) {}
              }

              function scanAll() {
                scanDom();
                scanPlayerApis();
                scanScripts();
                scanPerformance();
                scanIframes();
              }
              win.__castbeamScanAll = scanAll;

              // Hook HTMLMediaElement.prototype.src setter & Element.setAttribute so programmatic assignments are caught
              try {
                if (win.HTMLMediaElement && win.Object && win.Object.getOwnPropertyDescriptor) {
                  var srcDesc = win.Object.getOwnPropertyDescriptor(win.HTMLMediaElement.prototype, 'src');
                  if (srcDesc && srcDesc.set) {
                    win.Object.defineProperty(win.HTMLMediaElement.prototype, 'src', {
                      configurable: true,
                      enumerable: srcDesc.enumerable,
                      get: function() { return srcDesc.get.call(this); },
                      set: function(val) {
                        try { if (val) report(String(val), '', '', this.getAttribute && this.getAttribute('poster') || ''); } catch (e) {}
                        return srcDesc.set.call(this, val);
                      }
                    });
                  }
                }
              } catch (e) {}
              try {
                if (!win.__cbSandboxHooksInstalled) {
                  win.__cbSandboxHooksInstalled = true;
                  var origSetAttr = win.Element && win.Element.prototype && win.Element.prototype.setAttribute;
                  if (origSetAttr) {
                    win.Element.prototype.setAttribute = function(name, value) {
                      try {
                        if (this && this.tagName === 'IFRAME' && name && String(name).toLowerCase() === 'sandbox') {
                          var curSrc = (this.getAttribute && this.getAttribute('src') || '').trim();
                          if (isLikelyVideoIframe(this, curSrc, String(value || '').toLowerCase())) {
                            return;
                          }
                        }
                        if (this && (this.tagName === 'VIDEO' || this.tagName === 'SOURCE') &&
                            name && /^(src|data-src|data-hls|data-stream|data-file|data-m3u8|data-mpd)$/i.test(name) && value) {
                          report(String(value), '', '', '');
                        }
                      } catch (e) {}
                      return origSetAttr.apply(this, arguments);
                    };
                  }
                  var origSetAttrNS = win.Element && win.Element.prototype && win.Element.prototype.setAttributeNS;
                  if (origSetAttrNS) {
                    win.Element.prototype.setAttributeNS = function(ns, name, value) {
                      try {
                        if (this && this.tagName === 'IFRAME' && name && String(name).toLowerCase() === 'sandbox') {
                          var curSrcNs = (this.getAttribute && this.getAttribute('src') || '').trim();
                          if (isLikelyVideoIframe(this, curSrcNs, String(value || '').toLowerCase())) {
                            return;
                          }
                        }
                      } catch (e) {}
                      return origSetAttrNS.apply(this, arguments);
                    };
                  }
                  if (win.HTMLIFrameElement && win.Object && win.Object.defineProperty) {
                    var noopSandboxList = {
                      length: 0,
                      value: '',
                      add: function() {},
                      remove: function() {},
                      toggle: function() { return false; },
                      replace: function() { return false; },
                      contains: function() { return false; },
                      supports: function() { return true; },
                      item: function() { return null; },
                      toString: function() { return ''; },
                      forEach: function() {}
                    };
                    win.Object.defineProperty(win.HTMLIFrameElement.prototype, 'sandbox', {
                      configurable: true,
                      get: function() { return noopSandboxList; },
                      set: function() {}
                    });
                  }
                } else {
                  var origSetAttrMedia = win.Element && win.Element.prototype && win.Element.prototype.setAttribute;
                  if (origSetAttrMedia && !win.__cbMediaSetAttrInstalled) {
                    win.__cbMediaSetAttrInstalled = true;
                    win.Element.prototype.setAttribute = function(name, value) {
                      try {
                        if (this && (this.tagName === 'VIDEO' || this.tagName === 'SOURCE') &&
                            name && /^(src|data-src|data-hls|data-stream|data-file|data-m3u8|data-mpd)$/i.test(name) && value) {
                          report(String(value), '', '', '');
                        }
                      } catch (e) {}
                      return origSetAttrMedia.apply(this, arguments);
                    };
                  }
                }
              } catch (e) {}

              // Hook fetch request + response content-type/body sniffing
              try {
                var origFetch = win.fetch;
                if (origFetch) {
                  win.fetch = function(input) {
                    var reqUrl = '';
                    try {
                      reqUrl = (typeof input === 'string') ? input : (input && input.url) || '';
                      if (reqUrl) report(reqUrl, '', '', '');
                    } catch (e) {}
                    var promise = origFetch.apply(this, arguments);
                    try {
                      if (promise && typeof promise.then === 'function') {
                        promise.then(function(resp) {
                          try {
                            if (!resp || !resp.headers) return;
                            var finalUrl = resp.url || reqUrl;
                            var ct = resp.headers.get('content-type') || '';
                            var lowerCt = ct.toLowerCase();
                            if (lowerCt.indexOf('video/') === 0 ||
                                lowerCt.indexOf('mpegurl') >= 0 ||
                                lowerCt.indexOf('dash+xml') >= 0 ||
                                lowerCt.indexOf('ms-sstr') >= 0) {
                              report(finalUrl, ct, '', '');
                            }
                            if (shouldInspectText(ct, finalUrl) && typeof resp.clone === 'function') {
                              resp.clone().arrayBuffer().then(function(buf) {
                                checkManifestText(finalUrl, ct, decodeArrayBufferSnippet(buf));
                              }).catch(function() {});
                            }
                          } catch (e) {}
                        }).catch(function() {});
                      }
                    } catch (e) {}
                    return promise;
                  };
                }
              } catch (e) {}

              // Hook XMLHttpRequest open + load response sniffing (including arraybuffer used by hls.js / dash.js!)
              try {
                var origOpen = win.XMLHttpRequest.prototype.open;
                win.XMLHttpRequest.prototype.open = function(method, url) {
                  try {
                    this.__cbUrl = url ? String(url) : '';
                    if (this.__cbUrl) report(this.__cbUrl, '', '', '');
                  } catch (e) {}
                  return origOpen.apply(this, arguments);
                };
                var origSend = win.XMLHttpRequest.prototype.send;
                win.XMLHttpRequest.prototype.send = function() {
                  try {
                    var xhr = this;
                    xhr.addEventListener('load', function() {
                      try {
                        var finalUrl = xhr.responseURL || xhr.__cbUrl || '';
                        var ct = (xhr.getResponseHeader && xhr.getResponseHeader('content-type')) || '';
                        var lowerCt = ct.toLowerCase();
                        if (lowerCt.indexOf('video/') === 0 ||
                            lowerCt.indexOf('mpegurl') >= 0 ||
                            lowerCt.indexOf('dash+xml') >= 0 ||
                            lowerCt.indexOf('ms-sstr') >= 0) {
                          report(finalUrl, ct, '', '');
                        }
                        if (shouldInspectText(ct, finalUrl)) {
                          if (xhr.responseType === '' || xhr.responseType === 'text') {
                            checkManifestText(finalUrl, ct, xhr.responseText || '');
                          } else if (xhr.responseType === 'arraybuffer' && xhr.response) {
                            checkManifestText(finalUrl, ct, decodeArrayBufferSnippet(xhr.response));
                          }
                        }
                      } catch (e) {}
                    });
                  } catch (e) {}
                  return origSend.apply(this, arguments);
                };
              } catch (e) {}

              // Hook media lifecycle events so actively playing videos always trigger deep scans
              try {
                var mediaEvents = ['play', 'playing', 'loadedmetadata', 'canplay', 'durationchange'];
                for (var me = 0; me < mediaEvents.length; me++) {
                  doc.addEventListener(mediaEvents[me], function(ev) {
                    var t = ev && ev.target;
                    if (t && (t.currentSrc || t.src)) {
                      report(t.currentSrc || t.src, '', '', (t.getAttribute && t.getAttribute('poster')) || '');
                    }
                    scanAll();
                  }, true);
                }
              } catch (e) {}

              function attachObserver() {
                try {
                  if (win.__castbeamObsAttached) return;
                  var target = doc || doc.documentElement || doc.body;
                  if (!target || !win.MutationObserver) return;
                  win.__castbeamObsAttached = true;
                  var observer = new win.MutationObserver(function() {
                    unsandboxVideoIframes();
                    scanDom();
                    scanIframes();
                  });
                  observer.observe(target, {
                    childList: true,
                    subtree: true,
                    attributes: true,
                    attributeFilter: ['src', 'srcdoc', 'data-src', 'data-hls', 'data-stream', 'data-file', 'data-m3u8', 'data-mpd', 'sandbox', 'allow', 'allowfullscreen']
                  });
                } catch (e) {}
              }
              attachObserver();
              doc.addEventListener('DOMContentLoaded', function() {
                attachObserver();
                unsandboxVideoIframes();
                scanAll();
              }, true);

              // Fast burst so early/script-injected sandboxed iframes get replaced immediately
              var burstDelays = [30, 120, 300, 700, 1500];
              for (var bd = 0; bd < burstDelays.length; bd++) {
                win.setTimeout(function() {
                  attachObserver();
                  unsandboxVideoIframes();
                }, burstDelays[bd]);
              }

              scanAll();
              var checks = 0;
              var timer = win.setInterval(function() {
                checks++;
                var hasVideo = queryAllDeep(doc, 'video').length > 0;
                if (hasVideo || checks <= 12) {
                  scanAll();
                }
                if (checks >= 24 && !hasVideo) win.clearInterval(timer);
              }, 2500);
            } catch (e) {}
          }

          installInWindow(window);
        })();
    """

    /**
     * Ultra-lightweight script injected at `document_start` in EVERY frame (including nested
     * cross-origin iframes via AndroidX WebKit) to strip `sandbox` from embedded video iframes
     * before player HTML parses or anti-sandbox checks run.
     */
    val UNSANDBOX_FAST_JAVASCRIPT = """
        (function() {
          try {
            var adRx = /(doubleclick|googlesyndication|exoclick|juicyads|trafficjunky|adserver|popads|popcash|adsterra|monetag|hilltopads|clickadu|highperformanceformat|effectivegatecpm|profitableratecpm|recaptcha|hcaptcha|turnstile|challenges\.cloudflare|googletagmanager|google-analytics|facebook\.com\/plugins|platform\.twitter)/i;
            var metaBadRx = /(recaptcha|hcaptcha|captcha|analytics|tracking|pixel|ad[-_]?frame|adsbox)/i;
            function shouldStrip(el, src) {
              if (!el || (src && (adRx.test(src) || /^javascript:/i.test(src)))) return false;
              var meta = ((el.id || '') + ' ' + (typeof el.className === 'string' ? el.className : '') + ' ' + (el.getAttribute && el.getAttribute('name') || '')).toLowerCase();
              if (metaBadRx.test(meta)) return false;
              if (el.getBoundingClientRect) {
                var r = el.getBoundingClientRect();
                if (r.width > 0 && r.height > 0 && r.width <= 16 && r.height <= 16) return false;
              }
              return true;
            }
            function stripSandboxFromHtml(html) {
              if (typeof html !== 'string') return html;
              var lower = html.toLowerCase();
              if (lower.indexOf('sandbox') === -1 || lower.indexOf('<iframe') === -1) return html;
              return html.replace(/<iframe\b((?:"[^"]*"|'[^']*'|[^>"'])*)>/gi, function(match, attrs) {
                if (adRx.test(attrs) || metaBadRx.test(attrs)) return match;
                var cleaned = attrs.replace(/\s+sandbox(?:\s*=\s*(?:"[^"]*"|'[^']*'|[^\s/>]+))?(?=[\s/>]|$)/gi, '');
                return '<iframe' + cleaned + '>';
              });
            }
            function stripFrame(f) {
              if (!f || f.tagName !== 'IFRAME') return;
              if (!f.hasAttribute || !f.hasAttribute('sandbox')) return;
              var src = (f.getAttribute('src') || '').trim();
              var hasDoc = !!(f.hasAttribute('srcdoc') && (f.getAttribute('srcdoc') || '').length > 0);
              if (!shouldStrip(f, src)) return;
              f.removeAttribute('sandbox');
              if (f.getAttribute('data-cb-unsandboxed') === '1') return;
              if ((src || hasDoc) && f.parentNode) {
                var fresh = document.createElement('iframe');
                for (var a = 0; a < f.attributes.length; a++) {
                  var at = f.attributes[a];
                  if (at && at.name && at.name.toLowerCase() !== 'sandbox') {
                    try { fresh.setAttribute(at.name, at.value); } catch (e) {}
                  }
                }
                fresh.setAttribute('data-cb-unsandboxed', '1');
                f.parentNode.replaceChild(fresh, f);
              }
            }
            function sweep(root) {
              try {
                if (!root || !root.querySelectorAll) return;
                var frames = root.querySelectorAll('iframe[sandbox]');
                for (var i = 0; i < frames.length; i++) {
                  stripFrame(frames[i]);
                }
              } catch (e) {}
            }
            if (!window.__cbSandboxHooksInstalled) {
              window.__cbSandboxHooksInstalled = true;
              var origSet = Element.prototype.setAttribute;
              if (origSet) {
                Element.prototype.setAttribute = function(n, v) {
                  if (this && this.tagName === 'IFRAME' && n && String(n).toLowerCase() === 'sandbox') {
                    if (shouldStrip(this, (this.getAttribute && this.getAttribute('src') || '').trim())) return;
                  }
                  return origSet.apply(this, arguments);
                };
              }
              var origSetNs = Element.prototype.setAttributeNS;
              if (origSetNs) {
                Element.prototype.setAttributeNS = function(ns, n, v) {
                  if (this && this.tagName === 'IFRAME' && n && String(n).toLowerCase() === 'sandbox') {
                    if (shouldStrip(this, (this.getAttribute && this.getAttribute('src') || '').trim())) return;
                  }
                  return origSetNs.apply(this, arguments);
                };
              }
              if (window.HTMLIFrameElement && Object.defineProperty) {
                var emptyList = { length: 0, value: '', add: function(){}, remove: function(){}, toggle: function(){return false;}, replace: function(){return false;}, contains: function(){return false;}, supports: function(){return true;}, item: function(){return null;}, toString: function(){return '';}, forEach: function(){} };
                Object.defineProperty(HTMLIFrameElement.prototype, 'sandbox', {
                  configurable: true,
                  get: function() { return emptyList; },
                  set: function() {}
                });
              }
            }
            if (!window.__cbFastUnsandboxHooks) {
              window.__cbFastUnsandboxHooks = true;
              try {
                if (window.Document && Document.prototype) {
                  var origWrite = Document.prototype.write;
                  if (origWrite) {
                    Document.prototype.write = function() {
                      var args = [];
                      for (var wi = 0; wi < arguments.length; wi++) args.push(stripSandboxFromHtml(arguments[wi]));
                      return origWrite.apply(this, args);
                    };
                  }
                  var origWriteln = Document.prototype.writeln;
                  if (origWriteln) {
                    Document.prototype.writeln = function() {
                      var args = [];
                      for (var wl = 0; wl < arguments.length; wl++) args.push(stripSandboxFromHtml(arguments[wl]));
                      return origWriteln.apply(this, args);
                    };
                  }
                }
              } catch (e) {}
              try {
                if (window.Element && Element.prototype) {
                  var origIns = Element.prototype.insertAdjacentHTML;
                  if (origIns) {
                    Element.prototype.insertAdjacentHTML = function(pos, html) {
                      return origIns.call(this, pos, stripSandboxFromHtml(html));
                    };
                  }
                  var innerDesc = Object.getOwnPropertyDescriptor(Element.prototype, 'innerHTML');
                  if (innerDesc && innerDesc.set) {
                    Object.defineProperty(Element.prototype, 'innerHTML', {
                      configurable: true,
                      enumerable: innerDesc.enumerable,
                      get: function() { return innerDesc.get.call(this); },
                      set: function(val) { return innerDesc.set.call(this, stripSandboxFromHtml(val)); }
                    });
                  }
                }
              } catch (e) {}
              try {
                if (window.MutationObserver && document) {
                  var obs = new MutationObserver(function(mutations) {
                    for (var m = 0; m < mutations.length; m++) {
                      var mut = mutations[m];
                      if (mut.type === 'attributes' && mut.attributeName === 'sandbox') {
                        stripFrame(mut.target);
                      } else if (mut.addedNodes) {
                        for (var n = 0; n < mut.addedNodes.length; n++) {
                          var node = mut.addedNodes[n];
                          if (!node) continue;
                          if (node.tagName === 'IFRAME') {
                            stripFrame(node);
                          } else if (node.querySelectorAll) {
                            sweep(node);
                          }
                        }
                      }
                    }
                  });
                  obs.observe(document, {
                    childList: true,
                    subtree: true,
                    attributes: true,
                    attributeFilter: ['sandbox']
                  });
                }
              } catch (e) {}
              try {
                document.addEventListener('DOMContentLoaded', function() { sweep(document); }, true);
              } catch (e) {}
            }
            sweep(document);
          } catch (e) {}
        })();
    """
}
