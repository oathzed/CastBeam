package com.example.cast

import android.os.Handler
import android.os.Looper
import com.example.tv.TvCompanionClient
import com.example.tv.TvWakeResult
import com.example.vlc.CastProtocol
import com.example.vlc.DiscoveredRenderer
import com.example.vlc.PlaybackPhase
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manages active playback sessions for non-Chromecast protocols (DLNA, Kodi JSON-RPC, Roku ECP, AirPlay, and DIAL).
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

    @Volatile
    private var pendingSeekTargetMs = -1L

    @Volatile
    private var pendingSeekOriginMs = -1L

    @Volatile
    private var pendingSeekHoldUntilMs = 0L

    fun hasActiveSession(): Boolean = activeRenderer != null

    fun play(
        renderer: DiscoveredRenderer,
        streamUrl: String,
        title: String,
        extension: String,
        startTimeMs: Long = 0L,
        httpReferer: String? = null,
        httpUserAgent: String? = null,
        httpCookies: String? = null
    ) {
        val gen = sessionGeneration.incrementAndGet()
        stopPolling()
        activeRenderer = renderer
        lastKnownDurationMs = 0L
        lastKnownPositionMs = startTimeMs.coerceAtLeast(0L)
        pendingSeekTargetMs = -1L
        pendingSeekOriginMs = -1L
        pendingSeekHoldUntilMs = 0L
        isLiveSession = false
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
                CastProtocol.CASTBEAM_TV -> {
                    val ip = renderer.ipAddress
                    if (ip.isNullOrBlank()) {
                        SoapResult.Error("Missing IP address for ${renderer.displayName}.")
                    } else {
                        TvCompanionClient.playVideo(
                            ipAddress = ip,
                            port = renderer.port,
                            streamUrl = streamUrl,
                            title = title,
                            startTimeMs = startTimeMs,
                            httpReferer = httpReferer,
                            httpUserAgent = httpUserAgent,
                            httpCookies = httpCookies
                        )
                    }
                }
                CastProtocol.KODI -> {
                    val ip = renderer.ipAddress
                    if (ip.isNullOrBlank()) {
                        SoapResult.Error("Missing IP address for ${renderer.displayName}.")
                    } else {
                        val initialAttempt = KodiJsonRpcController.playVideo(
                            ipAddress = ip,
                            port = renderer.port,
                            streamUrl = streamUrl,
                            username = renderer.kodiUsername,
                            password = renderer.kodiPassword
                        )
                        if (initialAttempt is SoapResult.Error &&
                            KodiJsonRpcController.isUnreachableMessage(initialAttempt.message) &&
                            sessionGeneration.get() == gen
                        ) {
                            wakeKodiAndPlay(gen, renderer, ip, streamUrl, initialAttempt)
                        } else {
                            initialAttempt
                        }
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
                    if (renderer.protocol == CastProtocol.KODI && !renderer.ipAddress.isNullOrBlank()) {
                        val kodiIp = renderer.ipAddress
                        // If Kodi was open in the background, ask the TV companion to bring it to the foreground.
                        Thread {
                            runCatching { TvCompanionClient.launchKodi(kodiIp) }
                        }.apply { isDaemon = true }.start()
                    }
                    if (startTimeMs > 2_000L && !isLiveSession) {
                        when (renderer.protocol) {
                            CastProtocol.DLNA -> renderer.avTransportUrl?.let { url ->
                                DlnaSoapController.seek(url, startTimeMs)
                            }
                            CastProtocol.AIRPLAY -> renderer.ipAddress?.let { ip ->
                                AirPlayController.seek(ip, renderer.port, startTimeMs)
                            }
                            CastProtocol.KODI -> renderer.ipAddress?.let { ip ->
                                // Kodi opens streams asynchronously; retry once shortly after open so resume lands reliably.
                                var seekRes = KodiJsonRpcController.seekTo(
                                    ipAddress = ip,
                                    port = renderer.port,
                                    positionMs = startTimeMs,
                                    username = renderer.kodiUsername,
                                    password = renderer.kodiPassword
                                )
                                if (seekRes is SoapResult.Error && sessionGeneration.get() == gen) {
                                    runCatching { Thread.sleep(1_200L) }
                                    if (sessionGeneration.get() == gen) {
                                        seekRes = KodiJsonRpcController.seekTo(
                                            ipAddress = ip,
                                            port = renderer.port,
                                            positionMs = startTimeMs,
                                            username = renderer.kodiUsername,
                                            password = renderer.kodiPassword
                                        )
                                    }
                                }
                            }
                            else -> Unit
                        }
                    }
                    currentPhase = PlaybackPhase.PLAYING
                    postUpdate(
                        phase = PlaybackPhase.PLAYING,
                        isSeekable = renderer.protocol == CastProtocol.ROKU ||
                            renderer.protocol == CastProtocol.AIRPLAY ||
                            renderer.protocol == CastProtocol.KODI ||
                            renderer.protocol == CastProtocol.CASTBEAM_TV,
                        errorMessage = null
                    )
                    when {
                        renderer.protocol == CastProtocol.CASTBEAM_TV && !renderer.ipAddress.isNullOrBlank() ->
                            startCastBeamTvPolling(gen, renderer)
                        renderer.protocol == CastProtocol.DLNA && !renderer.avTransportUrl.isNullOrBlank() ->
                            startPolling(gen, renderer.avTransportUrl)
                        renderer.protocol == CastProtocol.AIRPLAY && !renderer.ipAddress.isNullOrBlank() ->
                            startAirPlayPolling(gen, renderer.ipAddress, renderer.port)
                        renderer.protocol == CastProtocol.KODI && !renderer.ipAddress.isNullOrBlank() ->
                            startKodiPolling(gen, renderer)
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
                CastProtocol.CASTBEAM_TV -> {
                    val ip = renderer.ipAddress ?: return@execute
                    val res = TvCompanionClient.togglePlayPause(ip, renderer.port)
                    if (res is SoapResult.Success && sessionGeneration.get() == gen) {
                        currentPhase = if (res.value) PlaybackPhase.PLAYING else PlaybackPhase.PAUSED
                        postUpdate(phase = currentPhase)
                    } else if (res is SoapResult.Error && sessionGeneration.get() == gen) {
                        postUpdate(errorMessage = res.message)
                    }
                }
                CastProtocol.KODI -> {
                    val ip = renderer.ipAddress ?: return@execute
                    val res = KodiJsonRpcController.togglePlayPause(
                        ipAddress = ip,
                        port = renderer.port,
                        username = renderer.kodiUsername,
                        password = renderer.kodiPassword
                    )
                    if (res is SoapResult.Success && sessionGeneration.get() == gen) {
                        currentPhase = if (res.value) PlaybackPhase.PLAYING else PlaybackPhase.PAUSED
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
        pendingSeekTargetMs = -1L
        pendingSeekOriginMs = -1L
        pendingSeekHoldUntilMs = 0L
        currentPhase = PlaybackPhase.STOPPED

        if (renderer != null) {
            executor.execute {
                when (renderer.protocol) {
                    CastProtocol.CASTBEAM_TV -> renderer.ipAddress?.let {
                        TvCompanionClient.stop(it, renderer.port)
                    }
                    CastProtocol.DLNA -> renderer.avTransportUrl?.let { DlnaSoapController.stop(it) }
                    CastProtocol.ROKU -> renderer.ipAddress?.let { RokuEcpController.stop(it, renderer.port) }
                    CastProtocol.AIRPLAY -> renderer.ipAddress?.let { AirPlayController.stop(it, renderer.port) }
                    CastProtocol.KODI -> renderer.ipAddress?.let {
                        KodiJsonRpcController.stop(
                            ipAddress = it,
                            port = renderer.port,
                            username = renderer.kodiUsername,
                            password = renderer.kodiPassword
                        )
                    }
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
        val nowMs = System.currentTimeMillis()
        if (renderer.protocol == CastProtocol.DLNA ||
            renderer.protocol == CastProtocol.AIRPLAY ||
            renderer.protocol == CastProtocol.KODI ||
            renderer.protocol == CastProtocol.CASTBEAM_TV
        ) {
            if (pendingSeekTargetMs < 0L || nowMs >= pendingSeekHoldUntilMs) {
                pendingSeekOriginMs = lastKnownPositionMs
            }
            pendingSeekTargetMs = clamped
            pendingSeekHoldUntilMs = nowMs + 3_500L
            lastKnownPositionMs = clamped
            postUpdate(positionMs = clamped)
        }
        when (renderer.protocol) {
            CastProtocol.CASTBEAM_TV -> {
                val ip = renderer.ipAddress ?: return
                executor.execute {
                    if (sessionGeneration.get() != gen) return@execute
                    val res = TvCompanionClient.seekTo(ip, renderer.port, clamped)
                    if (res is SoapResult.Success && sessionGeneration.get() == gen) {
                        lastKnownPositionMs = clamped
                        postUpdate(positionMs = clamped)
                    }
                }
            }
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
            CastProtocol.KODI -> {
                val ip = renderer.ipAddress ?: return
                executor.execute {
                    if (sessionGeneration.get() != gen) return@execute
                    val res = KodiJsonRpcController.seekTo(
                        ipAddress = ip,
                        port = renderer.port,
                        positionMs = clamped,
                        username = renderer.kodiUsername,
                        password = renderer.kodiPassword
                    )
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
        val nowMs = System.currentTimeMillis()
        val basePos = if (pendingSeekTargetMs >= 0L && nowMs < pendingSeekHoldUntilMs) {
            pendingSeekTargetMs
        } else {
            lastKnownPositionMs
        }
        when (renderer.protocol) {
            CastProtocol.DLNA, CastProtocol.AIRPLAY, CastProtocol.KODI, CastProtocol.CASTBEAM_TV -> seekTo(basePos + deltaMs)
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
            CastProtocol.CASTBEAM_TV -> {
                val ip = renderer.ipAddress ?: return
                executor.execute { TvCompanionClient.setVolume(ip, renderer.port, clamped) }
                postUpdate(volume = clamped)
            }
            CastProtocol.KODI -> {
                val ip = renderer.ipAddress ?: return
                executor.execute {
                    KodiJsonRpcController.setVolume(
                        ipAddress = ip,
                        port = renderer.port,
                        volumePercent = clamped,
                        username = renderer.kodiUsername,
                        password = renderer.kodiPassword
                    )
                }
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
                            isLiveSession = false
                        }
                        if (position.value.positionMs >= 0L) {
                            applyPolledPosition(position.value.positionMs)
                        }
                    }

                    val seekable = lastKnownDurationMs > 0L || !isLiveSession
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
                                    isLiveSession = false
                                }
                                if (info.positionMs >= 0L) {
                                    applyPolledPosition(info.positionMs)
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

    private fun startKodiPolling(gen: Int, renderer: DiscoveredRenderer) {
        val ip = renderer.ipAddress ?: return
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
                    when (
                        val statusRes = KodiJsonRpcController.getPlaybackStatus(
                            ipAddress = ip,
                            port = renderer.port,
                            username = renderer.kodiUsername,
                            password = renderer.kodiPassword
                        )
                    ) {
                        is SoapResult.Success -> {
                            val status = statusRes.value
                            if (status.isActive) {
                                sawActivePlayback = true
                                if (status.durationMs > 0L) {
                                    lastKnownDurationMs = status.durationMs
                                    isLiveSession = false
                                }
                                if (status.positionMs >= 0L) {
                                    applyPolledPosition(status.positionMs)
                                }
                                val nextPhase = if (status.isPlaying) {
                                    PlaybackPhase.PLAYING
                                } else {
                                    PlaybackPhase.PAUSED
                                }
                                currentPhase = nextPhase
                                postUpdate(
                                    phase = nextPhase,
                                    positionMs = lastKnownPositionMs,
                                    durationMs = lastKnownDurationMs,
                                    isSeekable = status.canSeek || lastKnownDurationMs > 0L,
                                    isLive = lastKnownDurationMs == 0L && isLiveSession,
                                    volume = status.volumePercent
                                )
                            } else if (sawActivePlayback || pollCount > 12) {
                                currentPhase = PlaybackPhase.STOPPED
                                activeRenderer = null
                                stopPolling()
                                postUpdate(phase = PlaybackPhase.STOPPED)
                                mainHandler.post { onSessionEnded() }
                                return@execute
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
        mainHandler.postDelayed(runnable, 1_500L)
    }

    private fun startCastBeamTvPolling(gen: Int, renderer: DiscoveredRenderer) {
        val ip = renderer.ipAddress ?: return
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
                    when (val statusRes = TvCompanionClient.getPlaybackStatus(ip, renderer.port)) {
                        is SoapResult.Success -> {
                            val status = statusRes.value
                            if (status.phase == PlaybackPhase.ERROR) {
                                currentPhase = PlaybackPhase.ERROR
                                activeRenderer = null
                                stopPolling()
                                postUpdate(
                                    phase = PlaybackPhase.ERROR,
                                    errorMessage = status.errorMessage ?: "CastBeam TV could not play this stream."
                                )
                                mainHandler.post { onSessionEnded() }
                                return@execute
                            }
                            if (status.isActive || status.phase == PlaybackPhase.PLAYING || status.phase == PlaybackPhase.PAUSED || status.phase == PlaybackPhase.BUFFERING || status.phase == PlaybackPhase.OPENING) {
                                sawActivePlayback = true
                                if (status.durationMs > 0L) {
                                    lastKnownDurationMs = status.durationMs
                                    isLiveSession = false
                                }
                                if (status.positionMs >= 0L) {
                                    applyPolledPosition(status.positionMs)
                                }
                                currentPhase = status.phase
                                postUpdate(
                                    phase = status.phase,
                                    positionMs = lastKnownPositionMs,
                                    durationMs = lastKnownDurationMs,
                                    isSeekable = status.isSeekable || lastKnownDurationMs > 0L,
                                    isLive = status.isLive,
                                    volume = status.volume,
                                    errorMessage = null
                                )
                            } else if (sawActivePlayback || pollCount > 10 || (pollCount > 6 && (status.phase == PlaybackPhase.ENDED || status.phase == PlaybackPhase.STOPPED))) {
                                activeRenderer = null
                                stopPolling()
                                if (!sawActivePlayback && status.phase != PlaybackPhase.ENDED) {
                                    currentPhase = PlaybackPhase.ERROR
                                    postUpdate(
                                        phase = PlaybackPhase.ERROR,
                                        errorMessage = status.errorMessage ?: "CastBeam TV could not open this stream."
                                    )
                                } else {
                                    currentPhase = if (status.phase == PlaybackPhase.ENDED) PlaybackPhase.ENDED else PlaybackPhase.STOPPED
                                    postUpdate(phase = currentPhase)
                                }
                                mainHandler.post { onSessionEnded() }
                                return@execute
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
        mainHandler.postDelayed(runnable, 1_500L)
    }

    private fun applyPolledPosition(reportedMs: Long) {
        val nowMs = System.currentTimeMillis()
        val activeTarget = pendingSeekTargetMs
        if (activeTarget >= 0L && nowMs < pendingSeekHoldUntilMs) {
            val distToTarget = kotlin.math.abs(reportedMs - activeTarget)
            val distToOrigin = if (pendingSeekOriginMs >= 0L) {
                kotlin.math.abs(reportedMs - pendingSeekOriginMs)
            } else {
                Long.MAX_VALUE
            }
            val settled = distToTarget <= 6_000L &&
                (kotlin.math.abs(activeTarget - pendingSeekOriginMs) <= 6_000L ||
                    distToTarget < distToOrigin)
            if (settled) {
                pendingSeekTargetMs = -1L
                pendingSeekOriginMs = -1L
                pendingSeekHoldUntilMs = 0L
                lastKnownPositionMs = reportedMs
            }
        } else {
            pendingSeekTargetMs = -1L
            pendingSeekOriginMs = -1L
            pendingSeekHoldUntilMs = 0L
            lastKnownPositionMs = reportedMs
        }
    }

    private fun wakeKodiAndPlay(
        gen: Int,
        renderer: DiscoveredRenderer,
        ip: String,
        streamUrl: String,
        originalError: SoapResult.Error
    ): SoapResult<Unit> {
        return when (val wake = TvCompanionClient.launchKodi(ip)) {
            is TvWakeResult.Error -> {
                if (wake.companionMissing) {
                    SoapResult.Error(
                        "${originalError.message} Install and open CastBeam TV Companion on your TV to launch Kodi automatically."
                    )
                } else {
                    SoapResult.Error(wake.message)
                }
            }
            is TvWakeResult.Launched -> {
                var kodiReady = false
                for (attempt in 0 until 22) {
                    if (sessionGeneration.get() != gen) {
                        return SoapResult.Error("Cast cancelled.")
                    }
                    runCatching { Thread.sleep(1_200L) }
                    if (sessionGeneration.get() != gen) {
                        return SoapResult.Error("Cast cancelled.")
                    }
                    val ping = KodiJsonRpcController.pingAndGetInfo(
                        ipAddress = ip,
                        port = renderer.port,
                        username = renderer.kodiUsername,
                        password = renderer.kodiPassword
                    )
                    if (ping is SoapResult.Success) {
                        kodiReady = true
                        break
                    }
                }
                if (!kodiReady) {
                    return SoapResult.Error(
                        "Sent wake command to ${renderer.displayName}, but Kodi's HTTP server didn't respond in time."
                    )
                }
                // Give Kodi's player a brief moment to finish initializing after JSON-RPC comes up.
                runCatching { Thread.sleep(700L) }
                if (sessionGeneration.get() != gen) {
                    return SoapResult.Error("Cast cancelled.")
                }
                KodiJsonRpcController.playVideo(
                    ipAddress = ip,
                    port = renderer.port,
                    streamUrl = streamUrl,
                    username = renderer.kodiUsername,
                    password = renderer.kodiPassword
                )
            }
        }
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
