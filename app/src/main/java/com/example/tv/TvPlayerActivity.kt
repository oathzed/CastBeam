package com.example.tv

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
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

private const val OSD_AUTO_HIDE_MS = 5_500L
private const val TV_SEEK_STEP_BACK_MS = -10_000L
private const val TV_SEEK_STEP_FORWARD_MS = 30_000L
private const val TV_SCRUB_STEP_MS = 10_000L

/**
 * Fullscreen Leanback video player activity for CastBeam TV Companion.
 * Uses native SurfaceView for HDR10/HLG BT.2020 pass-through, supports FFmpeg (avcodec)
 * software tone-mapping toggle, and provides full D-pad / Shield TV remote focus navigation.
 */
class TvPlayerActivity : ComponentActivity() {

    private var osdVisibleState = mutableStateOf(true)
    private var osdInteractionTick = mutableLongStateOf(0L)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setBackgroundDrawableResource(android.R.color.black)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            window.colorMode = ActivityInfo.COLOR_MODE_HDR
        }
        hideSystemBars()

        handlePlayIntent(intent)

        setContent {
            CastBeamTheme(themeMode = ThemeMode.DARK) {
                val playerState by TvPlayerManager.state.collectAsStateWithLifecycle()
                val osdVisible by osdVisibleState
                val interactionTick by osdInteractionTick
                val effectiveOsdVisible = osdVisible || playerState.phase != PlaybackPhase.PLAYING

                LaunchedEffect(playerState.phase, effectiveOsdVisible, interactionTick) {
                    if (effectiveOsdVisible && playerState.phase == PlaybackPhase.PLAYING) {
                        delay(OSD_AUTO_HIDE_MS)
                        osdVisibleState.value = false
                    }
                }

                LaunchedEffect(playerState.phase, playerState.closedByUser, playerState.url) {
                    if (playerState.phase == PlaybackPhase.STOPPED && playerState.closedByUser && !playerState.isActive) {
                        val stoppedUrl = playerState.url
                        delay(200L)
                        val latest = TvPlayerManager.state.value
                        if (latest.phase == PlaybackPhase.STOPPED &&
                            latest.closedByUser &&
                            !latest.isActive &&
                            latest.url == stoppedUrl
                        ) {
                            finish()
                        }
                    }
                }

                TvPlayerScreen(
                    state = playerState,
                    osdVisible = effectiveOsdVisible,
                    onInteraction = { bumpOsd() },
                    onTogglePlayPause = {
                        bumpOsd()
                        TvPlayerManager.togglePlayPause()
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
                        TvPlayerManager.stop(closedByUser = true)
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
        val osdShown = osdVisibleState.value || state.phase != PlaybackPhase.PLAYING

        // Always handle dedicated hardware media keys regardless of OSD state.
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_SPACE -> {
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
                TvPlayerManager.stop(closedByUser = true)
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
            KeyEvent.KEYCODE_BACK -> {
                if (osdVisibleState.value && state.phase == PlaybackPhase.PLAYING) {
                    osdVisibleState.value = false
                    return true
                }
                TvPlayerManager.stop(closedByUser = true)
                finish()
                return true
            }
        }

        // Only intercept D-pad keys while the OSD is hidden; once visible, let Compose
        // handle all focus navigation and button presses natively.
        if (!osdShown) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (state.isSeekable) TvPlayerManager.seekBy(TV_SEEK_STEP_BACK_MS)
                    bumpOsd()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (state.isSeekable) TvPlayerManager.seekBy(TV_SEEK_STEP_FORWARD_MS)
                    bumpOsd()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER -> {
                    bumpOsd()
                    return true
                }
            }
        } else {
            // Keep the OSD timer alive while navigating between controls.
            osdInteractionTick.longValue = System.currentTimeMillis()
        }

        return super.onKeyDown(keyCode, event)
    }

    private fun handlePlayIntent(intent: Intent?) {
        val url = intent?.getStringExtra(EXTRA_STREAM_URL)?.takeIf { it.isNotBlank() } ?: return
        val title = intent.getStringExtra(EXTRA_STREAM_TITLE).orEmpty()
        val startMs = intent.getLongExtra(EXTRA_START_TIME_MS, 0L)
        val referer = intent.getStringExtra(EXTRA_HTTP_REFERER)
        val userAgent = intent.getStringExtra(EXTRA_HTTP_USER_AGENT)
        val cookies = intent.getStringExtra(EXTRA_HTTP_COOKIES)
        TvPlayerManager.play(
            context = applicationContext,
            streamUrl = url,
            title = title,
            startTimeMs = startMs,
            httpReferer = referer,
            httpUserAgent = userAgent,
            httpCookies = cookies
        )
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
        const val EXTRA_HTTP_REFERER = "extra_http_referer"
        const val EXTRA_HTTP_USER_AGENT = "extra_http_user_agent"
        const val EXTRA_HTTP_COOKIES = "extra_http_cookies"

        fun createIntent(
            context: Context,
            streamUrl: String,
            title: String,
            startTimeMs: Long = 0L,
            httpReferer: String? = null,
            httpUserAgent: String? = null,
            httpCookies: String? = null
        ): Intent = Intent(context, TvPlayerActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            putExtra(EXTRA_STREAM_URL, streamUrl)
            putExtra(EXTRA_STREAM_TITLE, title)
            putExtra(EXTRA_START_TIME_MS, startTimeMs)
            httpReferer?.takeIf { it.isNotBlank() }?.let { putExtra(EXTRA_HTTP_REFERER, it) }
            httpUserAgent?.takeIf { it.isNotBlank() }?.let { putExtra(EXTRA_HTTP_USER_AGENT, it) }
            httpCookies?.takeIf { it.isNotBlank() }?.let { putExtra(EXTRA_HTTP_COOKIES, it) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TvPlayerScreen(
    state: TvPlayerState,
    osdVisible: Boolean,
    onInteraction: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSeekBy: (Long) -> Unit,
    onSelectAudio: (Int) -> Unit,
    onSelectSubtitle: (Int) -> Unit,
    onRetry: () -> Unit,
    onStopAndClose: () -> Unit
) {
    var showAudioDialog by remember { mutableStateOf(false) }
    var showSubtitleDialog by remember { mutableStateOf(false) }

    val playPauseFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    val videoLayout = remember { mutableStateOf<VLCVideoLayout?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            videoLayout.value?.let { TvPlayerManager.detachLayout(it) }
        }
    }

    // Automatically move remote focus onto Play/Pause whenever the OSD opens,
    // or onto Retry when an error card appears.
    LaunchedEffect(osdVisible, state.phase, showAudioDialog, showSubtitleDialog) {
        if (showAudioDialog || showSubtitleDialog) return@LaunchedEffect
        if (state.phase == PlaybackPhase.ERROR || state.phase == PlaybackPhase.ENDED) {
            delay(80L)
            runCatching { retryFocus.requestFocus() }
        } else if (osdVisible) {
            delay(80L)
            runCatching { playPauseFocus.requestFocus() }
        }
    }

    val scrimTop = MaterialTheme.colorScheme.scrim
    val scrimBottom = MaterialTheme.colorScheme.scrim

    // Intentionally NOT clickable/focusable so the root never steals D-pad focus from controls.
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .testTag("tv_player_root")
    ) {
        AndroidView(
            factory = { ctx ->
                VLCVideoLayout(ctx).also { layout ->
                    layout.isFocusable = false
                    layout.isFocusableInTouchMode = false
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
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.88f),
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
                    .widthIn(max = 540.dp)
                    .padding(32.dp)
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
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
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        TvFocusButton(
                            onClick = onRetry,
                            isPrimary = true,
                            focusRequester = retryFocus,
                            modifier = Modifier.testTag("tv_player_retry_button")
                        ) {
                            Text(stringResource(R.string.tv_player_retry))
                        }
                        TvFocusButton(
                            onClick = onStopAndClose,
                            isPrimary = false,
                            modifier = Modifier.testTag("tv_player_error_close_button")
                        ) {
                            Text(stringResource(R.string.tv_player_close))
                        }
                    }
                }
            }
        }

        // Ended state (keep player open with Replay / Close instead of abruptly closing)
        if (state.phase == PlaybackPhase.ENDED && !state.closedByUser) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.94f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                modifier = Modifier
                    .align(Alignment.Center)
                    .widthIn(max = 460.dp)
                    .padding(32.dp)
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = stringResource(R.string.tv_player_ended_title),
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        TvFocusButton(
                            onClick = onRetry,
                            isPrimary = true,
                            focusRequester = retryFocus,
                            modifier = Modifier.testTag("tv_player_replay_button")
                        ) {
                            Text(stringResource(R.string.tv_player_replay))
                        }
                        TvFocusButton(
                            onClick = onStopAndClose,
                            isPrimary = false,
                            modifier = Modifier.testTag("tv_player_ended_close_button")
                        ) {
                            Text(stringResource(R.string.tv_player_close))
                        }
                    }
                }
            }
        }

        // Top & bottom TV OSD overlay
        AnimatedVisibility(
            visible = osdVisible && state.phase != PlaybackPhase.ERROR && state.phase != PlaybackPhase.ENDED,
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
                                colors = listOf(scrimTop.copy(alpha = 0.88f), Color.Transparent)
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
                    TvFocusIconButton(
                        onClick = onStopAndClose,
                        onFocused = onInteraction,
                        contentDescription = stringResource(R.string.tv_player_close),
                        iconRes = AppIcons.Close,
                        modifier = Modifier.testTag("tv_player_close_button")
                    )
                }

                // Bottom scrim + D-pad seekbar + transport controls
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Transparent, scrimBottom.copy(alpha = 0.92f))
                            )
                        )
                        .padding(horizontal = 32.dp, vertical = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    if (state.durationMs > 0L) {
                        TvSeekBar(
                            positionMs = state.positionMs,
                            durationMs = state.durationMs,
                            enabled = state.isSeekable,
                            onStep = { delta ->
                                onInteraction()
                                onSeekBy(delta)
                            },
                            onTogglePlayPause = onTogglePlayPause,
                            onFocused = onInteraction
                        )
                    }

                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            TvFocusIconButton(
                                onClick = { onSeekBy(TV_SEEK_STEP_BACK_MS) },
                                onFocused = onInteraction,
                                enabled = state.isSeekable,
                                contentDescription = stringResource(R.string.tv_player_rewind),
                                iconRes = AppIcons.Replay10,
                                modifier = Modifier.testTag("tv_player_rewind_button")
                            )

                            TvFocusButton(
                                onClick = onTogglePlayPause,
                                isPrimary = true,
                                shape = CircleShape,
                                focusRequester = playPauseFocus,
                                onFocused = onInteraction,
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

                            TvFocusIconButton(
                                onClick = { onSeekBy(TV_SEEK_STEP_FORWARD_MS) },
                                onFocused = onInteraction,
                                enabled = state.isSeekable,
                                contentDescription = stringResource(R.string.tv_player_forward),
                                iconRes = AppIcons.Forward30,
                                modifier = Modifier.testTag("tv_player_forward_button")
                            )

                            TvFocusButton(
                                onClick = onStopAndClose,
                                isPrimary = false,
                                onFocused = onInteraction,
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
                                TvFocusButton(
                                    onClick = {
                                        onInteraction()
                                        showAudioDialog = true
                                    },
                                    isPrimary = false,
                                    onFocused = onInteraction,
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
                                TvFocusButton(
                                    onClick = {
                                        onInteraction()
                                        showSubtitleDialog = true
                                    },
                                    isPrimary = false,
                                    onFocused = onInteraction,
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
private fun TvSeekBar(
    positionMs: Long,
    durationMs: Long,
    enabled: Boolean,
    onStep: (Long) -> Unit,
    onTogglePlayPause: () -> Unit,
    onFocused: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val fraction = if (durationMs > 0L) {
        (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val focusColor = MaterialTheme.colorScheme.primary

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = formatDurationMs(positionMs),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .height(32.dp)
                .clip(RoundedCornerShape(999.dp))
                .border(
                    width = if (focused) 2.5.dp else 0.dp,
                    color = if (focused) focusColor else Color.Transparent,
                    shape = RoundedCornerShape(999.dp)
                )
                .padding(horizontal = 8.dp)
                .onFocusChanged {
                    focused = it.isFocused
                    if (it.isFocused) onFocused()
                }
                .onPreviewKeyEvent { keyEvent ->
                    if (!enabled || keyEvent.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (keyEvent.key) {
                        Key.DirectionLeft -> {
                            onStep(-TV_SCRUB_STEP_MS)
                            true
                        }
                        Key.DirectionRight -> {
                            onStep(TV_SCRUB_STEP_MS)
                            true
                        }
                        Key.DirectionCenter, Key.Enter -> {
                            onTogglePlayPause()
                            true
                        }
                        else -> false
                    }
                }
                .focusable(enabled = enabled)
                .testTag("tv_player_seek_bar"),
            contentAlignment = Alignment.CenterStart
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(if (focused) 10.dp else 6.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(999.dp))
                        .background(MaterialTheme.colorScheme.primary)
                )
            }
        }
        Text(
            text = formatDurationMs(durationMs),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun TvFocusButton(
    onClick: () -> Unit,
    isPrimary: Boolean,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(999.dp),
    focusRequester: FocusRequester? = null,
    onFocused: () -> Unit = {},
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(targetValue = if (focused) 1.07f else 1f, label = "tvBtnScale")
    val ringColor = MaterialTheme.colorScheme.onSurface

    val baseModifier = modifier
        .scale(scale)
        .let { if (focusRequester != null) it.focusRequester(focusRequester) else it }
        .onFocusChanged {
            focused = it.isFocused
            if (it.isFocused) onFocused()
        }
        .border(
            width = if (focused) 3.dp else 0.dp,
            color = if (focused) ringColor else Color.Transparent,
            shape = shape
        )

    if (isPrimary) {
        Button(
            onClick = onClick,
            shape = shape,
            colors = ButtonDefaults.buttonColors(
                containerColor = if (focused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.primary.copy(alpha = 0.92f)
            ),
            modifier = baseModifier,
            content = content
        )
    } else {
        OutlinedButton(
            onClick = onClick,
            shape = shape,
            border = BorderStroke(
                width = if (focused) 0.dp else 1.dp,
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.8f)
            ),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = if (focused) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f),
                contentColor = if (focused) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
            ),
            modifier = baseModifier,
            content = content
        )
    }
}

@Composable
private fun TvFocusIconButton(
    onClick: () -> Unit,
    contentDescription: String,
    iconRes: Int,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onFocused: () -> Unit = {}
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(targetValue = if (focused) 1.1f else 1f, label = "tvIconScale")

    FilledTonalIconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .size(48.dp)
            .scale(scale)
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocused()
            }
            .border(
                width = if (focused) 3.dp else 0.dp,
                color = if (focused) MaterialTheme.colorScheme.onSurface else Color.Transparent,
                shape = CircleShape
            )
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = contentDescription,
            modifier = Modifier.size(24.dp)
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
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(tracks) {
        delay(80L)
        runCatching { firstFocus.requestFocus() }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.widthIn(max = 420.dp)
            ) {
                itemsIndexed(tracks, key = { _, t -> t.id }) { index, track ->
                    val selected = track.id == selectedId
                    var focused by remember { mutableStateOf(false) }
                    val itemModifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .let { if (index == 0) it.focusRequester(firstFocus) else it }
                        .onFocusChanged { focused = it.isFocused }
                        .border(
                            width = if (focused) 3.dp else 0.dp,
                            color = if (focused) MaterialTheme.colorScheme.onSurface else Color.Transparent,
                            shape = RoundedCornerShape(12.dp)
                        )
                        .clickable { onSelect(track.id) }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                        modifier = itemModifier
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
