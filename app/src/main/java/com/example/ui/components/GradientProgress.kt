package com.example.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Rounded horizontal progress bar matching the CastBeam Library resume bar gradient.
 */
@Composable
fun GradientProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
    height: Dp = 5.dp,
    shape: Shape = CircleShape,
    trackColor: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
    startColor: Color = MaterialTheme.colorScheme.primary,
    endColor: Color = MaterialTheme.colorScheme.secondary
) {
    val clamped = progress.coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(shape)
            .background(trackColor)
    ) {
        if (clamped > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(clamped)
                    .fillMaxHeight()
                    .clip(shape)
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(startColor, endColor)
                        )
                    )
            )
        }
    }
}

/**
 * Indeterminate sweeping progress bar matching the Library resume bar gradient.
 */
@Composable
fun GradientIndeterminateProgressBar(
    modifier: Modifier = Modifier,
    height: Dp = 5.dp,
    shape: Shape = CircleShape,
    trackColor: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
    startColor: Color = MaterialTheme.colorScheme.primary,
    endColor: Color = MaterialTheme.colorScheme.secondary
) {
    val infiniteTransition = rememberInfiniteTransition(label = "gradient_indeterminate")
    val sweep by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "gradient_indeterminate_sweep"
    )

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(shape)
    ) {
        val radius = size.height / 2f
        if (trackColor.alpha > 0f) {
            drawRoundRect(
                color = trackColor,
                cornerRadius = CornerRadius(radius, radius)
            )
        }

        val segmentWidth = (size.width * 0.42f).coerceAtLeast(size.height * 2f)
        val travel = size.width + segmentWidth
        val left = -segmentWidth + sweep * travel
        val clampedLeft = left.coerceAtLeast(0f)
        val clampedRight = (left + segmentWidth).coerceAtMost(size.width)
        val visibleWidth = (clampedRight - clampedLeft).coerceAtLeast(0f)

        if (visibleWidth > 0f) {
            drawRoundRect(
                brush = Brush.horizontalGradient(
                    colors = listOf(startColor, endColor),
                    startX = left,
                    endX = left + segmentWidth
                ),
                topLeft = Offset(clampedLeft, 0f),
                size = Size(visibleWidth, size.height),
                cornerRadius = CornerRadius(radius, radius)
            )
        }
    }
}

/**
 * Interactive Material 3 slider whose active track renders the CastBeam primary -> secondary gradient.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GradientSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onValueChangeFinished: (() -> Unit)? = null,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    startColor: Color = MaterialTheme.colorScheme.primary,
    endColor: Color = MaterialTheme.colorScheme.secondary,
    inactiveTrackColor: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
    trackHeight: Dp = 5.dp
) {
    val interactionSource = remember { MutableInteractionSource() }
    val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(1e-6f)
    val fraction = ((value - valueRange.start) / span).coerceIn(0f, 1f)
    val activeStart = if (enabled) startColor else startColor.copy(alpha = 0.38f)
    val activeEnd = if (enabled) endColor else endColor.copy(alpha = 0.38f)
    val thumbTint = lerp(startColor, endColor, fraction)
    val sliderColors = SliderDefaults.colors(
        thumbColor = thumbTint,
        disabledThumbColor = thumbTint.copy(alpha = 0.38f),
        activeTrackColor = activeStart,
        inactiveTrackColor = inactiveTrackColor
    )

    Slider(
        value = value,
        onValueChange = onValueChange,
        onValueChangeFinished = onValueChangeFinished,
        valueRange = valueRange,
        enabled = enabled,
        interactionSource = interactionSource,
        colors = sliderColors,
        thumb = {
            SliderDefaults.Thumb(
                interactionSource = interactionSource,
                colors = sliderColors,
                enabled = enabled
            )
        },
        track = { sliderState ->
            val stateSpan = (sliderState.valueRange.endInclusive - sliderState.valueRange.start)
                .coerceAtLeast(1e-6f)
            val stateFraction = ((sliderState.value - sliderState.valueRange.start) / stateSpan)
                .coerceIn(0f, 1f)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(trackHeight)
                    .clip(CircleShape)
                    .background(inactiveTrackColor),
                contentAlignment = Alignment.CenterStart
            ) {
                if (stateFraction > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(stateFraction)
                            .fillMaxHeight()
                            .clip(CircleShape)
                            .background(
                                Brush.horizontalGradient(
                                    colors = listOf(activeStart, activeEnd)
                                )
                            )
                    )
                }
            }
        },
        modifier = modifier
    )
}
