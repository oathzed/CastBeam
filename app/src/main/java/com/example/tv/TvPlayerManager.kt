package com.example.tv

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.vlc.PlaybackPhase
import com.example.vlc.TrackOption
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.util.concurrent.atomic.AtomicLong

private const val TV_PLAYER_TAG = "TvPlayerManager"

/**
 * Video decoding pipeline for the built-in TV player.
 * LibVLC bundles FFmpeg (libavcodec/libavformat/libswscale).
 *
 * - [HDR_DIRECT]: Native SurfaceView + MediaCodec HW pass-through (zero-copy HDR10/HLG BT.2020 on HDR TVs),
 *   falling back to FFmpeg automatically for unsupported codecs.
 * - [FFMPEG_SW]: Forces LibVLC's bundled FFmpeg (avcodec) software decoder so HDR streams are
 *   tone-mapped through the OpenGL pipeline on SDR displays or buggy HW decoders.
 */
enum class TvDecoderMode(val label: String) {
    HDR_DIRECT("HDR Direct"),
    FFMPEG_SW("FFmpeg")
}

data class TvPlayerState(
    val isActive: Boolean = false,
    val phase: PlaybackPhase = PlaybackPhase.IDLE,
    val url: String? = null,
    val title: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val isSeekable: Boolean = false,
    val isLive: Boolean = false,
    val volume: Int = 100,
    val bufferingPercent: Float = 0f,
    val errorMessage: String? = null,
    val audioTracks: List<TrackOption> = emptyList(),
    val selectedAudioTrackId: Int = -1,
    val subtitleTracks: List<TrackOption> = emptyList(),
    val selectedSubtitleTrackId: Int = -1,
    val decoderMode: TvDecoderMode = TvDecoderMode.HDR_DIRECT,
    val closedByUser: Boolean = false
)

/**
 * Manages the built-in LibVLC/FFmpeg video player inside CastBeam TV Companion so phones
 * can cast directly to the TV app without requiring Kodi.
 */
object TvPlayerManager {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val initLock = Any()
    private val playbackGeneration = AtomicLong(0L)

    @Volatile
    private var libVLC: LibVLC? = null

    @Volatile
    private var mediaPlayer: MediaPlayer? = null

    @Volatile
    private var attachedLayout: VLCVideoLayout? = null

    @Volatile
    private var attachedToPlayerLayout: VLCVideoLayout? = null

    @Volatile
    private var pendingReconnectRunnable: Runnable? = null

    @Volatile
    private var pendingPlayRequest: PendingPlay? = null

    @Volatile
    private var pendingResumeMs: Long = 0L

    @Volatile
    private var isInitializing = false

    @Volatile
    private var appContextRef: Context? = null

    @Volatile
    private var lastHttpReferer: String? = null

    @Volatile
    private var lastHttpUserAgent: String? = null

    @Volatile
    private var lastHttpCookies: String? = null

    @Volatile
    private var isTransitioningMedia = false

    @Volatile
    private var mediaStartEpochMs = 0L

    @Volatile
    private var activeMediaGeneration = 0L

    @Volatile
    private var lastObservedPlayingPosMs = 0L

    @Volatile
    private var autoReconnectAttempts = 0

    @Volatile
    private var triedSoftwareFallback = false

    @Volatile
    private var userRequestedStop = false

    private val _state = MutableStateFlow(TvPlayerState())
    val state: StateFlow<TvPlayerState> = _state.asStateFlow()

    private data class PendingPlay(
        val gen: Long,
        val url: String,
        val title: String,
        val startTimeMs: Long,
        val httpReferer: String?,
        val httpUserAgent: String?,
        val httpCookies: String?
    )

    private val eventListener = MediaPlayer.EventListener { event ->
        val player = mediaPlayer ?: return@EventListener
        val eventGen = activeMediaGeneration
        mainHandler.post {
            if (eventGen != playbackGeneration.get()) {
                return@post
            }
            when (event.type) {
                MediaPlayer.Event.Opening -> {
                    isTransitioningMedia = false
                    _state.update {
                        it.copy(
                            isActive = true,
                            phase = PlaybackPhase.OPENING,
                            bufferingPercent = 0f,
                            errorMessage = null,
                            closedByUser = false
                        )
                    }
                }
                MediaPlayer.Event.Buffering -> {
                    val pct = event.buffering.coerceIn(0f, 100f)
                    _state.update { current ->
                        val nextPhase = when {
                            pct >= 100f && current.phase == PlaybackPhase.BUFFERING -> PlaybackPhase.PLAYING
                            pct < 100f && (current.phase == PlaybackPhase.PLAYING || current.phase == PlaybackPhase.OPENING) ->
                                PlaybackPhase.BUFFERING
                            else -> current.phase
                        }
                        current.copy(
                            isActive = true,
                            phase = nextPhase,
                            bufferingPercent = pct
                        )
                    }
                }
                MediaPlayer.Event.Playing -> {
                    isTransitioningMedia = false
                    val resumeMs = pendingResumeMs
                    if (resumeMs > 2_000L && player.isSeekable) {
                        pendingResumeMs = 0L
                        runCatching { player.time = resumeMs }
                    }
                    refreshTracks(player)
                    val dur = player.length.coerceAtLeast(0L)
                    _state.update {
                        it.copy(
                            isActive = true,
                            phase = PlaybackPhase.PLAYING,
                            durationMs = dur,
                            isSeekable = player.isSeekable,
                            isLive = dur == 0L && !player.isSeekable,
                            bufferingPercent = 100f,
                            errorMessage = null,
                            closedByUser = false
                        )
                    }
                }
                MediaPlayer.Event.Paused -> {
                    _state.update { it.copy(phase = PlaybackPhase.PAUSED) }
                }
                MediaPlayer.Event.Stopped -> {
                    if (isTransitioningMedia && !userRequestedStop) {
                        Log.d(TV_PLAYER_TAG, "Ignoring transient Stopped event while switching media")
                        return@post
                    }
                    if (!userRequestedStop) {
                        val current = _state.value
                        val elapsedMs = System.currentTimeMillis() - mediaStartEpochMs
                        if (current.isActive && current.url != null && autoReconnectAttempts < 2 && elapsedMs < 30_000L) {
                            scheduleAutoReconnect(eventGen, current.url, current.title, current.positionMs, current.decoderMode, "transient stop")
                            return@post
                        }
                    }
                    _state.update { current ->
                        if (current.phase == PlaybackPhase.ERROR) {
                            current
                        } else {
                            current.copy(
                                isActive = false,
                                phase = PlaybackPhase.STOPPED,
                                positionMs = if (userRequestedStop) 0L else current.positionMs,
                                bufferingPercent = 0f,
                                closedByUser = userRequestedStop
                            )
                        }
                    }
                }
                MediaPlayer.Event.EndReached -> {
                    if (isTransitioningMedia && !userRequestedStop) {
                        Log.d(TV_PLAYER_TAG, "Ignoring transient EndReached event while switching media")
                        return@post
                    }
                    val current = _state.value
                    val posMs = maxOf(current.positionMs, lastObservedPlayingPosMs)
                    val durMs = current.durationMs
                    val elapsedMs = System.currentTimeMillis() - mediaStartEpochMs
                    val endedUnexpectedlyEarly = !userRequestedStop && current.url != null && (
                        current.isLive ||
                            durMs == 0L ||
                            (posMs < 20_000L && elapsedMs < 35_000L) ||
                            (durMs > 60_000L && posMs + 15_000L < durMs)
                        )
                    Log.w(
                        TV_PLAYER_TAG,
                        "EndReached posMs=$posMs durMs=$durMs elapsedMs=$elapsedMs live=${current.isLive} early=$endedUnexpectedlyEarly retries=$autoReconnectAttempts"
                    )
                    if (endedUnexpectedlyEarly) {
                        if (autoReconnectAttempts < 2) {
                            scheduleAutoReconnect(eventGen, current.url!!, current.title, posMs, current.decoderMode, "premature EOF")
                            return@post
                        }
                        _state.update {
                            it.copy(
                                isActive = false,
                                phase = PlaybackPhase.ERROR,
                                bufferingPercent = 0f,
                                errorMessage = "Stream ended early or lost connection. Tap Retry to resume.",
                                closedByUser = false
                            )
                        }
                        return@post
                    }
                    _state.update {
                        it.copy(
                            isActive = false,
                            phase = PlaybackPhase.ENDED,
                            bufferingPercent = 0f,
                            closedByUser = false
                        )
                    }
                }
                MediaPlayer.Event.EncounteredError -> {
                    val current = _state.value
                    Log.w(TV_PLAYER_TAG, "LibVLC reported playback error for ${current.url} mode=${current.decoderMode}")
                    if (!userRequestedStop && current.url != null) {
                        if (current.decoderMode == TvDecoderMode.HDR_DIRECT && !triedSoftwareFallback) {
                            triedSoftwareFallback = true
                            Log.i(TV_PLAYER_TAG, "Retrying playback in FFMPEG_SW mode after HW error")
                            scheduleAutoReconnect(
                                eventGen,
                                current.url,
                                current.title,
                                maxOf(current.positionMs, lastObservedPlayingPosMs),
                                TvDecoderMode.FFMPEG_SW,
                                "HW decoder error"
                            )
                            return@post
                        }
                        if (autoReconnectAttempts < 2) {
                            scheduleAutoReconnect(
                                eventGen,
                                current.url,
                                current.title,
                                maxOf(current.positionMs, lastObservedPlayingPosMs),
                                current.decoderMode,
                                "network/decoder error"
                            )
                            return@post
                        }
                    }
                    _state.update {
                        it.copy(
                            isActive = false,
                            phase = PlaybackPhase.ERROR,
                            errorMessage = "CastBeam TV could not play this stream. Try retrying or switch to Kodi.",
                            closedByUser = false
                        )
                    }
                }
                MediaPlayer.Event.TimeChanged -> {
                    val pos = event.timeChanged.coerceAtLeast(0L)
                    if (pos > lastObservedPlayingPosMs) lastObservedPlayingPosMs = pos
                    val dur = player.length.coerceAtLeast(0L)
                    _state.update {
                        it.copy(
                            positionMs = pos,
                            durationMs = if (dur > 0L) dur else it.durationMs,
                            isSeekable = player.isSeekable,
                            isLive = dur == 0L && !player.isSeekable
                        )
                    }
                }
                MediaPlayer.Event.LengthChanged -> {
                    val dur = event.lengthChanged.coerceAtLeast(0L)
                    _state.update {
                        it.copy(
                            durationMs = dur,
                            isLive = dur == 0L && !player.isSeekable
                        )
                    }
                }
                MediaPlayer.Event.SeekableChanged -> {
                    _state.update {
                        it.copy(
                            isSeekable = event.seekable,
                            isLive = it.durationMs == 0L && !event.seekable
                        )
                    }
                }
                MediaPlayer.Event.ESAdded,
                MediaPlayer.Event.ESDeleted,
                MediaPlayer.Event.ESSelected -> {
                    refreshTracks(player)
                }
            }
        }
    }

    private fun bestDecoderModeForDisplay(): TvDecoderMode {
        // Always start with hardware MediaCodec decoding on SurfaceView: smooth 1080p/4K playback on
        // SDR Android TVs and zero-copy HDR10/HLG BT.2020 on HDR TVs. Falls back automatically to
        // FFMPEG_SW if MediaCodec reports an error for a particular stream.
        return TvDecoderMode.HDR_DIRECT
    }

    private fun cancelPendingReconnect() {
        pendingReconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingReconnectRunnable = null
    }

    /**
     * Marks an incoming `/play` session as active before TvPlayerActivity finishes launching
     * so stale `STOPPED`/`closedByUser` state cannot close the new player or drop the phone poll.
     */
    fun prepareForIncomingPlay(streamUrl: String, title: String, startTimeMs: Long = 0L) {
        val cleanedUrl = streamUrl.trim()
        if (cleanedUrl.isEmpty()) return
        val displayTitle = title.trim().ifBlank { "Cast Stream" }
        playbackGeneration.incrementAndGet()
        cancelPendingReconnect()
        userRequestedStop = false
        isTransitioningMedia = true
        mediaStartEpochMs = System.currentTimeMillis()
        _state.update {
            it.copy(
                isActive = true,
                phase = PlaybackPhase.OPENING,
                url = cleanedUrl,
                title = displayTitle,
                positionMs = startTimeMs.coerceAtLeast(0L),
                durationMs = 0L,
                isSeekable = false,
                isLive = false,
                bufferingPercent = 0f,
                errorMessage = null,
                audioTracks = emptyList(),
                selectedAudioTrackId = -1,
                subtitleTracks = emptyList(),
                selectedSubtitleTrackId = -1,
                decoderMode = bestDecoderModeForDisplay(),
                closedByUser = false
            )
        }
    }

    fun play(
        context: Context,
        streamUrl: String,
        title: String,
        startTimeMs: Long = 0L,
        httpReferer: String? = null,
        httpUserAgent: String? = null,
        httpCookies: String? = null
    ) {
        val cleanedUrl = streamUrl.trim()
        if (cleanedUrl.isEmpty()) {
            _state.update {
                it.copy(
                    isActive = false,
                    phase = PlaybackPhase.ERROR,
                    errorMessage = "Empty stream URL.",
                    closedByUser = false
                )
            }
            return
        }
        val appContext = context.applicationContext
        appContextRef = appContext
        val displayTitle = title.trim().ifBlank { "Cast Stream" }
        val mode = bestDecoderModeForDisplay()
        val gen = playbackGeneration.incrementAndGet()
        cancelPendingReconnect()
        lastHttpReferer = httpReferer?.takeIf { it.isNotBlank() }
        lastHttpUserAgent = httpUserAgent?.takeIf { it.isNotBlank() }
        lastHttpCookies = httpCookies?.takeIf { it.isNotBlank() }
        userRequestedStop = false
        autoReconnectAttempts = 0
        triedSoftwareFallback = false
        lastObservedPlayingPosMs = startTimeMs.coerceAtLeast(0L)
        mediaStartEpochMs = System.currentTimeMillis()
        isTransitioningMedia = true

        _state.update {
            it.copy(
                isActive = true,
                phase = PlaybackPhase.OPENING,
                url = cleanedUrl,
                title = displayTitle,
                positionMs = startTimeMs.coerceAtLeast(0L),
                durationMs = 0L,
                isSeekable = false,
                isLive = false,
                bufferingPercent = 0f,
                errorMessage = null,
                audioTracks = emptyList(),
                selectedAudioTrackId = -1,
                subtitleTracks = emptyList(),
                selectedSubtitleTrackId = -1,
                decoderMode = mode,
                closedByUser = false
            )
        }

        val player = mediaPlayer
        val vlc = libVLC
        if (player != null && vlc != null) {
            mainHandler.post {
                if (gen != playbackGeneration.get()) return@post
                startMediaInternal(gen, vlc, player, cleanedUrl, startTimeMs, mode)
            }
        } else {
            pendingPlayRequest = PendingPlay(
                gen,
                cleanedUrl,
                displayTitle,
                startTimeMs,
                lastHttpReferer,
                lastHttpUserAgent,
                lastHttpCookies
            )
            ensureEngineAsync(appContext)
        }
    }

    fun retry() {
        val current = _state.value
        val url = current.url ?: return
        val ctx = appContextRef ?: return
        val startMs = if (current.phase == PlaybackPhase.ENDED) 0L else current.positionMs
        play(ctx, url, current.title, startMs, lastHttpReferer, lastHttpUserAgent, lastHttpCookies)
    }

    private fun scheduleAutoReconnect(
        expectedGen: Long,
        url: String,
        title: String,
        resumeMs: Long,
        decoderMode: TvDecoderMode,
        reason: String
    ) {
        if (expectedGen != playbackGeneration.get()) return
        cancelPendingReconnect()
        autoReconnectAttempts += 1
        Log.i(TV_PLAYER_TAG, "Auto-reconnecting TV player (attempt $autoReconnectAttempts, mode=$decoderMode) due to $reason")
        isTransitioningMedia = true
        mediaStartEpochMs = System.currentTimeMillis()
        _state.update {
            it.copy(
                isActive = true,
                phase = PlaybackPhase.BUFFERING,
                bufferingPercent = 0f,
                decoderMode = decoderMode,
                errorMessage = null,
                closedByUser = false
            )
        }
        val runnable = Runnable {
            pendingReconnectRunnable = null
            if (userRequestedStop || expectedGen != playbackGeneration.get()) return@Runnable
            val vlc = libVLC ?: return@Runnable
            val player = mediaPlayer ?: return@Runnable
            startMediaInternal(expectedGen, vlc, player, url, resumeMs, decoderMode)
        }
        pendingReconnectRunnable = runnable
        mainHandler.postDelayed(runnable, 700L)
    }

    private fun ensureLayoutAttachedToPlayer(player: MediaPlayer, layout: VLCVideoLayout) {
        if (attachedToPlayerLayout === layout) {
            runCatching { player.updateVideoSurfaces() }
            return
        }
        runCatching {
            if (attachedToPlayerLayout != null) {
                player.detachViews()
            }
            // SurfaceView (useTextureView = false) enables true 10-bit BT.2020 HDR overlay pass-through
            // instead of flattening video into an 8-bit SDR sRGB TextureView.
            player.attachViews(layout, null, true, false)
            attachedToPlayerLayout = layout
            if (player.isPlaying) {
                player.updateVideoSurfaces()
            }
        }.onFailure {
            Log.w(TV_PLAYER_TAG, "Failed attaching TV VLCVideoLayout", it)
        }
    }

    fun attachLayout(layout: VLCVideoLayout) {
        mainHandler.post {
            val player = mediaPlayer
            attachedLayout = layout
            if (player == null) {
                appContextRef?.let { ensureEngineAsync(it) }
                return@post
            }
            ensureLayoutAttachedToPlayer(player, layout)
        }
    }

    fun detachLayout(layout: VLCVideoLayout) {
        mainHandler.post {
            if (attachedLayout !== layout) return@post
            attachedLayout = null
            if (attachedToPlayerLayout === layout) {
                attachedToPlayerLayout = null
                runCatching { mediaPlayer?.detachViews() }
            }
        }
    }

    fun togglePlayPause(): Boolean {
        val player = mediaPlayer ?: return false
        val currentlyPlaying = runCatching { player.isPlaying }.getOrDefault(false)
        setPlaying(!currentlyPlaying)
        return !currentlyPlaying
    }

    fun setPlaying(playing: Boolean) {
        val player = mediaPlayer ?: return
        mainHandler.post {
            runCatching {
                if (playing) {
                    player.play()
                    _state.update { it.copy(phase = PlaybackPhase.PLAYING) }
                } else {
                    player.pause()
                    _state.update { it.copy(phase = PlaybackPhase.PAUSED) }
                }
            }.onFailure {
                Log.w(TV_PLAYER_TAG, "Failed changing play state to $playing", it)
            }
        }
    }

    fun seekTo(positionMs: Long) {
        val player = mediaPlayer ?: return
        val dur = _state.value.durationMs
        val clamped = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
        mainHandler.post {
            runCatching {
                player.time = clamped
                _state.update { it.copy(positionMs = clamped) }
            }.onFailure {
                Log.w(TV_PLAYER_TAG, "Failed seeking to $clamped", it)
            }
        }
    }

    fun seekBy(deltaMs: Long) {
        val base = _state.value.positionMs
        seekTo(base + deltaMs)
    }

    fun setVolume(volumePercent: Int) {
        val clamped = volumePercent.coerceIn(0, 100)
        _state.update { it.copy(volume = clamped) }
        val player = mediaPlayer ?: return
        mainHandler.post {
            runCatching { player.volume = clamped }
        }
    }

    fun selectAudioTrack(trackId: Int) {
        val player = mediaPlayer ?: return
        mainHandler.post {
            runCatching {
                player.setAudioTrack(trackId)
                _state.update { it.copy(selectedAudioTrackId = trackId) }
            }
        }
    }

    fun selectSubtitleTrack(trackId: Int) {
        val player = mediaPlayer ?: return
        mainHandler.post {
            runCatching {
                player.setSpuTrack(trackId)
                _state.update { it.copy(selectedSubtitleTrackId = trackId) }
            }
        }
    }

    fun stop(closedByUser: Boolean = true) {
        val stopGen = playbackGeneration.incrementAndGet()
        cancelPendingReconnect()
        userRequestedStop = closedByUser
        isTransitioningMedia = false
        pendingPlayRequest = null
        pendingResumeMs = 0L
        mainHandler.post {
            if (stopGen != playbackGeneration.get()) return@post
            runCatching { mediaPlayer?.stop() }
            _state.update {
                it.copy(
                    isActive = false,
                    phase = PlaybackPhase.STOPPED,
                    positionMs = 0L,
                    durationMs = 0L,
                    bufferingPercent = 0f,
                    errorMessage = null,
                    closedByUser = closedByUser
                )
            }
        }
    }

    fun release() {
        val releaseGen = playbackGeneration.incrementAndGet()
        cancelPendingReconnect()
        pendingPlayRequest = null
        pendingResumeMs = 0L
        mainHandler.post {
            if (releaseGen != playbackGeneration.get()) return@post
            runCatching {
                mediaPlayer?.setEventListener(null)
                mediaPlayer?.detachViews()
                mediaPlayer?.stop()
                mediaPlayer?.release()
            }
            runCatching { libVLC?.release() }
            mediaPlayer = null
            libVLC = null
            attachedLayout = null
            attachedToPlayerLayout = null
            _state.value = TvPlayerState()
        }
    }

    private fun ensureEngineAsync(appContext: Context) {
        synchronized(initLock) {
            if (isInitializing || (libVLC != null && mediaPlayer != null)) return
            isInitializing = true
        }
        Thread({
            try {
                // LibVLC bundles FFmpeg (libavcodec, libavformat, libswscale).
                val options = arrayListOf(
                    "--network-caching=4000",
                    "--live-caching=4000",
                    "--file-caching=2000",
                    "--http-reconnect",
                    "--clock-jitter=0",
                    "--aout=android_audiotrack",
                    "--avcodec-threads=0",
                    "--avcodec-hw=any",
                    "--freetype-rel-fontsize=18"
                )
                val vlc = LibVLC(appContext, options)
                val player = MediaPlayer(vlc)
                player.setEventListener(eventListener)
                player.volume = _state.value.volume

                synchronized(initLock) {
                    libVLC = vlc
                    mediaPlayer = player
                    isInitializing = false
                }

                mainHandler.post {
                    attachedLayout?.let { layout ->
                        ensureLayoutAttachedToPlayer(player, layout)
                    }
                    val pending = pendingPlayRequest
                    pendingPlayRequest = null
                    if (pending != null && pending.gen == playbackGeneration.get()) {
                        lastHttpReferer = pending.httpReferer
                        lastHttpUserAgent = pending.httpUserAgent
                        lastHttpCookies = pending.httpCookies
                        startMediaInternal(
                            pending.gen,
                            vlc,
                            player,
                            pending.url,
                            pending.startTimeMs,
                            _state.value.decoderMode
                        )
                    }
                }
            } catch (t: Throwable) {
                Log.e(TV_PLAYER_TAG, "Failed initializing TV LibVLC engine", t)
                synchronized(initLock) { isInitializing = false }
                mainHandler.post {
                    _state.update {
                        it.copy(
                            isActive = false,
                            phase = PlaybackPhase.ERROR,
                            errorMessage = t.localizedMessage ?: "Failed to start built-in TV player."
                        )
                    }
                }
            }
        }, "CastBeam-TvVlcInit").apply {
            isDaemon = true
            start()
        }
    }

    private fun startMediaInternal(
        gen: Long,
        vlc: LibVLC,
        player: MediaPlayer,
        streamUrl: String,
        startTimeMs: Long,
        decoderMode: TvDecoderMode
    ) {
        if (gen != playbackGeneration.get()) return
        try {
            pendingResumeMs = startTimeMs.coerceAtLeast(0L)
            activeMediaGeneration = gen
            attachedLayout?.let { layout ->
                ensureLayoutAttachedToPlayer(player, layout)
            }
            val media = Media(vlc, Uri.parse(streamUrl)).apply {
                addOption(":network-caching=4000")
                addOption(":live-caching=4000")
                addOption(":file-caching=2000")
                addOption(":adaptive-livedelay=4000")
                addOption(":adaptive-maxbuffer=30000")
                addOption(":adaptive-logic=nearoptimal")
                addOption(":http-reconnect")
                addOption(":clock-jitter=0")
                addOption(":avcodec-threads=0")
                lastHttpReferer?.let { addOption(":http-referrer=$it") }
                lastHttpUserAgent?.let { addOption(":http-user-agent=$it") }
                lastHttpCookies?.let { addOption(":http-cookies=$it") }
                if (decoderMode == TvDecoderMode.FFMPEG_SW) {
                    // Use LibVLC's bundled FFmpeg (avcodec) software decoder cleanly
                    // as fallback when hardware decoding fails on a stream.
                    setHWDecoderEnabled(false, false)
                    addOption(":avcodec-hw=none")
                    addOption(":avcodec-fast")
                    addOption(":avcodec-skiploopfilter=1")
                } else {
                    // MediaCodec HW pass-through on SurfaceView for smooth SDR & HDR10/HLG BT.2020 output.
                    setHWDecoderEnabled(true, false)
                    addOption(":avcodec-hw=any")
                }
                if (startTimeMs > 2_000L) {
                    addOption(":start-time=${startTimeMs / 1000L}")
                }
            }
            mediaStartEpochMs = System.currentTimeMillis()
            isTransitioningMedia = true
            player.media = media
            media.release()
            player.play()
        } catch (t: Throwable) {
            Log.w(TV_PLAYER_TAG, "Failed starting media $streamUrl", t)
            if (gen == playbackGeneration.get()) {
                _state.update {
                    it.copy(
                        isActive = false,
                        phase = PlaybackPhase.ERROR,
                        errorMessage = t.localizedMessage ?: "Unable to open stream."
                    )
                }
            }
        }
    }

    private fun refreshTracks(player: MediaPlayer) {
        val audio = player.audioTracks?.mapIndexed { idx, track ->
            TrackOption(
                id = track.id,
                name = track.name?.takeIf { it.isNotBlank() } ?: "Audio ${idx + 1}",
                index = idx
            )
        }.orEmpty()
        val subs = player.spuTracks?.mapIndexed { idx, track ->
            TrackOption(
                id = track.id,
                name = track.name?.takeIf { it.isNotBlank() } ?: "Subtitle ${idx + 1}",
                index = idx
            )
        }.orEmpty()
        _state.update {
            it.copy(
                audioTracks = audio,
                selectedAudioTrackId = runCatching { player.audioTrack }.getOrDefault(-1),
                subtitleTracks = subs,
                selectedSubtitleTrackId = runCatching { player.spuTrack }.getOrDefault(-1)
            )
        }
    }
}
