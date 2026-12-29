package com.example.browser

data class DetectedStream(
    val url: String,
    val title: String,
    val extension: String,
    val mimeType: String? = null,
    val source: String = "Network",
    val referer: String? = null,
    val origin: String? = null,
    val userAgent: String? = null,
    val frameUrl: String? = null,
    val isPlaylist: Boolean = false,
    val isMasterPlaylist: Boolean = false,
    val isChildVariant: Boolean = false,
    val isAudioOrSubOnly: Boolean = false,
    val isSegment: Boolean = false,
    val isJunk: Boolean = false,
    val isLive: Boolean = false,
    val isShortClip: Boolean = false,
    val isActivePlayer: Boolean = false,
    val segmentHits: Int = 0,
    val durationSeconds: Int? = null,
    val verified: Boolean = false,
    val resolution: String? = null,
    val bandwidthKbps: Int? = null,
    val variantCount: Int = 0,
    val contentLengthBytes: Long? = null,
    val posterUrl: String? = null,
    val needsTranscode: Boolean = false,
    val priority: Int = 50,
    val detectedAtMs: Long = System.currentTimeMillis()
) {
    /** True when the link is a real watchable candidate rather than a segment, audio/sub track, or junk. */
    val isWatchableCandidate: Boolean
        get() = !isJunk && !isSegment && !isAudioOrSubOnly
}
