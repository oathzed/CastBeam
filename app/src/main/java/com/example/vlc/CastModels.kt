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

enum class ChromecastVideoMode(val label: String, val shortLabel: String) {
    AUTO("Automatic", "Auto"),
    FORCE_H264("Always H.264 (Safe)", "Force H.264"),
    DIRECT("Prefer Direct Play", "Direct")
}

data class VideoStreamInfo(
    val codec: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val is10Bit: Boolean = false,
    val isHdr: Boolean = false,
    val h264HighProfileUnsupported: Boolean = false,
    val inspected: Boolean = false
)

data class ChromecastCapabilities(
    val isLegacyHardware: Boolean,
    val supportsHevc: Boolean,
    val supportsAv1: Boolean,
    val supportsVp9: Boolean,
    val supports4k: Boolean,
    val supports10BitH264: Boolean,
    val maxWidth: Int,
    val maxHeight: Int
) {
    companion object {
        fun forRenderer(renderer: DiscoveredRenderer?): ChromecastCapabilities {
            val model = renderer?.modelName?.trim().orEmpty().lowercase(Locale.US)
            val name = renderer?.displayName?.trim().orEmpty().lowercase(Locale.US)
            val combined = "$model $name"

            val isChromecastHdGtv = combined.contains("google tv") && Regex("""\bhd\b""").containsMatchIn(combined)
            val isUltra = model.contains("ultra") || combined.contains("chromecast ultra")
            val isStreamer = model.contains("streamer") || combined.contains("google tv streamer")
            val isGoogleTv4k = !isChromecastHdGtv && (
                model.contains("google tv") ||
                    model.contains("sabrina") ||
                    model.contains("boreal") ||
                    model.contains("shield") ||
                    model.contains("android tv")
                )
            val isAndroidTvBox = model.contains("mibox") ||
                model.contains("mi box") ||
                model.contains("onn") ||
                model.contains("bravia") ||
                model.contains("sony") ||
                model.contains("hisense") ||
                model.contains("tcl") ||
                model.contains("philips") ||
                model.contains("vizio")

            return when {
                isStreamer -> ChromecastCapabilities(
                    isLegacyHardware = false,
                    supportsHevc = true,
                    supportsAv1 = true,
                    supportsVp9 = true,
                    supports4k = true,
                    supports10BitH264 = false,
                    maxWidth = 3840,
                    maxHeight = 2160
                )

                isUltra || isGoogleTv4k || isAndroidTvBox -> ChromecastCapabilities(
                    isLegacyHardware = false,
                    supportsHevc = true,
                    supportsAv1 = false,
                    supportsVp9 = true,
                    supports4k = !Regex("""\bhd\b""").containsMatchIn(model),
                    supports10BitH264 = false,
                    maxWidth = if (Regex("""\bhd\b""").containsMatchIn(model)) 1920 else 3840,
                    maxHeight = if (Regex("""\bhd\b""").containsMatchIn(model)) 1080 else 2160
                )

                isChromecastHdGtv -> ChromecastCapabilities(
                    isLegacyHardware = false,
                    supportsHevc = true,
                    supportsAv1 = true,
                    supportsVp9 = true,
                    supports4k = false,
                    supports10BitH264 = false,
                    maxWidth = 1920,
                    maxHeight = 1080
                )

                // Gen 1 ("Eureka Dongle"), Gen 2 ("Chromecast"), Gen 3 ("Chromecast"), or unknown:
                // Only 8-bit H.264 High@L4.1 <= 1080p and VP8 are universally guaranteed without dropping video.
                else -> ChromecastCapabilities(
                    isLegacyHardware = true,
                    supportsHevc = false,
                    supportsAv1 = false,
                    supportsVp9 = false,
                    supports4k = false,
                    supports10BitH264 = false,
                    maxWidth = 1920,
                    maxHeight = 1080
                )
            }
        }
    }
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
    CASTBEAM_TV("TV"),
    DLNA("DLNA"),
    KODI("KODI"),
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
    val dialApplicationUrl: String? = null,
    val kodiUsername: String? = null,
    val kodiPassword: String? = null,
    val isManual: Boolean = false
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
    val networkCachingMs: Int = 1500,
    val chromecastVideoMode: ChromecastVideoMode = ChromecastVideoMode.AUTO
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

data class SavedKodiDevice(
    val id: String,
    val displayName: String,
    val ipAddress: String,
    val port: Int = 8080,
    val username: String? = null,
    val password: String? = null,
    val versionLabel: String? = null
)

object KodiDeviceStore {

    private const val MAX_ENTRIES = 20

    fun buildId(ipAddress: String, port: Int): String =
        "manual:kodi:${ipAddress.trim().lowercase(Locale.US)}:$port"

    fun encode(entries: List<SavedKodiDevice>): String {
        val arr = JSONArray()
        entries.take(MAX_ENTRIES).forEach { entry ->
            arr.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("displayName", entry.displayName)
                    .put("ipAddress", entry.ipAddress)
                    .put("port", entry.port)
                    .put("username", entry.username.orEmpty())
                    .put("password", entry.password.orEmpty())
                    .put("versionLabel", entry.versionLabel.orEmpty())
            )
        }
        return arr.toString()
    }

    fun decode(raw: String?): List<SavedKodiDevice> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val result = mutableListOf<SavedKodiDevice>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val ip = obj.optString("ipAddress").trim()
                if (ip.isEmpty()) continue
                val port = obj.optInt("port", 8080).takeIf { it in 1..65535 } ?: 8080
                val id = obj.optString("id").trim().ifBlank { buildId(ip, port) }
                val displayName = obj.optString("displayName").trim().ifBlank { "Kodi ($ip)" }
                val username = obj.optString("username").takeIf { it.isNotBlank() }
                val password = obj.optString("password").takeIf { it.isNotBlank() }
                val versionLabel = obj.optString("versionLabel").takeIf { it.isNotBlank() }
                result.add(
                    SavedKodiDevice(
                        id = id,
                        displayName = displayName,
                        ipAddress = ip,
                        port = port,
                        username = username,
                        password = password,
                        versionLabel = versionLabel
                    )
                )
            }
            result.take(MAX_ENTRIES)
        }.getOrDefault(emptyList())
    }
}
