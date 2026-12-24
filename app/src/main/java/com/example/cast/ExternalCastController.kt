package com.example.cast

import android.os.Handler
import android.os.Looper
import com.example.vlc.CastProtocol
import com.example.vlc.DiscoveredRenderer
import com.example.vlc.PlaybackPhase
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manages active playback sessions for non-Chromecast protocols (DLNA, Roku ECP, AirPlay, and DIAL).
 * Runs SOAP/HTTP network calls on a background thread and posts state updates to the main thread.
 */
class ExternalCastController(
    private val onStateUpdate: (
        phase: PlaybackPhase?,
        positionMs: Long?,
        durationMs: Long?,
        isSeekable: Boolean?,
        isLive: Boolean?,
        volume: Int?,
        errorMessage: String?
    ) -> Unit,
    private val onSessionEnded: () -> Unit,
    private val isAppInForeground: () -> Boolean
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val sessionGeneration = AtomicInteger(0)

    @Volatile
    private var activeRenderer: DiscoveredRenderer? = null

    @Volatile
    private var isPolling = false

    @Volatile
    private var lastRokuVolume = 85

    @Volatile
    private var currentPhase = PlaybackPhase.IDLE

    private var lastKnownDurationMs = 0L
    private var lastKnownPositionMs = 0L
    private var isLiveSession = false

    fun hasActiveSession(): Boolean = activeRenderer != null

    fun play(
        renderer: DiscoveredRenderer,
        streamUrl: String,
        title: String,
        extension: String,
        startTimeMs: Long = 0L
    ) {
        val gen = sessionGeneration.incrementAndGet()
        stopPolling()
        activeRenderer = renderer
        lastKnownDurationMs = 0L
        lastKnownPositionMs = startTimeMs.coerceAtLeast(0L)
        isLiveSession = extension.equals("m3u8", ignoreCase = true) ||
            extension.equals("mpd", ignoreCase = true)
        currentPhase = PlaybackPhase.OPENING

        if (renderer.protocol == CastProtocol.DIAL) {
            // Amazon deprecated its closed-source Fling/Whisperplay SDK; DIAL alone cannot accept arbitrary video URLs.
            activeRenderer = null
            currentPhase = PlaybackPhase.ERROR
            postUpdate(
                phase = PlaybackPhase.ERROR,
                errorMessage = "${renderer.displayName} only advertised DIAL (Amazon Fling is closed/discontinued). " +
                    "Open a DLNA receiver app on your Fire TV (such as AirScreen or Kodi) and tap Rescan to cast directly."
            )
            onSessionEnded()
            return
        }

        postUpdate(
            phase = PlaybackPhase.OPENING,
            positionMs = startTimeMs.coerceAtLeast(0L),
            durationMs = 0L,
            isSeekable = false,
            isLive = isLiveSession,
            errorMessage = null
        )

        executor.execute {
            val result = when (renderer.protocol) {
                CastProtocol.DLNA -> {
                    val controlUrl = renderer.avTransportUrl
                    if (controlUrl.isNullOrBlank()) {
                        SoapResult.Error("${renderer.displayName} does not expose a DLNA AVTransport endpoint.")
                    } else {
                        DlnaSoapController.setAvTransportUriAndPlay(
                            controlUrl = controlUrl,
                            streamUrl = streamUrl,
                            title = title,
                            extension = extension,
                            isLive = isLiveSession
                        )
                    }
                }
                CastProtocol.ROKU -> {
                    val ip = renderer.ipAddress
                    if (ip.isNullOrBlank()) {
                        SoapResult.Error("Missing IP address for ${renderer.displayName}.")
                    } else {
                        RokuEcpController.playVideo(
                            ipAddress = ip,
                            port = renderer.port,
                            streamUrl = streamUrl,
                            title = title,
                            extension = extension
                        )
                    }
                }
                CastProtocol.AIRPLAY -> {
                    val ip = renderer.ipAddress
                    if (ip.isNullOrBlank()) {
                        SoapResult.Error("Missing IP address for ${renderer.displayName}.")
                    } else {
                        AirPlayController.playVideo(
                            ipAddress = ip,
                            port = renderer.port,
                            streamUrl = streamUrl
                        )
                    }
                }
                else -> SoapResult.Error("Unsupported cast protocol: ${renderer.protocol}")
            }

            if (sessionGeneration.get() != gen) return@execute

            when (result) {
                is SoapResult.Error -> {
                    activeRenderer = null
                    currentPhase = PlaybackPhase.ERROR
                    postUpdate(
                        phase = PlaybackPhase.ERROR,
                        errorMessage = result.message
                    )
                    mainHandler.post { onSessionEnded() }
                }
                is SoapResult.Success -> {
                    if (startTimeMs > 2_000L && !isLiveSession) {
                        when (renderer.protocol) {
                            CastProtocol.DLNA -> renderer.avTransportUrl?.let { url ->
                                DlnaSoapController.seek(url, startTimeMs)
                            }
                            CastProtocol.AIRPLAY -> renderer.ipAddress?.let { ip ->
                                AirPlayController.seek(ip, renderer.port, startTimeMs)
                            }
                            else -> Unit
                        }
                    }
                    currentPhase = PlaybackPhase.PLAYING
                    postUpdate(
                        phase = PlaybackPhase.PLAYING,
                        isSeekable = renderer.protocol == CastProtocol.ROKU || renderer.protocol == CastProtocol.AIRPLAY,
                        errorMessage = null
                    )
                    when {
                        renderer.protocol == CastProtocol.DLNA && !renderer.avTransportUrl.isNullOrBlank() ->
                            startPolling(gen, renderer.avTransportUrl)
                        renderer.protocol == CastProtocol.AIRPLAY && !renderer.ipAddress.isNullOrBlank() ->
                            startAirPlayPolling(gen, renderer.ipAddress, renderer.port)
                    }
                }
            }
        }
    }

    fun togglePlayPause() {
        val renderer = activeRenderer ?: return
        val gen = sessionGeneration.get()
        executor.execute {
            if (sessionGeneration.get() != gen) return@execute
            when (renderer.protocol) {
                CastProtocol.DLNA -> {
                    val url = renderer.avTransportUrl ?: return@execute
                    val shouldPause = currentPhase == PlaybackPhase.PLAYING || currentPhase == PlaybackPhase.BUFFERING
                    val res = if (shouldPause) DlnaSoapController.pause(url) else DlnaSoapController.play(url)
                    if (res is SoapResult.Success && sessionGeneration.get() == gen) {
                        currentPhase = if (shouldPause) PlaybackPhase.PAUSED else PlaybackPhase.PLAYING
                        postUpdate(phase = currentPhase)
                    } else if (res is SoapResult.Error && sessionGeneration.get() == gen) {
                        postUpdate(errorMessage = res.message)
                    }
                }
                CastProtocol.ROKU -> {
                    val ip = renderer.ipAddress ?: return@execute
                    val res = RokuEcpController.togglePlayPause(ip, renderer.port)
                    if (res is SoapResult.Success && sessionGeneration.get() == gen) {
                        currentPhase = if (currentPhase == PlaybackPhase.PAUSED) {
                            PlaybackPhase.PLAYING
                        } else {
                            PlaybackPhase.PAUSED
                        }
                        postUpdate(phase = currentPhase)
                    }
                }
                CastProtocol.AIRPLAY -> {
                    val ip = renderer.ipAddress ?: return@execute
                    val shouldPause = currentPhase == PlaybackPhase.PLAYING || currentPhase == PlaybackPhase.BUFFERING
                    val res = AirPlayController.setRate(ip, renderer.port, playing = !shouldPause)
                    if (res is SoapResult.Success && sessionGeneration.get() == gen) {
                        currentPhase = if (shouldPause) PlaybackPhase.PAUSED else PlaybackPhase.PLAYING
                        postUpdate(phase = currentPhase)
                    } else if (res is SoapResult.Error && sessionGeneration.get() == gen) {
                        postUpdate(errorMessage = res.message)
                    }
                }
                else -> Unit
            }
        }
    }

    fun stop(emitState: Boolean = true) {
        val renderer = activeRenderer
        activeRenderer = null
        sessionGeneration.incrementAndGet()
        stopPolling()
        currentPhase = PlaybackPhase.STOPPED

        if (renderer != null) {
            executor.execute {
                when (renderer.protocol) {
                    CastProtocol.DLNA -> renderer.avTransportUrl?.let { DlnaSoapController.stop(it) }
                    CastProtocol.ROKU -> renderer.ipAddress?.let { RokuEcpController.stop(it, renderer.port) }
                    CastProtocol.AIRPLAY -> renderer.ipAddress?.let { AirPlayController.stop(it, renderer.port) }
                    else -> Unit
                }
            }
        }
        if (emitState) {
            postUpdate(
                phase = PlaybackPhase.STOPPED,
                positionMs = 0L,
                errorMessage = null
            )
            onSessionEnded()
        }
    }

    fun seekTo(positionMs: Long) {
        val renderer = activeRenderer ?: return
        val clamped = if (lastKnownDurationMs > 0L) {
            positionMs.coerceIn(0L, lastKnownDurationMs)
        } else {
            positionMs.coerceAtLeast(0L)
        }
        val gen = sessionGeneration.get()
        when (renderer.protocol) {
            CastProtocol.DLNA -> {
                val url = renderer.avTransportUrl ?: return
                executor.execute {
                    if (sessionGeneration.get() != gen) return@execute
                    val res = DlnaSoapController.seek(url, clamped)
                    if (res is SoapResult.Success && sessionGeneration.get() == gen) {
                        lastKnownPositionMs = clamped
                        postUpdate(positionMs = clamped)
                    }
                }
            }
            CastProtocol.AIRPLAY -> {
                val ip = renderer.ipAddress ?: return
                executor.execute {
                    if (sessionGeneration.get() != gen) return@execute
                    val res = AirPlayController.seek(ip, renderer.port, clamped)
                    if (res is SoapResult.Success && sessionGeneration.get() == gen) {
                        lastKnownPositionMs = clamped
                        postUpdate(positionMs = clamped)
                    }
                }
            }
            else -> Unit
        }
    }

    fun seekBy(deltaMs: Long) {
        val renderer = activeRenderer ?: return
        when (renderer.protocol) {
            CastProtocol.DLNA, CastProtocol.AIRPLAY -> seekTo(lastKnownPositionMs + deltaMs)
            CastProtocol.ROKU -> {
                val ip = renderer.ipAddress ?: return
                executor.execute {
                    if (deltaMs >= 0L) {
                        RokuEcpController.seekForward(ip, renderer.port)
                    } else {
                        RokuEcpController.seekBack(ip, renderer.port)
                    }
                }
            }
            else -> Unit
        }
    }

    fun setVolume(volumePercent: Int) {
        val renderer = activeRenderer ?: return
        val clamped = volumePercent.coerceIn(0, 100)
        when (renderer.protocol) {
            CastProtocol.DLNA -> {
                val rcUrl = renderer.renderingControlUrl
                if (!rcUrl.isNullOrBlank()) {
                    executor.execute { DlnaSoapController.setVolume(rcUrl, clamped) }
                }
                postUpdate(volume = clamped)
            }
            CastProtocol.ROKU -> {
                val ip = renderer.ipAddress ?: return
                val increase = clamped >= lastRokuVolume
                if (clamped != lastRokuVolume) {
                    lastRokuVolume = clamped
                    executor.execute { RokuEcpController.nudgeVolume(ip, renderer.port, increase) }
                }
                postUpdate(volume = clamped)
            }
            CastProtocol.AIRPLAY -> {
                val ip = renderer.ipAddress ?: return
                executor.execute { AirPlayController.setVolume(ip, renderer.port, clamped) }
                postUpdate(volume = clamped)
            }
            else -> Unit
        }
    }

    private fun startPolling(gen: Int, avTransportUrl: String) {
        stopPolling()
        isPolling = true
        val runnable = object : Runnable {
            override fun run() {
                if (!isPolling || sessionGeneration.get() != gen) return
                executor.execute {
                    if (!isPolling || sessionGeneration.get() != gen) return@execute
                    val transport = DlnaSoapController.getTransportInfo(avTransportUrl)
                    val position = DlnaSoapController.getPositionInfo(avTransportUrl)

                    if (sessionGeneration.get() != gen) return@execute

                    val nextPhase = when (transport) {
                        is SoapResult.Success -> when (transport.value.state) {
                            "PLAYING" -> PlaybackPhase.PLAYING
                            "PAUSED_PLAYBACK" -> PlaybackPhase.PAUSED
                            "TRANSITIONING" -> PlaybackPhase.BUFFERING
                            "STOPPED" -> PlaybackPhase.STOPPED
                            else -> currentPhase
                        }
                        is SoapResult.Error -> currentPhase
                    }
                    currentPhase = nextPhase

                    if (position is SoapResult.Success) {
                        if (position.value.durationMs > 0L) {
                            lastKnownDurationMs = position.value.durationMs
                        }
                        if (position.value.positionMs >= 0L) {
                            lastKnownPositionMs = position.value.positionMs
                        }
                    }

                    val seekable = lastKnownDurationMs > 0L
                    postUpdate(
                        phase = nextPhase,
                        positionMs = lastKnownPositionMs,
                        durationMs = lastKnownDurationMs,
                        isSeekable = seekable,
                        isLive = !seekable && isLiveSession
                    )

                    if (nextPhase == PlaybackPhase.STOPPED) {
                        activeRenderer = null
                        stopPolling()
                        mainHandler.post { onSessionEnded() }
                        return@execute
                    }

                    val delayMs = if (isAppInForeground()) 1_500L else 4_000L
                    if (isPolling && sessionGeneration.get() == gen) {
                        mainHandler.postDelayed(this, delayMs)
                    }
                }
            }
        }
        mainHandler.postDelayed(runnable, 1_500L)
    }

    private fun startAirPlayPolling(gen: Int, ipAddress: String, port: Int) {
        stopPolling()
        isPolling = true
        var sawActivePlayback = false
        var pollCount = 0
        val runnable = object : Runnable {
            override fun run() {
                if (!isPolling || sessionGeneration.get() != gen) return
                executor.execute {
                    if (!isPolling || sessionGeneration.get() != gen) return@execute
                    pollCount++
                    when (val infoRes = AirPlayController.getPlaybackInfo(ipAddress, port)) {
                        is SoapResult.Success -> {
                            val info = infoRes.value
                            if (info.parsedXml) {
                                if (info.isPlaying || info.readyToPlay || info.durationMs > 0L) {
                                    sawActivePlayback = true
                                }
                                if (info.durationMs > 0L) {
                                    lastKnownDurationMs = info.durationMs
                                }
                                if (info.positionMs >= 0L) {
                                    lastKnownPositionMs = info.positionMs
                                }
                                val nextPhase = when {
                                    info.isPlaying -> PlaybackPhase.PLAYING
                                    sawActivePlayback && !info.readyToPlay && info.durationMs == 0L -> PlaybackPhase.STOPPED
                                    sawActivePlayback && info.readyToPlay -> PlaybackPhase.PAUSED
                                    !sawActivePlayback && pollCount > 10 && !info.readyToPlay && info.durationMs == 0L -> PlaybackPhase.STOPPED
                                    else -> currentPhase
                                }
                                currentPhase = nextPhase
                                val seekable = lastKnownDurationMs > 0L || isLiveSession.not()
                                postUpdate(
                                    phase = nextPhase,
                                    positionMs = lastKnownPositionMs,
                                    durationMs = lastKnownDurationMs,
                                    isSeekable = seekable,
                                    isLive = lastKnownDurationMs == 0L && isLiveSession
                                )
                                if (nextPhase == PlaybackPhase.STOPPED) {
                                    activeRenderer = null
                                    stopPolling()
                                    mainHandler.post { onSessionEnded() }
                                    return@execute
                                }
                            }
                        }
                        is SoapResult.Error -> Unit
                    }

                    val delayMs = if (isAppInForeground()) 1_500L else 4_000L
                    if (isPolling && sessionGeneration.get() == gen) {
                        mainHandler.postDelayed(this, delayMs)
                    }
                }
            }
        }
        mainHandler.postDelayed(runnable, 2_000L)
    }

    private fun stopPolling() {
        isPolling = false
    }

    private fun postUpdate(
        phase: PlaybackPhase? = null,
        positionMs: Long? = null,
        durationMs: Long? = null,
        isSeekable: Boolean? = null,
        isLive: Boolean? = null,
        volume: Int? = null,
        errorMessage: String? = null
    ) {
        mainHandler.post {
            onStateUpdate(phase, positionMs, durationMs, isSeekable, isLive, volume, errorMessage)
        }
    }

    fun release() {
        stop(emitState = false)
        runCatching { executor.shutdownNow() }
    }
}
