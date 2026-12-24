package com.example.vlc

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

enum class TranscodeQuality(val vlcValue: Int, val label: String, val shortLabel: String) {
    HIGH(0, "High · Best Quality", "High"),
    MEDIUM(1, "Medium · Balanced", "Medium"),
    LOW(2, "Low · Low Bandwidth", "Low"),
    LOW_CPU(3, "Low CPU · Fast Encode", "Fast");

    companion object {
        fun fromVlcValue(value: Int): TranscodeQuality =
            entries.firstOrNull { it.vlcValue == value } ?: HIGH
    }
}

enum class HwDecodeMode(val label: String) {
    AUTO("Automatic"),
    ENABLED("Enabled"),
    DISABLED("Software only")
}

enum class ThemeMode(val label: String) {
    DARK("Dark"),
    LIGHT("Light"),
    SYSTEM("System")
}

enum class PlaybackPhase {
    IDLE,
    OPENING,
    BUFFERING,
    PLAYING,
    PAUSED,
    STOPPED,
    ENDED,
    ERROR
}

enum class DiscoverySource {
    LIBVLC,
    NSD,
    SSDP,
    BOTH
}

enum class CastProtocol(val badgeLabel: String) {
    CHROMECAST("CAST"),
    DLNA("DLNA"),
    ROKU("ROKU"),
    AIRPLAY("AIRPLAY"),
    DIAL("DIAL")
}

data class DiscoveredRenderer(
    val id: String,
    val name: String,
    val displayName: String,
    val type: String,
    val canVideo: Boolean,
    val canAudio: Boolean,
    val source: DiscoverySource = DiscoverySource.LIBVLC,
    val protocol: CastProtocol = CastProtocol.CHROMECAST,
    val ipAddress: String? = null,
    val port: Int = 8009,
    val modelName: String? = null,
    val manufacturer: String? = null,
    val avTransportUrl: String? = null,
    val renderingControlUrl: String? = null,
    val dialApplicationUrl: String? = null
)

data class TrackOption(
    val id: Int,
    val name: String,
    val index: Int = 0,
    val language: String? = null,
    val codec: String? = null
)

data class CastEngineSettings(
    val quality: TranscodeQuality = TranscodeQuality.HIGH,
    val audioPassthrough: Boolean = false,
    val autoTranscodeContainers: Boolean = true,
    val hwDecodeMode: HwDecodeMode = HwDecodeMode.AUTO,
    val networkCachingMs: Int = 1500
)

data class CastEngineSnapshot(
    val engineReady: Boolean = false,
    val engineError: String? = null,
    val vlcVersion: String = "LibVLC",
    val activeDiscoverers: List<String> = emptyList(),
    val nsdActive: Boolean = false,
    val nsdError: String? = null,
    val ssdpActive: Boolean = false,
    val isScanning: Boolean = false,
    val isWifiConnected: Boolean = false,
    val hasActiveVpn: Boolean = false,
    val localNetworkPermissionRequired: Boolean = false,
    val localNetworkPermissionGranted: Boolean = true,
    val renderers: List<DiscoveredRenderer> = emptyList(),
    val selectedRenderer: DiscoveredRenderer? = null,
    val currentUrl: String? = null,
    val currentTitle: String? = null,
    val currentExtension: String = "",
    val isTranscodingActive: Boolean = false,
    val phase: PlaybackPhase = PlaybackPhase.IDLE,
    val bufferingPercent: Float = 0f,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val isSeekable: Boolean = false,
    val isMetadataLoading: Boolean = false,
    val isMetadataParsed: Boolean = false,
    val isLiveStream: Boolean = false,
    val volume: Int = 85,
    val audioTracks: List<TrackOption> = emptyList(),
    val selectedAudioTrackId: Int = -1,
    val subtitleTracks: List<TrackOption> = emptyList(),
    val selectedSubtitleTrackId: Int = -1,
    val lastErrorMessage: String? = null,
    val isLocalVideoAttached: Boolean = false
)

data class UrlProbeResult(
    val originalUrl: String,
    val resolvedUrl: String,
    val title: String,
    val extension: String,
    val contentType: String?,
    val contentLengthBytes: Long?,
    val isLikelyVideo: Boolean,
    val needsTranscode: Boolean,
    val isHlsOrDash: Boolean,
    val probeSucceeded: Boolean,
    val errorMessage: String? = null
)

data class RecentCastDevice(
    val id: String,
    val protocol: CastProtocol,
    val displayName: String,
    val ipAddress: String? = null,
    val lastUsedAtMs: Long = System.currentTimeMillis()
)

object RecentCastDeviceStore {

    private const val MAX_ENTRIES = 30

    private fun normalizeName(raw: String): String =
        raw.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")

    fun matches(entry: RecentCastDevice, renderer: DiscoveredRenderer): Boolean {
        if (entry.id == renderer.id) return true
        if (entry.protocol != renderer.protocol) return false
        val normEntry = normalizeName(entry.displayName)
        val normRenderer = normalizeName(renderer.displayName)
        if (normEntry.isNotEmpty() && normEntry == normRenderer) return true
        val entryIp = entry.ipAddress?.takeIf { it.isNotBlank() }
        val rendererIp = renderer.ipAddress?.takeIf { it.isNotBlank() }
        return entryIp != null && entryIp == rendererIp
    }

    fun findMatchIndex(entries: List<RecentCastDevice>, renderer: DiscoveredRenderer): Int =
        entries.indexOfFirst { matches(it, renderer) }

    fun recordUsage(
        existing: List<RecentCastDevice>,
        renderer: DiscoveredRenderer,
        usedAtMs: Long = System.currentTimeMillis()
    ): List<RecentCastDevice> {
        val updated = RecentCastDevice(
            id = renderer.id,
            protocol = renderer.protocol,
            displayName = renderer.displayName,
            ipAddress = renderer.ipAddress,
            lastUsedAtMs = usedAtMs
        )
        val remaining = existing.filterNot { matches(it, renderer) }
        return (listOf(updated) + remaining).take(MAX_ENTRIES)
    }

    fun encode(entries: List<RecentCastDevice>): String {
        val arr = JSONArray()
        entries.take(MAX_ENTRIES).forEach { entry ->
            arr.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("protocol", entry.protocol.name)
                    .put("displayName", entry.displayName)
                    .put("ipAddress", entry.ipAddress.orEmpty())
                    .put("lastUsedAtMs", entry.lastUsedAtMs)
            )
        }
        return arr.toString()
    }

    fun decode(raw: String?): List<RecentCastDevice> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val result = mutableListOf<RecentCastDevice>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                if (id.isEmpty()) continue
                val protocolName = obj.optString("protocol").trim()
                val protocol = runCatching { CastProtocol.valueOf(protocolName) }.getOrNull()
                    ?: CastProtocol.CHROMECAST
                val displayName = obj.optString("displayName").trim()
                val ip = obj.optString("ipAddress").trim().takeIf { it.isNotEmpty() }
                val ts = obj.optLong("lastUsedAtMs", 0L)
                result.add(
                    RecentCastDevice(
                        id = id,
                        protocol = protocol,
                        displayName = displayName,
                        ipAddress = ip,
                        lastUsedAtMs = ts
                    )
                )
            }
            result.sortedByDescending { it.lastUsedAtMs }.take(MAX_ENTRIES)
        }.getOrDefault(emptyList())
    }
}
