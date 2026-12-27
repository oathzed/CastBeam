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

private const val TV_PLAYER_TAG = "TvPlayerManager"
private const val TV_PREFS_NAME = "castbeam_tv_player"
private const val KEY_DECODER_MODE = "decoder_mode"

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
    val decoderMode: TvDecoderMode = TvDecoderMode.HDR_DIRECT
)

/**
 * Manages the built-in LibVLC/FFmpeg video player inside CastBeam TV Companion so phones
 * can cast directly to the TV app without requiring Kodi.
 */
object TvPlayerManager {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val initLock = Any()

    @Volatile
    private var libVLC: LibVLC? = null

    @Volatile
    private var mediaPlayer: MediaPlayer? = null

    @Volatile
    private var attachedLayout: VLCVideoLayout? = null

    @Volatile
    private var pendingPlayRequest: PendingPlay? = null

    @Volatile
    private var pendingResumeMs: Long = 0L

    @Volatile
    private var isInitializing = false

    @Volatile
    private var appContextRef: Context? = null

    @Volatile
    private var decoderModeLoaded = false

    private val _state = MutableStateFlow(TvPlayerState())
    val state: StateFlow<TvPlayerState> = _state.asStateFlow()

    private data class PendingPlay(
        val url: String,
        val title: String,
        val startTimeMs: Long
    )

    private val eventListener = MediaPlayer.EventListener { event ->
        val player = mediaPlayer ?: return@EventListener
        mainHandler.post {
            when (event.type) {
                MediaPlayer.Event.Opening -> {
                    _state.update {
                        it.copy(
                            isActive = true,
                            phase = PlaybackPhase.OPENING,
                            bufferingPercent = 0f,
                            errorMessage = null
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
                            phase = nextPhase,
                            bufferingPercent = pct
                        )
                    }
                }
                MediaPlayer.Event.Playing -> {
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
                            errorMessage = null
                        )
                    }
                }
                MediaPlayer.Event.Paused -> {
                    _state.update { it.copy(phase = PlaybackPhase.PAUSED) }
                }
                MediaPlayer.Event.Stopped -> {
                    _state.update { current ->
                        if (current.phase == PlaybackPhase.ERROR) {
                            current
                        } else {
                            current.copy(
                                isActive = false,
                                phase = PlaybackPhase.STOPPED,
                                positionMs = 0L,
                                bufferingPercent = 0f
                            )
                        }
                    }
                }
                MediaPlayer.Event.EndReached -> {
                    _state.update {
                        it.copy(
                            isActive = false,
                            phase = PlaybackPhase.ENDED,
                            bufferingPercent = 0f
                        )
                    }
                }
                MediaPlayer.Event.EncounteredError -> {
                    Log.w(TV_PLAYER_TAG, "LibVLC reported playback error for ${_state.value.url}")
                    _state.update {
                        it.copy(
                            isActive = false,
                            phase = PlaybackPhase.ERROR,
                            errorMessage = "CastBeam TV could not play this stream. Try toggling HDR/FFmpeg or switch to Kodi."
                        )
                    }
                }
                MediaPlayer.Event.TimeChanged -> {
                    val pos = event.timeChanged.coerceAtLeast(0L)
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

    private fun ensureDecoderModeLoaded(appContext: Context) {
        if (decoderModeLoaded) return
        decoderModeLoaded = true
        val saved = appContext.getSharedPreferences(TV_PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_DECODER_MODE, null)
        val resolved = saved?.let { runCatching { TvDecoderMode.valueOf(it) }.getOrNull() }
            ?: defaultDecoderMode(appContext)
        _state.update { it.copy(decoderMode = resolved) }
    }

    @Suppress("DEPRECATION")
    private fun defaultDecoderMode(appContext: Context): TvDecoderMode {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val dm = appContext.getSystemService(android.hardware.display.DisplayManager::class.java)
            val isHdr = dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.isHdr ?: false
            return if (isHdr) TvDecoderMode.HDR_DIRECT else TvDecoderMode.FFMPEG_SW
        }
        return TvDecoderMode.HDR_DIRECT
    }

    fun toggleDecoderMode() {
        val current = _state.value
        val next = if (current.decoderMode == TvDecoderMode.HDR_DIRECT) {
            TvDecoderMode.FFMPEG_SW
        } else {
            TvDecoderMode.HDR_DIRECT
        }
        _state.update { it.copy(decoderMode = next) }
        appContextRef?.let { ctx ->
            ctx.getSharedPreferences(TV_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_DECODER_MODE, next.name)
                .apply()
            val url = current.url
            if (!url.isNullOrBlank()) {
                val resumeMs = current.positionMs
                mainHandler.post {
                    val vlc = libVLC
                    val player = mediaPlayer
                    if (vlc != null && player != null) {
                        startMediaInternal(vlc, player, url, resumeMs, next)
                    } else {
                        pendingPlayRequest = PendingPlay(url, current.title, resumeMs)
                        ensureEngineAsync(ctx)
                    }
                }
            }
        }
    }

    fun play(
        context: Context,
        streamUrl: String,
        title: String,
        startTimeMs: Long = 0L
    ) {
        val cleanedUrl = streamUrl.trim()
        if (cleanedUrl.isEmpty()) {
            _state.update {
                it.copy(
                    isActive = false,
                    phase = PlaybackPhase.ERROR,
                    errorMessage = "Empty stream URL."
                )
            }
            return
        }
        val appContext = context.applicationContext
        appContextRef = appContext
        ensureDecoderModeLoaded(appContext)
        val displayTitle = title.trim().ifBlank { "Cast Stream" }
        val mode = _state.value.decoderMode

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
                selectedSubtitleTrackId = -1
            )
        }

        val player = mediaPlayer
        val vlc = libVLC
        if (player != null && vlc != null) {
            mainHandler.post { startMediaInternal(vlc, player, cleanedUrl, startTimeMs, mode) }
        } else {
            pendingPlayRequest = PendingPlay(cleanedUrl, displayTitle, startTimeMs)
            ensureEngineAsync(appContext)
        }
    }

    fun retry() {
        val current = _state.value
        val url = current.url ?: return
        val ctx = appContextRef ?: return
        play(ctx, url, current.title, current.positionMs)
    }

    fun attachLayout(layout: VLCVideoLayout) {
        mainHandler.post {
            val player = mediaPlayer
            attachedLayout = layout
            if (player == null) {
                appContextRef?.let { ensureEngineAsync(it) }
                return@post
            }
            runCatching {
                player.detachViews()
                // SurfaceView (useTextureView = false) enables true 10-bit BT.2020 HDR overlay pass-through
                // instead of flattening video into an 8-bit SDR sRGB TextureView.
                player.attachViews(layout, null, true, false)
                if (player.isPlaying) {
                    player.updateVideoSurfaces()
                }
            }.onFailure {
                Log.w(TV_PLAYER_TAG, "Failed attaching TV VLCVideoLayout", it)
            }
        }
    }

    fun detachLayout(layout: VLCVideoLayout) {
        mainHandler.post {
            if (attachedLayout !== layout) return@post
            attachedLayout = null
            runCatching { mediaPlayer?.detachViews() }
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

    fun stop() {
        pendingPlayRequest = null
        pendingResumeMs = 0L
        mainHandler.post {
            runCatching { mediaPlayer?.stop() }
            _state.update {
                it.copy(
                    isActive = false,
                    phase = PlaybackPhase.STOPPED,
                    positionMs = 0L,
                    durationMs = 0L,
                    bufferingPercent = 0f,
                    errorMessage = null
                )
            }
        }
    }

    fun release() {
        pendingPlayRequest = null
        pendingResumeMs = 0L
        mainHandler.post {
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
                    "--no-drop-late-frames",
                    "--no-skip-frames",
                    "--network-caching=1500",
                    "--http-reconnect",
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
                        runCatching { player.attachViews(layout, null, true, false) }
                    }
                    val pending = pendingPlayRequest
                    pendingPlayRequest = null
                    if (pending != null) {
                        startMediaInternal(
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
        vlc: LibVLC,
        player: MediaPlayer,
        streamUrl: String,
        startTimeMs: Long,
        decoderMode: TvDecoderMode
    ) {
        try {
            pendingResumeMs = startTimeMs.coerceAtLeast(0L)
            attachedLayout?.let { layout ->
                runCatching {
                    player.detachViews()
                    // Always use SurfaceView (useTextureView = false) for accurate HDR/BT.2020 color output.
                    player.attachViews(layout, null, true, false)
                }
            }
            val media = Media(vlc, Uri.parse(streamUrl)).apply {
                addOption(":network-caching=1500")
                addOption(":http-reconnect")
                addOption(":avcodec-threads=0")
                if (decoderMode == TvDecoderMode.FFMPEG_SW) {
                    // Force LibVLC's bundled FFmpeg (avcodec) software decode so HDR streams
                    // are tone-mapped cleanly on SDR displays or buggy HW MediaCodec drivers.
                    setHWDecoderEnabled(false, true)
                    addOption(":codec=avcodec,all")
                    addOption(":avcodec-hw=none")
                    addOption(":avcodec-skiploopfilter=0")
                } else {
                    // MediaCodec HW pass-through on SurfaceView for zero-copy HDR10/HLG BT.2020 output.
                    setHWDecoderEnabled(true, false)
                    addOption(":avcodec-hw=any")
                }
                if (startTimeMs > 2_000L) {
                    addOption(":start-time=${startTimeMs / 1000L}")
                }
            }
            player.media = media
            media.release()
            player.play()
        } catch (t: Throwable) {
            Log.w(TV_PLAYER_TAG, "Failed starting media $streamUrl", t)
            _state.update {
                it.copy(
                    isActive = false,
                    phase = PlaybackPhase.ERROR,
                    errorMessage = t.localizedMessage ?: "Unable to open stream."
                )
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
