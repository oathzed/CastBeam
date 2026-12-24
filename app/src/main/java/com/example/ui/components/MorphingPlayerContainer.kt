package com.example.ui.components

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.example.ui.theme.LocalIsDarkTheme
import com.example.vlc.CastEngineSnapshot
import org.videolan.libvlc.util.VLCVideoLayout
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Single unified player surface that continuously morphs from the mini-player pill
 * directly into the full-screen Now Playing / Cast Controller (and back again)
 * without swapping between two separate containers.
 */
@Composable
fun MorphingPlayerContainer(
    engine: CastEngineSnapshot,
    expandProgress: Float,
    showFullPlayer: Boolean,
    isDraggingFromMini: Boolean,
    isDraggingSheet: Boolean,
    rootWidthPx: Float,
    rootHeightPx: Float,
    anchorLeftPx: Float,
    anchorTopPx: Float,
    anchorWidthPx: Float,
    anchorHeightPx: Float,
    miniEnterProgress: Float,
    backdropLayer: GraphicsLayer?,
    blurAllowed: Boolean,
    onMiniMeasuredHeightPx: (Float) -> Unit,
    onExpand: () -> Unit,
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
    onMiniDragStart: () -> Unit,
    onFullDragStart: () -> Unit,
    onVerticalDrag: (Float) -> Unit,
    onMiniDragEnd: (Float) -> Unit,
    onFullDragEnd: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val isDark = LocalIsDarkTheme.current
    val density = LocalDensity.current
    val isCasting = engine.selectedRenderer != null
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary

    val p = expandProgress.coerceIn(0f, 1f)
    val enterP = miniEnterProgress.coerceIn(0f, 1f)

    // Geometry continuously interpolates from the exact mini-player anchor rect to full screen
    val enterOffsetPx = (1f - enterP) * (1f - p) * with(density) { 44.dp.toPx() }
    val leftPx = lerp(anchorLeftPx, 0f, p)
    val topPx = lerp(anchorTopPx, 0f, p) + enterOffsetPx
    val widthPx = lerp(anchorWidthPx, rootWidthPx, p).coerceAtLeast(1f)
    val heightPx = lerp(anchorHeightPx, rootHeightPx, p).coerceAtLeast(1f)

    // Shape & elevation: rounded rectangle half as round as a full pill at rest, settles flush edge-to-edge when expanded
    val miniCornerDp = with(density) { (anchorHeightPx / 4f).toDp() }.coerceIn(14.dp, 18.dp)
    val cornerDp = lerp(miniCornerDp.value, 0f, p).dp
    val shape = RoundedCornerShape(cornerDp)
    val liftArc = 4f * p * (1f - p) // peaks at 1f mid-transition
    val elevationDp = (lerp(CastBeamGlassStyle.Elevation.value, 0f, p) + liftArc * 10f).dp

    // Background color morph: matches bottom nav frosted glass at rest, deepens before dark-stage text appears
    val canHardwareBlur = blurAllowed && backdropLayer != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val miniTint = remember(isDark, canHardwareBlur) {
        CastBeamGlassStyle.tintColor(isDark, canHardwareBlur)
    }
    val obsidianStage = Color(0xFF06080E)
    val colorProgress = (p * 1.45f).coerceIn(0f, 1f)
    val surfaceColor = lerp(miniTint, obsidianStage, colorProgress)

    val sheenAlpha = (1f - p * 2.8f).coerceIn(0f, 1f)
    val borderAlpha = (1f - p * 2.2f).coerceIn(0f, 1f)
    val glowAlpha = ((p - 0.10f) / 0.55f).coerceIn(0f, 1f)
    val blurAlpha = (1f - p / 0.36f).coerceIn(0f, 1f)

    val sheenBrush = remember(isDark) {
        CastBeamGlassStyle.sheenBrush(isDark, CastBeamGlassStyle.SheenStrength)
    }

    val borderAccent = if (isCasting) secondary else null
    val borderBrush = remember(isDark, borderAccent) {
        CastBeamGlassStyle.borderBrush(isDark, borderAccent, CastBeamGlassStyle.BorderStrength)
    }

    val blurPx = with(density) { CastBeamGlassStyle.BlurRadius.toPx() }
    val rootWInt = rootWidthPx.roundToInt().coerceAtLeast(1)
    val rootHInt = rootHeightPx.roundToInt().coerceAtLeast(1)

    val miniDragState = rememberDraggableState { deltaY ->
        onVerticalDrag(deltaY)
    }

    val shouldMountFullPlayer = showFullPlayer || p > 0.01f || isDraggingFromMini
    val shouldMountMiniChrome = !showFullPlayer || p < 0.85f || isDraggingFromMini

    // Inner motion choreography inside the single morphing container
    val miniAlpha = ((0.36f - p) / 0.36f).coerceIn(0f, 1f)
    val miniTranslateY = -p * with(density) { 8.dp.toPx() }
    val miniScale = lerp(1f, 0.97f, (p * 2.2f).coerceIn(0f, 1f))

    val fullAlpha = ((p - 0.16f) / 0.40f).coerceIn(0f, 1f)
    val fullScale = lerp(0.95f, 1f, ((p - 0.04f) / 0.68f).coerceIn(0f, 1f))
    val fullTranslateY = (1f - p) * with(density) { 16.dp.toPx() }

    Box(
        modifier = modifier
            .offset { IntOffset(leftPx.roundToInt(), topPx.roundToInt()) }
            .layout { measurable, _ ->
                val w = widthPx.roundToInt().coerceAtLeast(1)
                val h = heightPx.roundToInt().coerceAtLeast(1)
                val placeable = measurable.measure(Constraints.fixed(w, h))
                layout(w, h) {
                    placeable.place(0, 0)
                }
            }
            .graphicsLayer {
                alpha = if (p > 0.01f) 1f else enterP
            }
            .shadow(
                elevation = elevationDp,
                shape = shape,
                ambientColor = if (isDark) Color.Black.copy(alpha = 0.65f) else Color(0xFF283460).copy(alpha = 0.22f),
                spotColor = if (isDark) Color(0xFF3E4B9E).copy(alpha = 0.35f) else Color(0xFF4757E6).copy(alpha = 0.20f)
            )
            .clip(shape),
        contentAlignment = Alignment.TopCenter
    ) {
        // 1. Live GPU backdrop blur when resting as the frosted mini-player pill
        if (canHardwareBlur && backdropLayer != null && blurAlpha > 0.01f) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .graphicsLayer {
                        alpha = blurAlpha
                        renderEffect = BlurEffect(blurPx, blurPx, TileMode.Clamp)
                    }
                    .drawBehind {
                        translate(left = -leftPx, top = -topPx) {
                            drawLayer(backdropLayer)
                        }
                    }
            )
        }

        // 2. Unified morphing surface fill + obsidian ambient glows + fading liquid-glass sheen & rim
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(surfaceColor)
                .drawBehind {
                    if (glowAlpha > 0.005f) {
                        drawRect(
                            brush = Brush.radialGradient(
                                colors = listOf(primary.copy(alpha = 0.24f * glowAlpha), Color.Transparent),
                                center = Offset(size.width * 0.2f, size.height * 0.14f),
                                radius = size.width * 0.95f
                            )
                        )
                        drawRect(
                            brush = Brush.radialGradient(
                                colors = listOf(secondary.copy(alpha = 0.20f * glowAlpha), Color.Transparent),
                                center = Offset(size.width * 0.85f, size.height * 0.55f),
                                radius = size.width * 0.9f
                            )
                        )
                    }
                }
        )

        if (sheenAlpha > 0.01f) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .graphicsLayer { alpha = sheenAlpha }
                    .background(sheenBrush)
            )
        }

        if (borderAlpha > 0.01f) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .graphicsLayer { alpha = borderAlpha }
                    .border(width = CastBeamGlassStyle.BorderWidth, brush = borderBrush, shape = shape)
            )
        }

        // 3. Full-screen player measured at full root size & top-aligned inside the expanding clip (zero relayout jitter)
        if (shouldMountFullPlayer) {
            Box(
                modifier = Modifier
                    .layout { measurable, constraints ->
                        val placeable = measurable.measure(Constraints.fixed(rootWInt, rootHInt))
                        layout(constraints.maxWidth, constraints.maxHeight) {
                            placeable.place((constraints.maxWidth - rootWInt) / 2, 0)
                        }
                    }
                    .graphicsLayer {
                        alpha = fullAlpha
                        scaleX = fullScale
                        scaleY = fullScale
                        translationY = fullTranslateY
                        transformOrigin = TransformOrigin(0.5f, 0.12f)
                    }
                    .then(
                        if (fullAlpha < 0.15f) Modifier.clearAndSetSemantics {} else Modifier
                    )
            ) {
                NowPlayingOverlay(
                    engine = engine,
                    onCollapse = onCollapse,
                    onSwitchDevice = onSwitchDevice,
                    onTogglePlayPause = onTogglePlayPause,
                    onStop = onStop,
                    onSeekTo = onSeekTo,
                    onSeekBy = onSeekBy,
                    onSelectAudioTrack = onSelectAudioTrack,
                    onSelectSubtitleTrack = onSelectSubtitleTrack,
                    onAttachLocalVideo = onAttachLocalVideo,
                    onDetachLocalVideo = onDetachLocalVideo,
                    onDragStart = onFullDragStart,
                    onVerticalDrag = onVerticalDrag,
                    onDragEnd = onFullDragEnd,
                    isDraggingSheet = isDraggingSheet,
                    drawBackdrop = false
                )
            }
        }

        // 4. Mini-player chrome anchored at the top of the same unified surface
        if (shouldMountMiniChrome) {
            val miniInteractive = !showFullPlayer && p < 0.30f
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .wrapContentHeight(align = Alignment.Top, unbounded = true)
                    .draggable(
                        enabled = !showFullPlayer || isDraggingFromMini,
                        state = miniDragState,
                        orientation = Orientation.Vertical,
                        onDragStarted = { onMiniDragStart() },
                        onDragStopped = { velocity -> onMiniDragEnd(velocity) }
                    )
                    .then(
                        if (miniInteractive) {
                            Modifier
                                .clickable(onClick = onExpand)
                                .testTag("mini_player_bar")
                        } else {
                            Modifier.clearAndSetSemantics {}
                        }
                    )
                    .graphicsLayer {
                        alpha = miniAlpha
                        translationY = miniTranslateY
                        scaleX = miniScale
                        scaleY = miniScale
                        transformOrigin = TransformOrigin(0.5f, 0f)
                    }
                    .onGloballyPositioned { coords ->
                        if (p < 0.001f && !showFullPlayer && coords.size.height > 0) {
                            onMiniMeasuredHeightPx(coords.size.height.toFloat())
                        }
                    }
            ) {
                MiniPlayerContent(
                    engine = engine,
                    onTogglePlayPause = onTogglePlayPause,
                    onStop = onStop
                )
            }
        }
    }
}
