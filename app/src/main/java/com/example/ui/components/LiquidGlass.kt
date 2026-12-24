package com.example.ui.components

import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.MainTab
import com.example.ui.theme.AmbientGlowIceDark
import com.example.ui.theme.AmbientGlowIceLight
import com.example.ui.theme.AmbientGlowIrisDark
import com.example.ui.theme.AmbientGlowIrisLight
import com.example.ui.theme.AmbientGlowOrchidDark
import com.example.ui.theme.AmbientGlowOrchidLight
import com.example.ui.theme.LocalIsDarkTheme

/**
 * Soft atmospheric radial mesh backdrop behind CastBeam screens so frosted
 * cards and the liquid-glass bottom dock refract rich color depth.
 */
@Composable
fun AmbientMeshBackdrop(
    modifier: Modifier = Modifier
) {
    val isDark = LocalIsDarkTheme.current
    val base = MaterialTheme.colorScheme.background
    val iris = if (isDark) AmbientGlowIrisDark.copy(alpha = 0.22f) else AmbientGlowIrisLight.copy(alpha = 0.28f)
    val orchid = if (isDark) AmbientGlowOrchidDark.copy(alpha = 0.17f) else AmbientGlowOrchidLight.copy(alpha = 0.22f)
    val ice = if (isDark) AmbientGlowIceDark.copy(alpha = 0.12f) else AmbientGlowIceLight.copy(alpha = 0.18f)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(base)
            .drawBehind {
                val w = size.width
                val h = size.height
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(iris, Color.Transparent),
                        center = Offset(w * 0.12f, h * 0.08f),
                        radius = w * 0.95f
                    )
                )
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(orchid, Color.Transparent),
                        center = Offset(w * 0.92f, h * 0.42f),
                        radius = w * 0.85f
                    )
                )
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(ice, Color.Transparent),
                        center = Offset(w * 0.35f, h * 0.94f),
                        radius = w * 0.95f
                    )
                )
            }
    )
}

/**
 * Shared liquid-glass surface tokens matching the floating bottom navigation dock
 * so top-bar controls and the mini player share identical tint, blur, sheen, and rim styling.
 */
object CastBeamGlassStyle {
    val BlurRadius: Dp = 22.dp
    val Elevation: Dp = 12.dp
    const val SheenStrength: Float = 0.22f
    const val BorderStrength: Float = 0.35f
    val BorderWidth: Dp = 0.75.dp

    fun tintColor(isDark: Boolean, canHardwareBlur: Boolean): Color = if (isDark) {
        Color(0xFF101524).copy(alpha = if (canHardwareBlur) 0.56f else 0.84f)
    } else {
        if (canHardwareBlur) Color(0xFFFFFFFF).copy(alpha = 0.60f)
        else Color(0xFFF6F8FE).copy(alpha = 0.88f)
    }

    fun sheenBrush(isDark: Boolean, strength: Float = SheenStrength): Brush {
        val clamped = strength.coerceIn(0f, 1.5f)
        return Brush.verticalGradient(
            colors = if (isDark) {
                listOf(
                    Color.White.copy(alpha = 0.14f * clamped),
                    Color.White.copy(alpha = 0.03f * clamped),
                    Color.Transparent
                )
            } else {
                listOf(
                    Color.White.copy(alpha = 0.65f * clamped),
                    Color.White.copy(alpha = 0.18f * clamped),
                    Color.Transparent
                )
            }
        )
    }

    fun borderBrush(
        isDark: Boolean,
        borderAccent: Color? = null,
        strength: Float = BorderStrength
    ): Brush {
        val clamped = strength.coerceIn(0f, 1.5f)
        val topLeft = borderAccent?.copy(alpha = 0.65f * clamped)
            ?: if (isDark) Color.White.copy(alpha = 0.28f * clamped) else Color.White.copy(alpha = 0.92f * clamped)
        val mid = borderAccent?.copy(alpha = 0.22f * clamped)
            ?: if (isDark) Color.White.copy(alpha = 0.08f * clamped) else Color(0xFF9AA8CC).copy(alpha = 0.34f * clamped)
        val bottomRight = borderAccent?.copy(alpha = 0.38f * clamped)
            ?: if (isDark) Color(0xFF8B9CFF).copy(alpha = 0.22f * clamped) else Color(0xFF6B7BFF).copy(alpha = 0.22f * clamped)
        return Brush.linearGradient(colors = listOf(topLeft, mid, bottomRight))
    }
}

/**
 * Frosted liquid-glass container using real Android 12+ RenderEffect backdrop blur
 * when [backdropLayer] is provided and [blurEnabled] is true, with a specular
 * curved-glass rim highlight and graceful translucent fallback on older devices
 * or above hardware WebViews.
 */
@Composable
fun LiquidGlassSurface(
    shape: Shape,
    modifier: Modifier = Modifier,
    backdropLayer: GraphicsLayer? = null,
    rootOriginInWindow: Offset = Offset.Zero,
    blurEnabled: Boolean = true,
    blurRadius: Dp = 26.dp,
    elevation: Dp = 18.dp,
    tintOverride: Color? = null,
    borderAccent: Color? = null,
    sheenStrength: Float = 1f,
    borderStrength: Float = 1f,
    borderWidth: Dp = 1.dp,
    content: @Composable BoxScope.() -> Unit
) {
    val isDark = LocalIsDarkTheme.current
    val density = LocalDensity.current
    val blurPx = with(density) { blurRadius.toPx() }
    val canHardwareBlur = blurEnabled && backdropLayer != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    var myPosInRoot by remember { mutableStateOf(Offset.Zero) }
    val deltaX = myPosInRoot.x - rootOriginInWindow.x
    val deltaY = myPosInRoot.y - rootOriginInWindow.y

    val baseTint = tintOverride ?: CastBeamGlassStyle.tintColor(isDark, canHardwareBlur)
    val sheenBrush = remember(isDark, sheenStrength) {
        CastBeamGlassStyle.sheenBrush(isDark, sheenStrength)
    }
    val borderBrush = remember(isDark, borderAccent, borderStrength) {
        CastBeamGlassStyle.borderBrush(isDark, borderAccent, borderStrength)
    }

    Box(
        modifier = modifier
            .onGloballyPositioned { coords ->
                myPosInRoot = coords.positionInRoot()
            }
            .shadow(
                elevation = elevation,
                shape = shape,
                ambientColor = if (isDark) Color(0xFF000000).copy(alpha = 0.65f) else Color(0xFF283460).copy(alpha = 0.22f),
                spotColor = if (isDark) Color(0xFF3E4B9E).copy(alpha = 0.35f) else Color(0xFF4757E6).copy(alpha = 0.20f)
            )
            .clip(shape)
    ) {
        // Real GPU backdrop blur layer (clipped cleanly by parent pill)
        if (canHardwareBlur && backdropLayer != null) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .graphicsLayer {
                        renderEffect = BlurEffect(blurPx, blurPx, TileMode.Clamp)
                    }
                    .drawBehind {
                        translate(left = -deltaX, top = -deltaY) {
                            drawLayer(backdropLayer)
                        }
                    }
            )
        }

        // Translucent frosted glass tint + internal specular liquid sheen
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(baseTint)
                .background(sheenBrush)
                .border(width = borderWidth, brush = borderBrush, shape = shape)
        )

        // Sharp unblurred foreground content
        content()
    }
}

/**
 * Floating Liquid-Glass bottom navigation dock with a spring-animated gliding
 * active capsule pill and full gesture-bar safe-area insets.
 */
@Composable
fun LiquidGlassBottomBar(
    activeTab: MainTab,
    onSelectTab: (MainTab) -> Unit,
    tabIcon: @Composable (MainTab, Boolean) -> Unit,
    tabLabel: @Composable (MainTab) -> String,
    backdropLayer: GraphicsLayer?,
    rootOriginInWindow: Offset,
    blurEnabled: Boolean,
    modifier: Modifier = Modifier
) {
    val isDark = LocalIsDarkTheme.current
    val tabs = MainTab.entries
    val selectedIndex = tabs.indexOf(activeTab).coerceAtLeast(0)
    val dockShape = CircleShape
    val activePillShape = CircleShape

    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        LiquidGlassSurface(
            shape = dockShape,
            backdropLayer = backdropLayer,
            rootOriginInWindow = rootOriginInWindow,
            blurEnabled = blurEnabled,
            blurRadius = CastBeamGlassStyle.BlurRadius,
            elevation = CastBeamGlassStyle.Elevation,
            sheenStrength = CastBeamGlassStyle.SheenStrength,
            borderStrength = CastBeamGlassStyle.BorderStrength,
            borderWidth = CastBeamGlassStyle.BorderWidth,
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
        ) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(5.dp)
            ) {
                val tabWidth = maxWidth / tabs.size
                val indicatorOffset by animateDpAsState(
                    targetValue = tabWidth * selectedIndex,
                    animationSpec = spring(
                        dampingRatio = 0.78f,
                        stiffness = Spring.StiffnessMediumLow
                    ),
                    label = "glass_nav_pill_offset"
                )

                // Gliding full-pill active tab highlight
                Box(
                    modifier = Modifier
                        .offset(x = indicatorOffset)
                        .width(tabWidth)
                        .fillMaxHeight()
                        .clip(activePillShape)
                        .background(
                            Brush.verticalGradient(
                                colors = if (isDark) {
                                    listOf(
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.30f),
                                        MaterialTheme.colorScheme.secondary.copy(alpha = 0.16f)
                                    )
                                } else {
                                    listOf(
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.18f),
                                        MaterialTheme.colorScheme.secondary.copy(alpha = 0.10f)
                                    )
                                }
                            )
                        )
                        .border(
                            width = 0.75.dp,
                            brush = Brush.verticalGradient(
                                colors = if (isDark) {
                                    listOf(
                                        Color.White.copy(alpha = 0.11f),
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                                    )
                                } else {
                                    listOf(
                                        Color.White.copy(alpha = 0.36f),
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                                    )
                                }
                            ),
                            shape = activePillShape
                        )
                )

                // Tab buttons
                Row(
                    modifier = Modifier.fillMaxSize(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    tabs.forEach { tab ->
                        val selected = tab == activeTab
                        val contentColor by animateColorAsState(
                            targetValue = if (selected) {
                                if (isDark) Color(0xFFF6F8FF) else MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            animationSpec = tween(180),
                            label = "glass_tab_color"
                        )
                        val iconScale by animateFloatAsState(
                            targetValue = if (selected) 1.08f else 1f,
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                stiffness = Spring.StiffnessMedium
                            ),
                            label = "glass_tab_scale"
                        )

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(activePillShape)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = ripple(bounded = true, color = MaterialTheme.colorScheme.primary),
                                    onClick = { onSelectTab(tab) }
                                )
                                .testTag("nav_tab_${tab.name.lowercase()}"),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Box(modifier = Modifier.scale(iconScale)) {
                                androidx.compose.runtime.CompositionLocalProvider(
                                    androidx.compose.material3.LocalContentColor provides contentColor
                                ) {
                                    tabIcon(tab, selected)
                                }
                            }
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = tabLabel(tab),
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 11.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    letterSpacing = 0.1.sp
                                ),
                                color = contentColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Translucent glass-styled floating card used for cohesive modern hierarchy.
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(24.dp),
    accentBorder: Color? = null,
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit
) {
    val isDark = LocalIsDarkTheme.current
    val fillBrush = remember(isDark) {
        if (isDark) {
            Brush.verticalGradient(
                colors = listOf(
                    Color(0xFF1A2236).copy(alpha = 0.72f),
                    Color(0xFF111626).copy(alpha = 0.66f)
                )
            )
        } else {
            Brush.verticalGradient(
                colors = listOf(
                    Color(0xFFFFFFFF).copy(alpha = 0.88f),
                    Color(0xFFF3F6FD).copy(alpha = 0.80f)
                )
            )
        }
    }
    val strokeBrush = remember(isDark, accentBorder) {
        if (accentBorder != null) {
            Brush.linearGradient(
                colors = listOf(accentBorder.copy(alpha = 0.70f), accentBorder.copy(alpha = 0.26f))
            )
        } else if (isDark) {
            Brush.linearGradient(
                colors = listOf(
                    Color.White.copy(alpha = 0.14f),
                    Color.White.copy(alpha = 0.04f)
                )
            )
        } else {
            Brush.linearGradient(
                colors = listOf(
                    Color.White.copy(alpha = 0.95f),
                    Color(0xFFC5CEE3).copy(alpha = 0.50f)
                )
            )
        }
    }

    val clickableMod = if (onClick != null) {
        Modifier.clickable(onClick = onClick)
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .clip(shape)
            .background(fillBrush)
            .border(width = 1.dp, brush = strokeBrush, shape = shape)
            .then(clickableMod),
        content = content
    )
}

