package com.example.tv

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.ui.theme.AppIcons
import com.example.ui.theme.CastBeamTheme
import com.example.vlc.PlaybackPhase
import com.example.vlc.ThemeMode
import com.example.vlc.TrackOption
import kotlinx.coroutines.delay
import org.videolan.libvlc.util.VLCVideoLayout
import java.util.Locale

private const val OSD_AUTO_HIDE_MS = 4_500L
private const val TV_SEEK_STEP_BACK_MS = -10_000L
private const val TV_SEEK_STEP_FORWARD_MS = 30_000L

/**
 * Fullscreen Leanback video player activity for CastBeam TV Companion.
 * Supports D-pad / Shield TV remote keys and phone-driven HTTP playback control.
 */
class TvPlayerActivity : ComponentActivity() {

    private var osdVisibleState = mutableStateOf(true)
    private var osdInteractionTick = mutableLongStateOf(0L)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        handlePlayIntent(intent)

        setContent {
            CastBeamTheme(themeMode = ThemeMode.DARK) {
                val playerState by TvPlayerManager.state.collectAsStateWithLifecycle()
                val osdVisible by osdVisibleState
                val interactionTick by osdInteractionTick

                // Keep OSD visible while paused, opening, buffering, stopped, ended, or errored.
                LaunchedEffect(playerState.phase, osdVisible, interactionTick) {
                    if (osdVisible && playerState.phase == PlaybackPhase.PLAYING) {
                        delay(OSD_AUTO_HIDE_MS)
                        osdVisibleState.value = false
                    }
                }

                // Close cleanly back to the companion screen when playback stops or finishes.
                LaunchedEffect(playerState.phase) {
                    if (playerState.phase == PlaybackPhase.STOPPED || playerState.phase == PlaybackPhase.ENDED) {
                        delay(350L)
                        if (TvPlayerManager.state.value.phase == PlaybackPhase.STOPPED ||
                            TvPlayerManager.state.value.phase == PlaybackPhase.ENDED
                        ) {
                            finish()
                        }
                    }
                }

                TvPlayerScreen(
                    state = playerState,
                    osdVisible = osdVisible || playerState.phase != PlaybackPhase.PLAYING,
                    onRevealOsd = { bumpOsd() },
                    onTogglePlayPause = {
                        bumpOsd()
                        TvPlayerManager.togglePlayPause()
                    },
                    onSeekTo = { target ->
                        bumpOsd()
                        TvPlayerManager.seekTo(target)
                    },
                    onSeekBy = { delta ->
                        bumpOsd()
                        TvPlayerManager.seekBy(delta)
                    },
                    onSelectAudio = { id ->
                        bumpOsd()
                        TvPlayerManager.selectAudioTrack(id)
                    },
                    onSelectSubtitle = { id ->
                        bumpOsd()
                        TvPlayerManager.selectSubtitleTrack(id)
                    },
                    onRetry = {
                        bumpOsd()
                        TvPlayerManager.retry()
                    },
                    onStopAndClose = {
                        TvPlayerManager.stop()
                        finish()
                    }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePlayIntent(intent)
        bumpOsd()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val state = TvPlayerManager.state.value
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                bumpOsd()
                TvPlayerManager.togglePlayPause()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                bumpOsd()
                TvPlayerManager.setPlaying(true)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                bumpOsd()
                TvPlayerManager.setPlaying(false)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_STOP -> {
                TvPlayerManager.stop()
                finish()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                bumpOsd()
                TvPlayerManager.seekBy(TV_SEEK_STEP_BACK_MS)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                bumpOsd()
                TvPlayerManager.seekBy(TV_SEEK_STEP_FORWARD_MS)
                return true
            }
            KeyEvent.KEYCODE_SPACE -> {
                bumpOsd()
                TvPlayerManager.togglePlayPause()
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (!osdVisibleState.value && state.isSeekable) {
                    bumpOsd()
                    TvPlayerManager.seekBy(TV_SEEK_STEP_BACK_MS)
                    return true
                }
                bumpOsd()
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (!osdVisibleState.value && state.isSeekable) {
                    bumpOsd()
                    TvPlayerManager.seekBy(TV_SEEK_STEP_FORWARD_MS)
                    return true
                }
                bumpOsd()
            }
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                bumpOsd()
            }
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER -> {
                if (!osdVisibleState.value && state.phase == PlaybackPhase.PLAYING) {
                    bumpOsd()
                    TvPlayerManager.togglePlayPause()
                    return true
                }
                bumpOsd()
            }
            KeyEvent.KEYCODE_BACK -> {
                if (osdVisibleState.value && state.phase == PlaybackPhase.PLAYING) {
                    osdVisibleState.value = false
                    return true
                }
                TvPlayerManager.stop()
                finish()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun handlePlayIntent(intent: Intent?) {
        val url = intent?.getStringExtra(EXTRA_STREAM_URL)?.takeIf { it.isNotBlank() } ?: return
        val title = intent.getStringExtra(EXTRA_STREAM_TITLE).orEmpty()
        val startMs = intent.getLongExtra(EXTRA_START_TIME_MS, 0L)
        TvPlayerManager.play(applicationContext, url, title, startMs)
        bumpOsd()
    }

    private fun bumpOsd() {
        osdVisibleState.value = true
        osdInteractionTick.longValue = System.currentTimeMillis()
    }

    private fun hideSystemBars() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    companion object {
        const val EXTRA_STREAM_URL = "extra_stream_url"
        const val EXTRA_STREAM_TITLE = "extra_stream_title"
        const val EXTRA_START_TIME_MS = "extra_start_time_ms"

        fun createIntent(
            context: Context,
            streamUrl: String,
            title: String,
            startTimeMs: Long = 0L
        ): Intent = Intent(context, TvPlayerActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            putExtra(EXTRA_STREAM_URL, streamUrl)
            putExtra(EXTRA_STREAM_TITLE, title)
            putExtra(EXTRA_START_TIME_MS, startTimeMs)
        }
    }
}

@Composable
private fun TvPlayerScreen(
    state: TvPlayerState,
    osdVisible: Boolean,
    onRevealOsd: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onSeekBy: (Long) -> Unit,
    onSelectAudio: (Int) -> Unit,
    onSelectSubtitle: (Int) -> Unit,
    onRetry: () -> Unit,
    onStopAndClose: () -> Unit
) {
    var showAudioDialog by remember { mutableStateOf(false) }
    var showSubtitleDialog by remember { mutableStateOf(false) }
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubValue by remember { mutableLongStateOf(0L) }

    val videoLayout = remember { mutableStateOf<VLCVideoLayout?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            videoLayout.value?.let { TvPlayerManager.detachLayout(it) }
        }
    }

    val scrimTop = MaterialTheme.colorScheme.scrim
    val scrimBottom = MaterialTheme.colorScheme.scrim

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(onClick = onRevealOsd)
            .testTag("tv_player_root")
    ) {
        AndroidView(
            factory = { ctx ->
                VLCVideoLayout(ctx).also { layout ->
                    videoLayout.value = layout
                    TvPlayerManager.attachLayout(layout)
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // Buffering / opening indicator
        if (state.phase == PlaybackPhase.OPENING || state.phase == PlaybackPhase.BUFFERING) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.85f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                modifier = Modifier.align(Alignment.Center)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(28.dp),
                        strokeWidth = 3.dp
                    )
                    Text(
                        text = if (state.phase == PlaybackPhase.BUFFERING && state.bufferingPercent > 0f) {
                            stringResource(R.string.tv_player_buffering_pct, state.bufferingPercent.toInt())
                        } else {
                            stringResource(R.string.tv_player_loading)
                        },
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }

        // Error state
        if (state.phase == PlaybackPhase.ERROR) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.94f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                modifier = Modifier
                    .align(Alignment.Center)
                    .widthIn(max = 520.dp)
                    .padding(32.dp)
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        painter = painterResource(AppIcons.WarningAmber),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(36.dp)
                    )
                    Text(
                        text = state.errorMessage ?: stringResource(R.string.tv_player_error_generic),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(
                            onClick = onRetry,
                            modifier = Modifier.testTag("tv_player_retry_button")
                        ) {
                            Text(stringResource(R.string.tv_player_retry))
                        }
                        OutlinedButton(
                            onClick = onStopAndClose,
                            modifier = Modifier.testTag("tv_player_error_close_button")
                        ) {
                            Text(stringResource(R.string.tv_player_close))
                        }
                    }
                }
            }
        }

        // Top & bottom TV OSD overlay
        AnimatedVisibility(
            visible = osdVisible && state.phase != PlaybackPhase.ERROR,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                // Top scrim + header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(scrimTop.copy(alpha = 0.85f), Color.Transparent)
                            )
                        )
                        .padding(horizontal = 32.dp, vertical = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                painter = painterResource(AppIcons.Tv),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = stringResource(R.string.tv_player_badge),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                    Text(
                        text = state.title.ifBlank { stringResource(R.string.tv_player_default_title) },
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (state.isLive) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.error
                        ) {
                            Text(
                                text = stringResource(R.string.tv_player_live_badge),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onError,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }
                    IconButton(
                        onClick = onStopAndClose,
                        modifier = Modifier.testTag("tv_player_close_button")
                    ) {
                        Icon(
                            painter = painterResource(AppIcons.Close),
                            contentDescription = stringResource(R.string.tv_player_close),
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                // Bottom scrim + seekbar + transport controls
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Transparent, scrimBottom.copy(alpha = 0.90f))
                            )
                        )
                        .padding(horizontal = 32.dp, vertical = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val displayPos = if (isScrubbing) scrubValue else state.positionMs
                    val duration = state.durationMs
                    if (duration > 0L) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = formatDurationMs(displayPos),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Slider(
                                value = displayPos.coerceIn(0L, duration).toFloat(),
                                valueRange = 0f..duration.toFloat(),
                                onValueChange = {
                                    isScrubbing = true
                                    scrubValue = it.toLong()
                                    onRevealOsd()
                                },
                                onValueChangeFinished = {
                                    val target = scrubValue
                                    isScrubbing = false
                                    onSeekTo(target)
                                },
                                enabled = state.isSeekable,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("tv_player_seek_slider")
                            )
                            Text(
                                text = formatDurationMs(duration),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            FilledTonalIconButton(
                                onClick = { onSeekBy(TV_SEEK_STEP_BACK_MS) },
                                enabled = state.isSeekable,
                                modifier = Modifier.testTag("tv_player_rewind_button")
                            ) {
                                Icon(
                                    painter = painterResource(AppIcons.Replay10),
                                    contentDescription = stringResource(R.string.tv_player_rewind)
                                )
                            }

                            Button(
                                onClick = onTogglePlayPause,
                                shape = CircleShape,
                                modifier = Modifier
                                    .height(52.dp)
                                    .testTag("tv_player_play_pause_button")
                            ) {
                                Icon(
                                    painter = painterResource(
                                        if (state.phase == PlaybackPhase.PLAYING) {
                                            AppIcons.Pause
                                        } else {
                                            AppIcons.PlayArrow
                                        }
                                    ),
                                    contentDescription = null,
                                    modifier = Modifier.size(24.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    stringResource(
                                        if (state.phase == PlaybackPhase.PLAYING) {
                                            R.string.tv_player_pause
                                        } else {
                                            R.string.tv_player_play
                                        }
                                    )
                                )
                            }

                            FilledTonalIconButton(
                                onClick = { onSeekBy(TV_SEEK_STEP_FORWARD_MS) },
                                enabled = state.isSeekable,
                                modifier = Modifier.testTag("tv_player_forward_button")
                            ) {
                                Icon(
                                    painter = painterResource(AppIcons.Forward30),
                                    contentDescription = stringResource(R.string.tv_player_forward)
                                )
                            }

                            OutlinedButton(
                                onClick = onStopAndClose,
                                modifier = Modifier.testTag("tv_player_stop_button")
                            ) {
                                Icon(
                                    painter = painterResource(AppIcons.Stop),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.tv_player_stop))
                            }
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            if (state.audioTracks.isNotEmpty()) {
                                OutlinedButton(
                                    onClick = { showAudioDialog = true },
                                    modifier = Modifier.testTag("tv_player_audio_button")
                                ) {
                                    Icon(
                                        painter = painterResource(AppIcons.Audiotrack),
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(stringResource(R.string.tv_player_audio))
                                }
                            }
                            if (state.subtitleTracks.isNotEmpty()) {
                                OutlinedButton(
                                    onClick = { showSubtitleDialog = true },
                                    modifier = Modifier.testTag("tv_player_subtitles_button")
                                ) {
                                    Icon(
                                        painter = painterResource(AppIcons.Subtitles),
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(stringResource(R.string.tv_player_subtitles))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAudioDialog) {
        TrackPickerDialog(
            title = stringResource(R.string.tv_player_audio),
            tracks = state.audioTracks,
            selectedId = state.selectedAudioTrackId,
            onSelect = { id ->
                onSelectAudio(id)
                showAudioDialog = false
            },
            onDismiss = { showAudioDialog = false }
        )
    }

    if (showSubtitleDialog) {
        TrackPickerDialog(
            title = stringResource(R.string.tv_player_subtitles),
            tracks = state.subtitleTracks,
            selectedId = state.selectedSubtitleTrackId,
            onSelect = { id ->
                onSelectSubtitle(id)
                showSubtitleDialog = false
            },
            onDismiss = { showSubtitleDialog = false }
        )
    }
}

@Composable
private fun TrackPickerDialog(
    title: String,
    tracks: List<TrackOption>,
    selectedId: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.widthIn(max = 420.dp)
            ) {
                items(tracks, key = { it.id }) { track ->
                    val selected = track.id == selectedId
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .focusable()
                            .clickable { onSelect(track.id) }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                painter = painterResource(
                                    if (selected) AppIcons.CheckCircle else AppIcons.RadioButtonUnchecked
                                ),
                                contentDescription = null,
                                tint = if (selected) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = track.name,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (selected) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.tv_player_close))
            }
        }
    )
}

private fun formatDurationMs(ms: Long): String {
    val totalSeconds = (ms.coerceAtLeast(0L)) / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}
