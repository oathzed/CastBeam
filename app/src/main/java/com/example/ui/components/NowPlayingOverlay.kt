package com.example.ui.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.ui.formatTimecode
import com.example.ui.theme.LocalIsDarkTheme
import com.example.vlc.CastEngineSnapshot
import com.example.vlc.CastProtocol
import com.example.vlc.PlaybackPhase
import com.example.vlc.TrackOption
import kotlinx.coroutines.delay
import org.videolan.libvlc.util.VLCVideoLayout
import kotlin.math.roundToInt
import androidx.compose.ui.res.painterResource
import com.example.ui.theme.AppIcons

@Composable
fun NowPlayingOverlay(
    engine: CastEngineSnapshot,
    onCollapse: () -> Unit,
    onSwitchDevice: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onStop: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onSeekBy: (Long) -> Unit,
    onSelectAudioTrack: (Int) -> Unit,
    onSelectSubtitleTrack: (Int) -> Unit,
    onAttachLocalVideo: (VLCVideoLayout) -> Unit,
    onDetachLocalVideo: () -> Unit,
    onDragStart: () -> Unit = {},
    onVerticalDrag: (Float) -> Unit = {},
    onDragEnd: (Float) -> Unit = {},
    isDraggingSheet: Boolean = false,
    drawBackdrop: Boolean = true
) {
    val context = LocalContext.current
    val view = LocalView.current

    var showAudioDialog by remember { mutableStateOf(false) }
    var showSubtitleDialog by remember { mutableStateOf(false) }
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubValueMs by remember { mutableFloatStateOf(0f) }
    var isVideoFullscreen by remember { mutableStateOf(false) }
    var showFullscreenControls by remember { mutableStateOf(true) }
    val previousOrientation = remember { mutableStateOf<Int?>(null) }
    val scrollState = rememberScrollState()

    BackHandler {
        if (isVideoFullscreen) {
            isVideoFullscreen = false
        } else {
            onCollapse()
        }
    }

    val latestIsDragging by rememberUpdatedState(isDraggingSheet)
    val latestOnDragStart by rememberUpdatedState(onDragStart)
    val latestOnVerticalDrag by rememberUpdatedState(onVerticalDrag)
    val latestOnDragEnd by rememberUpdatedState(onDragEnd)

    val nestedScrollConnection = remember(scrollState) {
        object : NestedScrollConnection {
            private var draggingFromScroll = false

            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput) return Offset.Zero
                // Keep feeding deltas into the sheet once a pull-down gesture has started
                if ((draggingFromScroll || latestIsDragging) && available.y != 0f) {
                    latestOnVerticalDrag(available.y)
                    return Offset(0f, available.y)
                }
                if (scrollState.value == 0 && available.y > 0f) {
                    draggingFromScroll = true
                    latestOnDragStart()
                    latestOnVerticalDrag(available.y)
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (draggingFromScroll || latestIsDragging) {
                    draggingFromScroll = false
                    latestOnDragEnd(available.y)
                    return available
                }
                return Velocity.Zero
            }
        }
    }

    val headerDragState = rememberDraggableState { deltaY ->
        onVerticalDrag(deltaY)
    }

    val isCasting = engine.selectedRenderer != null
    val selectedProtocol = engine.selectedRenderer?.protocol
    val isPlaying = engine.phase == PlaybackPhase.PLAYING
    val isBusy = engine.phase == PlaybackPhase.OPENING || engine.phase == PlaybackPhase.BUFFERING
    val duration = engine.durationMs.coerceAtLeast(0L)
    val sliderPosition = if (isScrubbing) scrubValueMs else engine.positionMs.toFloat()

    // Automatically exit fullscreen if the user begins casting to an external device
    LaunchedEffect(isCasting) {
        if (isCasting && isVideoFullscreen) {
            isVideoFullscreen = false
        }
    }

    LaunchedEffect(isVideoFullscreen) {
        if (isVideoFullscreen) {
            showFullscreenControls = true
        }
    }

    LaunchedEffect(isVideoFullscreen, showFullscreenControls, isPlaying, isScrubbing) {
        if (isVideoFullscreen && showFullscreenControls && isPlaying && !isScrubbing) {
            delay(3_500L)
            showFullscreenControls = false
        }
    }

    DisposableEffect(isVideoFullscreen, view) {
        val activity = context.findActivity()
        val window = activity?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        if (isVideoFullscreen) {
            if (previousOrientation.value == null && activity != null) {
                previousOrientation.value = activity.requestedOrientation
            }
            controller?.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(WindowInsetsCompat.Type.systemBars())
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            controller?.show(WindowInsetsCompat.Type.systemBars())
            previousOrientation.value?.let { orig ->
                activity?.requestedOrientation = orig
                previousOrientation.value = null
            }
        }
        onDispose {
            if (isVideoFullscreen) {
                controller?.show(WindowInsetsCompat.Type.systemBars())
                previousOrientation.value?.let { orig ->
                    activity?.requestedOrientation = orig
                    previousOrientation.value = null
                }
            }
        }
    }

    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary
    val errorColor = MaterialTheme.colorScheme.error

    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(
                when {
                    isVideoFullscreen -> Modifier.background(Color.Black)
                    drawBackdrop -> Modifier
                        .background(Color(0xFF06080E))
                        .drawBehind {
                            drawRect(
                                brush = Brush.radialGradient(
                                    colors = listOf(primary.copy(alpha = 0.24f), Color.Transparent),
                                    center = Offset(size.width * 0.2f, size.height * 0.14f),
                                    radius = size.width * 0.95f
                                )
                            )
                            drawRect(
                                brush = Brush.radialGradient(
                                    colors = listOf(secondary.copy(alpha = 0.20f), Color.Transparent),
                                    center = Offset(size.width * 0.85f, size.height * 0.55f),
                                    radius = size.width * 0.9f
                                )
                            )
                        }
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .nestedScroll(nestedScrollConnection)
                    else -> Modifier
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .nestedScroll(nestedScrollConnection)
                }
            ),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = if (isVideoFullscreen) {
                Modifier.fillMaxSize()
            } else {
                Modifier
                    .fillMaxSize()
                    .widthIn(max = 620.dp)
                    .verticalScroll(scrollState)
                    .padding(horizontal = 20.dp, vertical = 8.dp)
            },
            verticalArrangement = if (isVideoFullscreen) Arrangement.Top else Arrangement.spacedBy(18.dp)
        ) {
            if (!isVideoFullscreen) {
            // Grab handle + top bar — drag down smoothly anywhere here to minimize back to mini player
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .draggable(
                        state = headerDragState,
                        orientation = Orientation.Vertical,
                        onDragStarted = { onDragStart() },
                        onDragStopped = { velocity -> onDragEnd(velocity) }
                    ),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .width(42.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.28f))
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                CompositionLocalProvider(LocalIsDarkTheme provides true) {
                    LiquidGlassSurface(
                        shape = CircleShape,
                        blurEnabled = false,
                        elevation = CastBeamGlassStyle.Elevation,
                        sheenStrength = CastBeamGlassStyle.SheenStrength,
                        borderStrength = CastBeamGlassStyle.BorderStrength,
                        borderWidth = CastBeamGlassStyle.BorderWidth
                    ) {
                        IconButton(
                            onClick = onCollapse,
                            modifier = Modifier.testTag("collapse_player_button")
                        ) {
                            Icon(
                                painter = painterResource(AppIcons.KeyboardArrowDown),
                                contentDescription = stringResource(R.string.cd_collapse_player),
                                tint = Color(0xFFF3F5FC),
                                modifier = Modifier.size(28.dp)
                            )
                        }
                    }
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                ) {
                    Text(
                        text = if (isCasting) {
                            stringResource(R.string.player_casting_to, engine.selectedRenderer?.displayName.orEmpty())
                        } else {
                            stringResource(R.string.player_local_playback)
                        },
                        style = MaterialTheme.typography.titleSmall,
                        color = if (isCasting) secondary else primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = listOfNotNull(
                            engine.currentExtension.takeIf { it.isNotBlank() },
                            when {
                                selectedProtocol == CastProtocol.CASTBEAM_TV -> "CastBeam TV"
                                selectedProtocol == CastProtocol.DLNA -> "DLNA Cast"
                                selectedProtocol == CastProtocol.KODI -> "Kodi"
                                selectedProtocol == CastProtocol.ROKU -> "Roku ECP"
                                selectedProtocol == CastProtocol.AIRPLAY -> "AirPlay"
                                selectedProtocol == CastProtocol.DIAL -> "DIAL / Fire TV"
                                engine.isTranscodingActive -> "VLC Transcode"
                                else -> "Direct Stream"
                            }
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF9AA4BC)
                    )
                }

                CompositionLocalProvider(LocalIsDarkTheme provides true) {
                    LiquidGlassSurface(
                        shape = CircleShape,
                        blurEnabled = false,
                        elevation = CastBeamGlassStyle.Elevation,
                        borderAccent = if (isCasting) secondary else null,
                        sheenStrength = CastBeamGlassStyle.SheenStrength,
                        borderStrength = CastBeamGlassStyle.BorderStrength,
                        borderWidth = CastBeamGlassStyle.BorderWidth
                    ) {
                        IconButton(
                            onClick = onSwitchDevice,
                            modifier = Modifier.testTag("player_switch_device_button")
                        ) {
                            Icon(
                                painter = painterResource(if (isCasting) AppIcons.CastConnected else AppIcons.Cast),
                                contentDescription = stringResource(R.string.player_switch_device),
                                tint = if (isCasting) secondary else Color(0xFFF3F5FC)
                            )
                        }
                    }
                }
                }
            }
            }

            // Stage: real LibVLC video surface for local preview OR cinema glass stage when casting
            if (!isCasting) {
                var localLayoutRef by remember { mutableStateOf<VLCVideoLayout?>(null) }
                val lifecycleOwner = LocalLifecycleOwner.current
                val tapInteractionSource = remember { MutableInteractionSource() }
                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        when (event) {
                            Lifecycle.Event.ON_STOP -> onDetachLocalVideo()
                            Lifecycle.Event.ON_RESUME -> localLayoutRef?.let { onAttachLocalVideo(it) }
                            else -> Unit
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose {
                        lifecycleOwner.lifecycle.removeObserver(observer)
                        onDetachLocalVideo()
                        localLayoutRef = null
                    }
                }
                Box(
                    modifier = if (isVideoFullscreen) {
                        Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .background(Color.Black)
                            .clickable(
                                interactionSource = tapInteractionSource,
                                indication = null
                            ) {
                                showFullscreenControls = !showFullscreenControls
                            }
                    } else {
                        Modifier
                            .fillMaxWidth()
                            .aspectRatio(16f / 9f)
                            .clip(RoundedCornerShape(26.dp))
                            .background(Color.Black)
                    },
                    contentAlignment = Alignment.Center
                ) {
                    AndroidView(
                        factory = { ctx ->
                            VLCVideoLayout(ctx).also { layout ->
                                localLayoutRef = layout
                                onAttachLocalVideo(layout)
                            }
                        },
                        update = { layout ->
                            localLayoutRef = layout
                            onAttachLocalVideo(layout)
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                    if (isBusy && (!isVideoFullscreen || !showFullscreenControls)) {
                        CompositionLocalProvider(LocalIsDarkTheme provides true) {
                            LiquidGlassSurface(
                                shape = RoundedCornerShape(16.dp),
                                blurEnabled = false,
                                elevation = CastBeamGlassStyle.Elevation,
                                sheenStrength = CastBeamGlassStyle.SheenStrength,
                                borderStrength = CastBeamGlassStyle.BorderStrength,
                                borderWidth = CastBeamGlassStyle.BorderWidth
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = secondary
                                    )
                                    Text(
                                        text = if (engine.phase == PlaybackPhase.OPENING) {
                                            stringResource(R.string.status_opening)
                                        } else {
                                            "Buffering ${engine.bufferingPercent.roundToInt()}%"
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = Color.White
                                    )
                                }
                            }
                        }
                    }

                    if (!isVideoFullscreen) {
                        IconButton(
                            onClick = { isVideoFullscreen = true },
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(4.dp)
                                .testTag("player_fullscreen_button")
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xA6080B14))
                                    .border(
                                        width = 1.dp,
                                        color = Color.White.copy(alpha = 0.22f),
                                        shape = CircleShape
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    painter = painterResource(AppIcons.Fullscreen),
                                    contentDescription = stringResource(R.string.cd_enter_fullscreen),
                                    tint = Color.White,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }
                    } else {
                        FullscreenVideoControls(
                            visible = showFullscreenControls,
                            title = engine.currentTitle ?: "Video Stream",
                            isPlaying = isPlaying,
                            isBusy = isBusy,
                            isSeekable = engine.isSeekable,
                            isLiveStream = engine.isLiveStream,
                            isMetadataLoading = engine.isMetadataLoading,
                            sliderPosition = sliderPosition,
                            duration = duration,
                            primary = primary,
                            secondary = secondary,
                            onScrubChange = {
                                isScrubbing = true
                                scrubValueMs = it
                            },
                            onScrubFinished = {
                                isScrubbing = false
                                onSeekTo(scrubValueMs.toLong())
                            },
                            onTogglePlayPause = onTogglePlayPause,
                            onSeekBy = onSeekBy,
                            onExitFullscreen = { isVideoFullscreen = false }
                        )
                    }
                }
            } else {
                RemoteCastStage(
                    rendererName = engine.selectedRenderer?.displayName.orEmpty(),
                    protocol = selectedProtocol,
                    phase = engine.phase,
                    bufferingPercent = engine.bufferingPercent,
                    isTranscoding = engine.isTranscodingActive
                )
            }

            if (!isVideoFullscreen) {
            // Stream title & error banner
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = engine.currentTitle ?: "Video Stream",
                    style = MaterialTheme.typography.headlineSmall,
                    color = Color(0xFFF3F5FC),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = engine.currentUrl.orEmpty(),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF8491AE),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (engine.phase == PlaybackPhase.ERROR && engine.lastErrorMessage != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        border = BorderStroke(1.dp, errorColor.copy(alpha = 0.5f)),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp)
                    ) {
                        Text(
                            text = engine.lastErrorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
            }

            // Seek bar & timecodes
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                GradientSlider(
                    value = sliderPosition.coerceIn(0f, duration.coerceAtLeast(1L).toFloat()),
                    onValueChange = {
                        isScrubbing = true
                        scrubValueMs = it
                    },
                    onValueChangeFinished = {
                        isScrubbing = false
                        onSeekTo(scrubValueMs.toLong())
                    },
                    valueRange = 0f..duration.coerceAtLeast(1L).toFloat(),
                    enabled = engine.isSeekable && duration > 0L,
                    startColor = primary,
                    endColor = secondary,
                    inactiveTrackColor = Color(0xFF28324B),
                    modifier = Modifier.testTag("player_seek_slider")
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = formatTimecode(sliderPosition.toLong()),
                        style = MaterialTheme.typography.labelMedium,
                        color = Color(0xFFC2CAE0)
                    )
                    Text(
                        text = when {
                            duration > 0L -> formatTimecode(duration)
                            engine.isMetadataLoading || isBusy -> "Loading…"
                            engine.isLiveStream -> stringResource(R.string.player_live_stream)
                            else -> "--:--"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = Color(0xFF9AA4BC)
                    )
                }
            }

            // Transport controls
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = { onSeekBy(-10_000L) },
                    modifier = Modifier.testTag("player_rewind_button")
                ) {
                    Icon(
                        painter = painterResource(AppIcons.Replay10),
                        contentDescription = stringResource(R.string.cd_seek_back),
                        tint = Color(0xFFF3F5FC),
                        modifier = Modifier.size(30.dp)
                    )
                }

                Box(
                    modifier = Modifier.size(84.dp),
                    contentAlignment = Alignment.Center
                ) {
                    if (isBusy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(84.dp),
                            strokeWidth = 3.dp,
                            color = secondary,
                            trackColor = secondary.copy(alpha = 0.18f)
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(72.dp)
                            .clip(CircleShape)
                            .background(
                                Brush.linearGradient(colors = listOf(primary, secondary))
                            )
                            .clickable(onClick = onTogglePlayPause)
                            .testTag("player_play_pause_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painter = painterResource(if (isPlaying) AppIcons.Pause else AppIcons.PlayArrow),
                            contentDescription = stringResource(if (isPlaying) R.string.cd_pause else R.string.cd_play),
                            tint = Color(0xFF0A0D1C),
                            modifier = Modifier.size(36.dp)
                        )
                    }
                }

                IconButton(
                    onClick = { onSeekBy(30_000L) },
                    modifier = Modifier.testTag("player_forward_button")
                ) {
                    Icon(
                        painter = painterResource(AppIcons.Forward30),
                        contentDescription = stringResource(R.string.cd_seek_forward),
                        tint = Color(0xFFF3F5FC),
                        modifier = Modifier.size(30.dp)
                    )
                }

                IconButton(
                    onClick = {
                        onStop()
                        onCollapse()
                    },
                    modifier = Modifier.testTag("player_stop_button")
                ) {
                    Icon(
                        painter = painterResource(AppIcons.Stop),
                        contentDescription = stringResource(R.string.cd_stop),
                        tint = errorColor,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }

            // Audio & Subtitle track pickers
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                FilledTonalButton(
                    onClick = { showAudioDialog = true },
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = Color(0xFF1B2338),
                        contentColor = Color(0xFFE4E9F8)
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("player_audio_tracks_button")
                ) {
                    Icon(
                        painter = painterResource(AppIcons.Audiotrack),
                        contentDescription = stringResource(R.string.cd_audio_tracks),
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Audio (${engine.audioTracks.size})", maxLines = 1)
                }

                FilledTonalButton(
                    onClick = { showSubtitleDialog = true },
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = Color(0xFF1B2338),
                        contentColor = Color(0xFFE4E9F8)
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("player_subtitles_button")
                ) {
                    Icon(
                        painter = painterResource(AppIcons.Subtitles),
                        contentDescription = stringResource(R.string.cd_subtitles),
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Subtitles (${engine.subtitleTracks.size})", maxLines = 1)
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }

    if (showAudioDialog) {
        TrackSelectionDialog(
            title = stringResource(R.string.player_tracks_audio),
            tracks = engine.audioTracks,
            selectedId = engine.selectedAudioTrackId,
            helperNote = if (isCasting && engine.audioTracks.size > 1) {
                "Switching audio restarts the cast at your current position."
            } else if (engine.isMetadataLoading && engine.audioTracks.isEmpty()) {
                "Scanning audio tracks…"
            } else {
                null
            },
            includeOffOption = false,
            onSelect = {
                onSelectAudioTrack(it)
                showAudioDialog = false
            },
            onDismiss = { showAudioDialog = false }
        )
    }

    if (showSubtitleDialog) {
        TrackSelectionDialog(
            title = stringResource(R.string.player_tracks_subtitles),
            tracks = engine.subtitleTracks,
            selectedId = engine.selectedSubtitleTrackId,
            helperNote = if (isCasting) {
                "Subtitles aren't supported while casting with LibVLC. Play on this phone to use subtitles."
            } else if (engine.isMetadataLoading && engine.subtitleTracks.isEmpty()) {
                "Scanning subtitle tracks…"
            } else {
                null
            },
            includeOffOption = true,
            onSelect = {
                onSelectSubtitleTrack(it)
                showSubtitleDialog = false
            },
            onDismiss = { showSubtitleDialog = false }
        )
    }
}

@Composable
private fun RemoteCastStage(
    rendererName: String,
    protocol: CastProtocol?,
    phase: PlaybackPhase,
    bufferingPercent: Float,
    isTranscoding: Boolean
) {
    val isPlaying = phase == PlaybackPhase.PLAYING
    val isBusy = phase == PlaybackPhase.OPENING || phase == PlaybackPhase.BUFFERING
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary

    val pulse = rememberInfiniteTransition(label = "cast_wave")
    val scale by pulse.animateFloat(
        initialValue = 0.94f,
        targetValue = 1.08f,
        animationSpec = infiniteRepeatable(tween(1500), RepeatMode.Reverse),
        label = "ring_scale"
    )

    LiquidGlassSurface(
        shape = RoundedCornerShape(28.dp),
        blurEnabled = false,
        elevation = 16.dp,
        tintOverride = Color(0xFF0E1322).copy(alpha = 0.85f),
        borderAccent = secondary.copy(alpha = 0.35f),
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(16f / 10f)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    drawRect(
                        brush = Brush.radialGradient(
                            colors = listOf(primary.copy(alpha = 0.22f), Color.Transparent),
                            center = Offset(size.width * 0.25f, size.height * 0.2f),
                            radius = size.width * 0.85f
                        )
                    )
                    drawRect(
                        brush = Brush.radialGradient(
                            colors = listOf(secondary.copy(alpha = 0.26f), Color.Transparent),
                            center = Offset(size.width * 0.78f, size.height * 0.82f),
                            radius = size.width * 0.85f
                        )
                    )
                }
        )

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.align(Alignment.Center)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Box(
                    modifier = Modifier
                        .size(96.dp)
                        .scale(if (isPlaying || isBusy) scale else 1f)
                        .clip(CircleShape)
                        .background(
                            Brush.radialGradient(
                                colors = listOf(
                                    secondary.copy(alpha = 0.34f),
                                    primary.copy(alpha = 0.06f)
                                )
                            )
                        )
                )
                Box(
                    modifier = Modifier
                        .size(66.dp)
                        .clip(CircleShape)
                        .background(Color(0xCC1E1938)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(if (isTranscoding) AppIcons.Transform else AppIcons.CastConnected),
                        contentDescription = null,
                        tint = secondary,
                        modifier = Modifier.size(32.dp)
                    )
                }
            }
            Text(
                text = when (phase) {
                    PlaybackPhase.OPENING -> "Connecting to $rendererName…"
                    PlaybackPhase.BUFFERING -> "Buffering ${bufferingPercent.roundToInt()}% on $rendererName"
                    PlaybackPhase.PAUSED -> "Paused on $rendererName"
                    PlaybackPhase.PLAYING -> "Playing on $rendererName"
                    PlaybackPhase.ENDED -> "Finished on $rendererName"
                    else -> rendererName
                },
                style = MaterialTheme.typography.titleMedium,
                color = Color(0xFFF3F5FC)
            )
            Surface(
                color = Color(0xAA13182A),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
                shape = RoundedCornerShape(999.dp)
            ) {
                Text(
                    text = when {
                        protocol == CastProtocol.CASTBEAM_TV -> "CastBeam TV Built-in Player"
                        protocol == CastProtocol.DLNA -> "DLNA / UPnP Direct Cast"
                        protocol == CastProtocol.KODI -> "Kodi JSON-RPC Cast"
                        protocol == CastProtocol.ROKU -> "Roku ECP Media Cast"
                        protocol == CastProtocol.AIRPLAY -> "Apple AirPlay Video Cast"
                        protocol == CastProtocol.DIAL -> "DIAL Receiver Info"
                        isTranscoding -> "VLC Backend Transcoding Active"
                        else -> "Direct Cast Stream"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                )
            }
        }
    }
}

@Composable
private fun TrackSelectionDialog(
    title: String,
    tracks: List<TrackOption>,
    selectedId: Int,
    helperNote: String? = null,
    includeOffOption: Boolean = false,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (!helperNote.isNullOrBlank()) {
                    Text(
                        text = helperNote,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 6.dp)
                    )
                }
                if (tracks.isEmpty()) {
                    Text(
                        text = stringResource(R.string.player_no_tracks),
                        style = MaterialTheme.typography.bodyMedium
                    )
                } else {
                    if (includeOffOption) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelect(-1) }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            RadioButton(
                                selected = selectedId == -1,
                                onClick = { onSelect(-1) }
                            )
                            Text(
                                text = stringResource(R.string.player_track_off),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                    tracks.forEach { track ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelect(track.id) }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            RadioButton(
                                selected = track.id == selectedId,
                                onClick = { onSelect(track.id) }
                            )
                            Text(
                                text = track.name,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cd_close))
            }
        }
    )
}

@Composable
private fun FullscreenVideoControls(
    visible: Boolean,
    title: String,
    isPlaying: Boolean,
    isBusy: Boolean,
    isSeekable: Boolean,
    isLiveStream: Boolean,
    isMetadataLoading: Boolean,
    sliderPosition: Float,
    duration: Long,
    primary: Color,
    secondary: Color,
    onScrubChange: (Float) -> Unit,
    onScrubFinished: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSeekBy: (Long) -> Unit,
    onExitFullscreen: () -> Unit
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(180)),
        exit = fadeOut(tween(240)),
        modifier = Modifier.fillMaxSize()
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0.0f to Color.Black.copy(alpha = 0.72f),
                        0.28f to Color.Black.copy(alpha = 0.18f),
                        0.72f to Color.Black.copy(alpha = 0.22f),
                        1.0f to Color.Black.copy(alpha = 0.80f)
                    )
                )
                .displayCutoutPadding()
        ) {
            // Top bar with back button and title
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                IconButton(
                    onClick = onExitFullscreen,
                    modifier = Modifier.testTag("player_fullscreen_back_button")
                ) {
                    Icon(
                        painter = painterResource(AppIcons.ArrowBack),
                        contentDescription = stringResource(R.string.cd_exit_fullscreen),
                        tint = Color.White
                    )
                }
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }

            // Center transport controls
            Row(
                modifier = Modifier.align(Alignment.Center),
                horizontalArrangement = Arrangement.spacedBy(28.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = { onSeekBy(-10_000L) },
                    modifier = Modifier.testTag("player_fullscreen_rewind_button")
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(Color(0x80080B14)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painter = painterResource(AppIcons.Replay10),
                            contentDescription = stringResource(R.string.cd_seek_back),
                            tint = Color.White,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }

                Box(
                    modifier = Modifier.size(76.dp),
                    contentAlignment = Alignment.Center
                ) {
                    if (isBusy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(76.dp),
                            strokeWidth = 3.dp,
                            color = secondary,
                            trackColor = secondary.copy(alpha = 0.2f)
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(64.dp)
                            .clip(CircleShape)
                            .background(
                                Brush.linearGradient(colors = listOf(primary, secondary))
                            )
                            .clickable(onClick = onTogglePlayPause)
                            .testTag("player_fullscreen_play_pause_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painter = painterResource(if (isPlaying) AppIcons.Pause else AppIcons.PlayArrow),
                            contentDescription = stringResource(
                                if (isPlaying) R.string.cd_pause else R.string.cd_play
                            ),
                            tint = Color(0xFF0A0D1C),
                            modifier = Modifier.size(34.dp)
                        )
                    }
                }

                IconButton(
                    onClick = { onSeekBy(30_000L) },
                    modifier = Modifier.testTag("player_fullscreen_forward_button")
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(Color(0x80080B14)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painter = painterResource(AppIcons.Forward30),
                            contentDescription = stringResource(R.string.cd_seek_forward),
                            tint = Color.White,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }
            }

            // Bottom seek bar, timecodes, and exit fullscreen button
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(0.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = formatTimecode(sliderPosition.toLong()),
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White
                    )
                    Text(
                        text = "/",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = 0.55f)
                    )
                    Text(
                        text = when {
                            duration > 0L -> formatTimecode(duration)
                            isMetadataLoading || isBusy -> "Loading…"
                            isLiveStream -> stringResource(R.string.player_live_stream)
                            else -> "--:--"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = 0.8f),
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = onExitFullscreen,
                        modifier = Modifier.testTag("player_exit_fullscreen_button")
                    ) {
                        Icon(
                            painter = painterResource(AppIcons.FullscreenExit),
                            contentDescription = stringResource(R.string.cd_exit_fullscreen),
                            tint = Color.White,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                }
                GradientSlider(
                    value = sliderPosition.coerceIn(0f, duration.coerceAtLeast(1L).toFloat()),
                    onValueChange = onScrubChange,
                    onValueChangeFinished = onScrubFinished,
                    valueRange = 0f..duration.coerceAtLeast(1L).toFloat(),
                    enabled = isSeekable && duration > 0L,
                    startColor = primary,
                    endColor = secondary,
                    inactiveTrackColor = Color.White.copy(alpha = 0.28f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("player_fullscreen_seek_slider")
                )
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
