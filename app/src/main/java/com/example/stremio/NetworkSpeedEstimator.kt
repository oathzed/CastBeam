package com.example.stremio

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong

object NetworkSpeedEstimator {

    private const val CACHE_TTL_MS = 45_000L
    private const val WIFI_PROBE_BYTES = 16_000_000
    private const val METERED_PROBE_BYTES = 4_000_000
    private const val PROBE_URL_PREFIX = "https://speed.cloudflare.com/__down?bytes="
    private const val WIFI_MAX_PROBE_MS = 2_800L
    private const val METERED_MAX_PROBE_MS = 1_800L
    private const val WARMUP_MIN_BYTES = 192 * 1024L
    private const val WARMUP_MAX_MS = 400L
    private const val SAMPLE_WINDOW_MS = 250L
    private const val TARGET_STEADY_SAMPLES = 8

    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var cached: NetworkSpeedInfo? = null

    suspend fun measure(context: Context, forceRefresh: Boolean = false): NetworkSpeedInfo =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val prev = cached
            if (!forceRefresh && prev != null && now - prev.measuredAtMs < CACHE_TTL_MS) {
                return@withContext prev
            }

            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val activeNetwork = cm?.activeNetwork
            val caps = activeNetwork?.let { cm.getNetworkCapabilities(it) }
            val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
            val isMetered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
            val reportedDownMbps = ((caps?.linkDownstreamBandwidthKbps ?: 0) / 1000f)
                .takeIf { it > 0.2f }

            val measuredMbps = runThroughputProbe(isMetered = isMetered)
            val finalMbps = when {
                measuredMbps != null && measuredMbps > 0.3f -> measuredMbps
                reportedDownMbps != null -> reportedDownMbps.coerceAtMost(250f)
                else -> 12f
            }
            val sourceLabel = when {
                measuredMbps != null && measuredMbps > 0.3f -> "Live speed test"
                reportedDownMbps != null -> "System link estimate"
                else -> "Default estimate"
            }

            val rounded = (finalMbps * 10f).roundToLong() / 10f
            val safeCeiling = (rounded * 0.65f * 10f).roundToLong() / 10f
            val info = NetworkSpeedInfo(
                downloadMbps = rounded,
                safeBitrateMbps = safeCeiling,
                sourceLabel = sourceLabel,
                measuredAtMs = System.currentTimeMillis(),
                isWifi = isWifi,
                isMetered = isMetered,
                tierLabel = tierLabelFor(rounded)
            )
            cached = info
            info
        }

    private fun runThroughputProbe(isMetered: Boolean): Float? {
        val probeBytes = if (isMetered) METERED_PROBE_BYTES else WIFI_PROBE_BYTES
        val maxProbeMs = if (isMetered) METERED_MAX_PROBE_MS else WIFI_MAX_PROBE_MS
        val url = "$PROBE_URL_PREFIX$probeBytes"

        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("Cache-Control", "no-cache, no-store")
                .build()

            probeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body ?: return null
                val buf = ByteArray(64 * 1024)

                // Start timing only after DNS/TCP/TLS/TTFB headers have already completed so
                // cold-connection vs. warm keep-alive runs measure the same steady-state link.
                val headerTimeNs = System.nanoTime()
                val maxProbeNs = maxProbeMs * 1_000_000L
                val warmupMaxNs = WARMUP_MAX_MS * 1_000_000L
                val sampleWindowNs = SAMPLE_WINDOW_MS * 1_000_000L

                var totalBytes = 0L
                var warmedUp = false
                var steadyStartNs = 0L
                var steadyBytes = 0L
                var windowStartNs = 0L
                var windowBytes = 0L
                val samples = ArrayList<Double>(TARGET_STEADY_SAMPLES)

                body.byteStream().use { input ->
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        val nowNs = System.nanoTime()
                        totalBytes += read

                        if (!warmedUp) {
                            if (totalBytes >= WARMUP_MIN_BYTES || nowNs - headerTimeNs >= warmupMaxNs) {
                                warmedUp = true
                                steadyStartNs = nowNs
                                windowStartNs = nowNs
                                steadyBytes = 0L
                                windowBytes = 0L
                            }
                        } else {
                            steadyBytes += read
                            windowBytes += read
                            val windowElapsedNs = nowNs - windowStartNs
                            if (windowElapsedNs >= sampleWindowNs) {
                                val mbps = (windowBytes * 8.0) / (windowElapsedNs / 1_000_000_000.0) / 1_000_000.0
                                if (mbps in 0.2..2000.0) {
                                    samples.add(mbps)
                                }
                                windowStartNs = nowNs
                                windowBytes = 0L
                            }
                        }

                        if (nowNs - headerTimeNs >= maxProbeNs || samples.size >= TARGET_STEADY_SAMPLES) {
                            break
                        }
                    }
                }

                if (totalBytes < 64 * 1024L) return null

                val measuredMbps = when {
                    samples.size >= 5 -> {
                        // Drop the single lowest and highest window to suppress micro-stalls & OS buffer bursts.
                        val sorted = samples.sorted()
                        sorted.subList(1, sorted.size - 1).average()
                    }
                    samples.size >= 3 -> {
                        val sorted = samples.sorted()
                        sorted[sorted.size / 2]
                    }
                    warmedUp && steadyBytes >= 64 * 1024L -> {
                        val steadySec = ((System.nanoTime() - steadyStartNs) / 1_000_000_000.0).coerceAtLeast(0.08)
                        (steadyBytes * 8.0) / steadySec / 1_000_000.0
                    }
                    else -> {
                        val totalSec = ((System.nanoTime() - headerTimeNs) / 1_000_000_000.0).coerceAtLeast(0.08)
                        (totalBytes * 8.0) / totalSec / 1_000_000.0
                    }
                }

                measuredMbps.toFloat().coerceIn(0.4f, 1000f)
            }
        }.getOrNull()
    }

    private fun tierLabelFor(mbps: Float): String = when {
        mbps >= 40f -> "4K Ready"
        mbps >= 15f -> "1080p Smooth"
        mbps >= 6f -> "720p Smooth"
        else -> "Data Saver / SD"
    }

    /**
     * Ranks Stremio streams so the #1 direct HTTP(S) stream delivers the sharpest picture
     * that fits comfortably under the measured connection speed without buffering.
     */
    fun rankStreamsForNetwork(
        streams: List<StremioStream>,
        speed: NetworkSpeedInfo
    ): List<StremioStream> {
        if (streams.isEmpty()) return emptyList()

        val safeLimit = speed.safeBitrateMbps
        val riskyThreshold = speed.downloadMbps * 0.85f

        val annotated = streams.map { stream ->
            val est = stream.estimatedBitrateMbps ?: 5f
            val fits = est <= safeLimit
            val risky = stream.isDirectPlayable && est > riskyThreshold
            stream.copy(
                isRecommended = false,
                recommendationReason = null,
                fitsNetwork = fits,
                isRiskyForNetwork = risky
            )
        }

        val directStreams = annotated.filter { it.isDirectPlayable }
        val nonDirectStreams = annotated.filterNot { it.isDirectPlayable }

        if (directStreams.isEmpty()) {
            return nonDirectStreams
        }

        // Prefer streams that comfortably fit under the safe headroom; pick the highest resolution & cleanest format.
        val fitting = directStreams.filter { it.fitsNetwork }
        val bestStream = if (fitting.isNotEmpty()) {
            fitting.maxWithOrNull(
                compareBy<StremioStream>(
                    { it.resolutionPixels },
                    { if (it.extension in setOf("mp4", "m3u8", "mpd")) 2 else 1 },
                    { if (!it.notWebReady) 1 else 0 },
                    { -(it.estimatedBitrateMbps ?: 5f) } // slightly leaner bitrate wins tie for stability
                )
            )
        } else {
            // Connection is slower than every available stream: pick the lowest bitrate to minimize buffering.
            directStreams.minByOrNull { it.estimatedBitrateMbps ?: 999f }
        }

        val bestReason = bestStream?.let { pick ->
            val qual = pick.qualityLabel ?: "Stream"
            val rate = pick.estimatedBitrateMbps?.let { "~${it} Mbps" } ?: "Auto"
            if (pick.fitsNetwork) {
                "Best for ${speed.downloadMbps} Mbps · $qual ($rate)"
            } else {
                "Lowest bitrate option · $qual ($rate)"
            }
        }

        val rankedDirect = directStreams.sortedWith(
            compareByDescending<StremioStream> { it.key == bestStream?.key }
                .thenByDescending { it.fitsNetwork }
                .thenBy { it.isRiskyForNetwork }
                .thenByDescending { it.resolutionPixels }
                .thenBy { it.estimatedBitrateMbps ?: 99f }
        ).map { stream ->
            if (stream.key == bestStream?.key) {
                stream.copy(isRecommended = true, recommendationReason = bestReason)
            } else {
                stream
            }
        }

        return rankedDirect + nonDirectStreams
    }
}
