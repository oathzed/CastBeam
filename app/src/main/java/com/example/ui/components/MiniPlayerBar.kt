package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.formatTimecode
import com.example.vlc.CastEngineSnapshot
import com.example.vlc.PlaybackPhase
import androidx.compose.ui.res.painterResource
import com.example.ui.theme.AppIcons

@Composable
fun MiniPlayerBar(
    engine: CastEngineSnapshot,
    onExpand: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    backdropLayer: GraphicsLayer? = null,
    rootOriginInWindow: Offset = Offset.Zero,
    blurEnabled: Boolean = true,
    onDragStart: () -> Unit = {},
    onVerticalDrag: (Float) -> Unit = {},
    onDragEnd: (Float) -> Unit = {}
) {
    val isBusy = engine.phase == PlaybackPhase.OPENING || engine.phase == PlaybackPhase.BUFFERING
    val isPlaying = engine.phase == PlaybackPhase.PLAYING
    val isCasting = engine.selectedRenderer != null
    val progress = if (engine.durationMs > 0L) {
        (engine.positionMs.toFloat() / engine.durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f

    val dragState = rememberDraggableState { deltaY ->
        onVerticalDrag(deltaY)
    }

    LiquidGlassSurface(
        shape = RoundedCornerShape(18.dp),
        backdropLayer = backdropLayer,
        rootOriginInWindow = rootOriginInWindow,
        blurEnabled = blurEnabled,
        blurRadius = CastBeamGlassStyle.BlurRadius,
        elevation = CastBeamGlassStyle.Elevation,
        sheenStrength = CastBeamGlassStyle.SheenStrength,
        borderStrength = CastBeamGlassStyle.BorderStrength,
        borderWidth = CastBeamGlassStyle.BorderWidth,
        borderAccent = if (isCasting) MaterialTheme.colorScheme.secondary else null,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .draggable(
                state = dragState,
                orientation = Orientation.Vertical,
                onDragStarted = { onDragStart() },
                onDragStopped = { velocity -> onDragEnd(velocity) }
            )
            .clickable(onClick = onExpand)
            .testTag("mini_player_bar")
    ) {
        MiniPlayerContent(
            engine = engine,
            onTogglePlayPause = onTogglePlayPause,
            onStop = onStop
        )
    }
}

@Composable
fun MiniPlayerContent(
    engine: CastEngineSnapshot,
    onTogglePlayPause: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isBusy = engine.phase == PlaybackPhase.OPENING || engine.phase == PlaybackPhase.BUFFERING
    val isPlaying = engine.phase == PlaybackPhase.PLAYING
    val isCasting = engine.selectedRenderer != null
    val progress = if (engine.durationMs > 0L) {
        (engine.positionMs.toFloat() / engine.durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f

    Column(modifier = modifier.fillMaxWidth()) {
        // Subtle drag handle indicating swipe-up to expand
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .width(34.dp)
                    .height(3.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f))
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(
                        if (isCasting) MaterialTheme.colorScheme.secondary.copy(alpha = 0.20f)
                        else MaterialTheme.colorScheme.primary.copy(alpha = 0.20f)
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(if (isCasting) AppIcons.CastConnected else AppIcons.PhoneAndroid),
                    contentDescription = null,
                    tint = if (isCasting) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                Text(
                    text = engine.currentTitle ?: "Video Stream",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = when {
                        engine.phase == PlaybackPhase.ERROR -> engine.lastErrorMessage ?: "Playback error"
                        engine.durationMs > 0L && isCasting ->
                            "${engine.selectedRenderer.displayName} · ${formatTimecode(engine.positionMs)} / ${formatTimecode(engine.durationMs)}"
                        engine.durationMs > 0L ->
                            "${formatTimecode(engine.positionMs)} / ${formatTimecode(engine.durationMs)}"
                        isCasting -> "Casting to ${engine.selectedRenderer.displayName}"
                        else -> "Playing on This Phone"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (engine.phase == PlaybackPhase.ERROR) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Box(
                modifier = Modifier.size(48.dp),
                contentAlignment = Alignment.Center
            ) {
                if (isBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(38.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
                IconButton(
                    onClick = onTogglePlayPause,
                    modifier = Modifier.testTag("mini_player_play_pause")
                ) {
                    Icon(
                        painter = painterResource(if (isPlaying) AppIcons.Pause else AppIcons.PlayArrow),
                        contentDescription = stringResource(if (isPlaying) R.string.cd_pause else R.string.cd_play),
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            IconButton(
                onClick = onStop,
                modifier = Modifier.testTag("mini_player_stop")
            ) {
                Icon(
                    painter = painterResource(AppIcons.Close),
                    contentDescription = stringResource(R.string.cd_stop),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (isBusy) {
            GradientIndeterminateProgressBar(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                height = 3.dp,
                trackColor = Color.Transparent
            )
        } else if (engine.durationMs > 0L) {
            GradientProgressBar(
                progress = progress,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                height = 3.dp,
                trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
            )
        }
    }
}
