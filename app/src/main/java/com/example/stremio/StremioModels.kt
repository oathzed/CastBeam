package com.example.stremio

data class StremioCatalogRef(
    val type: String,
    val id: String,
    val name: String,
    val supportsSearch: Boolean
)

data class StremioAddon(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val manifestUrl: String,
    val baseUrl: String,
    val logoUrl: String?,
    val resources: Set<String>,
    val types: Set<String>,
    val idPrefixes: List<String>,
    val catalogs: List<StremioCatalogRef>,
    val enabled: Boolean = true,
    val streamTypes: Set<String> = emptySet(),
    val streamIdPrefixes: List<String> = emptyList()
) {
    val supportsCatalogSearch: Boolean
        get() = catalogs.any { it.supportsSearch }

    val supportsStreams: Boolean
        get() = "stream" in resources

    val supportsMeta: Boolean
        get() = "meta" in resources

    val effectiveStreamTypes: Set<String>
        get() = streamTypes.ifEmpty { types }

    val effectiveStreamIdPrefixes: List<String>
        get() = streamIdPrefixes.ifEmpty { idPrefixes }

    fun supportsStreamFor(type: String, videoId: String): Boolean {
        if (!enabled || !supportsStreams) return false
        val effTypes = effectiveStreamTypes
        if (effTypes.isNotEmpty() && effTypes.none { it.equals(type, ignoreCase = true) }) return false
        val effPrefixes = effectiveStreamIdPrefixes
        if (effPrefixes.isNotEmpty() && effPrefixes.none { videoId.startsWith(it, ignoreCase = true) }) return false
        return true
    }
}

data class StremioCatalogItem(
    val id: String,
    val type: String,
    val name: String,
    val year: String?,
    val posterUrl: String?,
    val description: String?,
    val runtimeMinutes: Int?,
    val sourceAddonName: String,
    val sourceAddonBaseUrl: String
)

data class StremioEpisode(
    val id: String,
    val season: Int,
    val episode: Int,
    val title: String,
    val released: String?
)

data class StremioMetaDetails(
    val id: String,
    val type: String,
    val name: String,
    val year: String?,
    val posterUrl: String?,
    val description: String?,
    val runtimeMinutes: Int?,
    val episodes: List<StremioEpisode>,
    val imdbId: String? = null
)

data class StremioStream(
    val key: String,
    val url: String?,
    val title: String,
    val subtitle: String?,
    val addonName: String,
    val addonId: String,
    val infoHash: String?,
    val qualityLabel: String?,
    val resolutionPixels: Int,
    val fileSizeBytes: Long?,
    val estimatedBitrateMbps: Float?,
    val codecHint: String?,
    val headers: Map<String, String>,
    val notWebReady: Boolean,
    val extension: String,
    val isRecommended: Boolean = false,
    val recommendationReason: String? = null,
    val fitsNetwork: Boolean = true,
    val isRiskyForNetwork: Boolean = false
) {
    val isDirectPlayable: Boolean
        get() = !url.isNullOrBlank() && (url.startsWith("http://", true) || url.startsWith("https://", true))

    val isTorrentOnly: Boolean
        get() = !isDirectPlayable && !infoHash.isNullOrBlank()
}

data class NetworkSpeedInfo(
    val downloadMbps: Float,
    val safeBitrateMbps: Float,
    val sourceLabel: String,
    val measuredAtMs: Long,
    val isWifi: Boolean,
    val isMetered: Boolean,
    val tierLabel: String
)

data class StremioStreamQueryResult(
    val streams: List<StremioStream>,
    val addonErrors: List<String>,
    val queriedAddonCount: Int
)
