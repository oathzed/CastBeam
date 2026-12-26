package com.example.vlc

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.abs

private const val TAG = "CastPlaybackService"

/**
 * Foreground mediaPlayback service backed by a platform [MediaSession] and
 * [Notification.MediaStyle] so Android 11–17 displays the modern System Media
 * Controls card (artwork, seek scrubber, -10s, play/pause, +30s, lock-screen
 * controls) while keeping LibVLC casting alive in the background.
 */
class CastPlaybackService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observeJob: Job? = null
    private var mediaSession: MediaSession? = null
    private var artworkBitmap: Bitmap? = null
    private var isInForeground = false
    private var lastSyncedPositionMs = -1L

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        artworkBitmap = createBrandArtworkBitmap()
        initMediaSession()
        observeEngineState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val engine = CastEngineHolder.get(this)
        when (intent?.action) {
            ACTION_TOGGLE_PLAY_PAUSE -> {
                engine.togglePlayPause()
                updateNotificationAndSession(engine.snapshot.value)
            }

            ACTION_REWIND -> {
                engine.seekBy(-10_000L)
                updateNotificationAndSession(engine.snapshot.value)
            }

            ACTION_FAST_FORWARD -> {
                engine.seekBy(30_000L)
                updateNotificationAndSession(engine.snapshot.value)
            }

            ACTION_STOP -> {
                engine.stopPlayback()
                stopServiceCleanly()
                return START_NOT_STICKY
            }

            else -> {
                val snapshot = engine.snapshot.value
                if (isActivePhase(snapshot.phase)) {
                    promoteOrUpdateForeground(snapshot)
                } else {
                    // Promote briefly when started via startForegroundService so Android
                    // never throws ForegroundServiceDidNotStartInTimeException, then stop cleanly.
                    promoteOrUpdateForeground(snapshot)
                    stopServiceCleanly()
                    return START_NOT_STICKY
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        observeJob?.cancel()
        serviceScope.cancel()
        try {
            mediaSession?.isActive = false
            mediaSession?.release()
        } catch (_: Throwable) {
        }
        mediaSession = null
        artworkBitmap?.recycle()
        artworkBitmap = null
        isInForeground = false
        super.onDestroy()
    }

    private fun initMediaSession() {
        try {
            mediaSession = MediaSession(this, "CastBeamMediaSession").apply {
                setCallback(object : MediaSession.Callback() {
                    override fun onPlay() {
                        CastEngineHolder.get(this@CastPlaybackService).resumePlayback()
                    }

                    override fun onPause() {
                        CastEngineHolder.get(this@CastPlaybackService).pausePlayback()
                    }

                    override fun onStop() {
                        CastEngineHolder.get(this@CastPlaybackService).stopPlayback()
                        stopServiceCleanly()
                    }

                    override fun onRewind() {
                        CastEngineHolder.get(this@CastPlaybackService).seekBy(-10_000L)
                    }

                    override fun onFastForward() {
                        CastEngineHolder.get(this@CastPlaybackService).seekBy(30_000L)
                    }

                    override fun onSeekTo(pos: Long) {
                        CastEngineHolder.get(this@CastPlaybackService).seekTo(pos)
                    }
                })
                isActive = true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to create MediaSession", t)
        }
    }

    private fun observeEngineState() {
        val engine = CastEngineHolder.get(this)
        observeJob?.cancel()
        observeJob = serviceScope.launch {
            engine.snapshot
                .map { s ->
                    // Quantize position updates to avoid spamming notify() every second;
                    // seek jumps (> 2.5s) and phase/title/device changes trigger immediate refresh.
                    val bucket = if (lastSyncedPositionMs >= 0L && abs(s.positionMs - lastSyncedPositionMs) > 2_500L) {
                        s.positionMs / 1_000L
                    } else {
                        -1L
                    }
                    NotificationStateKey(
                        phase = s.phase,
                        title = s.currentTitle.orEmpty(),
                        deviceName = s.selectedRenderer?.displayName.orEmpty(),
                        durationMs = s.durationMs,
                        isLive = s.isLiveStream,
                        isSeekable = s.isSeekable,
                        seekBucket = bucket
                    )
                }
                .distinctUntilChanged()
                .collect {
                    val snapshot = engine.snapshot.value
                    if (isActivePhase(snapshot.phase)) {
                        promoteOrUpdateForeground(snapshot)
                    } else if (isInForeground) {
                        stopServiceCleanly()
                    }
                }
        }
    }

    private fun promoteOrUpdateForeground(snapshot: CastEngineSnapshot) {
        updateMediaSession(snapshot)
        lastSyncedPositionMs = snapshot.positionMs
        val notification = buildMediaNotification(snapshot)
        try {
            if (!isInForeground) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceCompat.startForeground(
                        this,
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                isInForeground = true
            } else {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to enter foreground mediaPlayback service", t)
        }
    }

    private fun updateNotificationAndSession(snapshot: CastEngineSnapshot) {
        if (!isActivePhase(snapshot.phase)) return
        if (!isInForeground) {
            promoteOrUpdateForeground(snapshot)
            return
        }
        updateMediaSession(snapshot)
        lastSyncedPositionMs = snapshot.positionMs
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.notify(NOTIFICATION_ID, buildMediaNotification(snapshot))
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to update media notification", t)
        }
    }

    private fun updateMediaSession(snapshot: CastEngineSnapshot) {
        val session = mediaSession ?: return
        try {
            val title = snapshot.currentTitle?.takeIf { it.isNotBlank() } ?: getString(R.string.app_name)
            val targetLabel = snapshot.selectedRenderer?.displayName
                ?.let { getString(R.string.notif_casting_to, it) }
                ?: getString(R.string.notif_local_playback)

            val metaBuilder = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, targetLabel)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, targetLabel)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, getString(R.string.app_name))
                .putLong(
                    MediaMetadata.METADATA_KEY_DURATION,
                    if (snapshot.isLiveStream || snapshot.durationMs <= 0L) -1L else snapshot.durationMs
                )
            artworkBitmap?.takeUnless { it.isRecycled }?.let { art ->
                metaBuilder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
                metaBuilder.putBitmap(MediaMetadata.METADATA_KEY_ART, art)
            }
            session.setMetadata(metaBuilder.build())

            val pbState = when (snapshot.phase) {
                PlaybackPhase.PLAYING -> PlaybackState.STATE_PLAYING
                PlaybackPhase.PAUSED -> PlaybackState.STATE_PAUSED
                PlaybackPhase.OPENING, PlaybackPhase.BUFFERING -> PlaybackState.STATE_BUFFERING
                PlaybackPhase.STOPPED -> PlaybackState.STATE_STOPPED
                PlaybackPhase.ERROR -> PlaybackState.STATE_ERROR
                else -> PlaybackState.STATE_NONE
            }
            val canSeek = !snapshot.isLiveStream && (snapshot.isSeekable || snapshot.durationMs > 0L)
            val actions = PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_STOP or
                (if (canSeek) {
                    PlaybackState.ACTION_SEEK_TO or
                        PlaybackState.ACTION_REWIND or
                        PlaybackState.ACTION_FAST_FORWARD
                } else {
                    0L
                })

            val playbackSpeed = if (snapshot.phase == PlaybackPhase.PLAYING) 1f else 0f
            val state = PlaybackState.Builder()
                .setActions(actions)
                .setState(
                    pbState,
                    snapshot.positionMs.coerceAtLeast(0L),
                    playbackSpeed,
                    SystemClock.elapsedRealtime()
                )
                .build()
            session.setPlaybackState(state)
            session.isActive = isActivePhase(snapshot.phase)
        } catch (_: Throwable) {
        }
    }

    private fun buildMediaNotification(snapshot: CastEngineSnapshot): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val rewindPendingIntent = servicePendingIntent(ACTION_REWIND, 11)
        val togglePendingIntent = servicePendingIntent(ACTION_TOGGLE_PLAY_PAUSE, 12)
        val forwardPendingIntent = servicePendingIntent(ACTION_FAST_FORWARD, 13)
        val stopPendingIntent = servicePendingIntent(ACTION_STOP, 14)

        val title = snapshot.currentTitle?.takeIf { it.isNotBlank() } ?: getString(R.string.app_name)
        val targetLabel = snapshot.selectedRenderer?.displayName
            ?.let { getString(R.string.notif_casting_to, it) }
            ?: getString(R.string.notif_local_playback)
        val phaseLabel = when (snapshot.phase) {
            PlaybackPhase.OPENING -> getString(R.string.status_opening)
            PlaybackPhase.BUFFERING -> getString(R.string.status_buffering)
            PlaybackPhase.PLAYING -> getString(R.string.status_playing)
            PlaybackPhase.PAUSED -> getString(R.string.status_paused)
            else -> targetLabel
        }
        val subtitle = "$targetLabel · $phaseLabel"

        val isPlayingOrLoading = snapshot.phase == PlaybackPhase.PLAYING ||
            snapshot.phase == PlaybackPhase.OPENING ||
            snapshot.phase == PlaybackPhase.BUFFERING

        val toggleIconRes = if (isPlayingOrLoading) R.drawable.ic_notif_pause else R.drawable.ic_notif_play
        val toggleLabel = getString(if (isPlayingOrLoading) R.string.cd_pause else R.string.cd_play)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val mediaStyle = Notification.MediaStyle()
            .setShowActionsInCompactView(0, 1, 2)
        mediaSession?.sessionToken?.let { mediaStyle.setMediaSession(it) }

        builder
            .setSmallIcon(R.drawable.ic_notif_cast)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setSubText(getString(R.string.app_name))
            .setContentIntent(contentPendingIntent)
            .setDeleteIntent(stopPendingIntent)
            .setOngoing(isPlayingOrLoading)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setColor(Color.parseColor("#8B9CFF"))
            .setStyle(mediaStyle)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_notif_replay_10),
                    getString(R.string.cd_seek_back),
                    rewindPendingIntent
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, toggleIconRes),
                    toggleLabel,
                    togglePendingIntent
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_notif_forward_30),
                    getString(R.string.cd_seek_forward),
                    forwardPendingIntent
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_notif_stop),
                    getString(R.string.notif_action_stop),
                    stopPendingIntent
                ).build()
            )

        artworkBitmap?.takeUnless { it.isRecycled }?.let { builder.setLargeIcon(it) }
        return builder.build()
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, CastPlaybackService::class.java).apply {
            this.action = action
        }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * Generates a sleek Midnight Obsidian + Electric Iris + Orchid artwork card
     * so Android 13–17 System Media Controls theme the player card cleanly.
     */
    private fun createBrandArtworkBitmap(): Bitmap? {
        return runCatching {
            val size = 256
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    0f, 0f, size.toFloat(), size.toFloat(),
                    Color.parseColor("#0B0F1A"),
                    Color.parseColor("#1D1940"),
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), bgPaint)

            val glow1 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    size * 0.25f, size * 0.22f, size * 0.7f,
                    Color.parseColor("#708B9CFF"),
                    Color.TRANSPARENT,
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), glow1)

            val glow2 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    size * 0.80f, size * 0.82f, size * 0.7f,
                    Color.parseColor("#66C084FC"),
                    Color.TRANSPARENT,
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), glow2)

            val drawable = ContextCompat.getDrawable(this, R.drawable.ic_notif_cast)
            if (drawable != null) {
                val iconSize = (size * 0.42f).toInt()
                val left = (size - iconSize) / 2
                val top = (size - iconSize) / 2
                drawable.setBounds(left, top, left + iconSize, top + iconSize)
                drawable.setTint(Color.parseColor("#F3F5FC"))
                drawable.draw(canvas)
            }
            bmp
        }.getOrNull()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun stopServiceCleanly() {
        try {
            mediaSession?.isActive = false
        } catch (_: Throwable) {
        }
        if (isInForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            isInForeground = false
        }
        stopSelf()
    }

    private fun isActivePhase(phase: PlaybackPhase): Boolean =
        phase == PlaybackPhase.OPENING ||
            phase == PlaybackPhase.BUFFERING ||
            phase == PlaybackPhase.PLAYING ||
            phase == PlaybackPhase.PAUSED

    private data class NotificationStateKey(
        val phase: PlaybackPhase,
        val title: String,
        val deviceName: String,
        val durationMs: Long,
        val isLive: Boolean,
        val isSeekable: Boolean,
        val seekBucket: Long
    )

    companion object {
        const val CHANNEL_ID = "castbeam_playback"
        const val NOTIFICATION_ID = 4109
        const val ACTION_START = "com.example.action.CAST_START"
        const val ACTION_TOGGLE_PLAY_PAUSE = "com.example.action.CAST_TOGGLE_PLAY_PAUSE"
        const val ACTION_REWIND = "com.example.action.CAST_REWIND"
        const val ACTION_FAST_FORWARD = "com.example.action.CAST_FAST_FORWARD"
        const val ACTION_STOP = "com.example.action.CAST_STOP"

        fun startOrUpdate(context: Context) {
            val intent = Intent(context, CastPlaybackService::class.java).apply {
                action = ACTION_START
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (t: Throwable) {
                Log.w(TAG, "startForegroundService rejected", t)
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, CastPlaybackService::class.java))
            } catch (_: Throwable) {
            }
        }
    }
}
