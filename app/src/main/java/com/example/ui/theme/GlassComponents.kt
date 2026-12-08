package com.example.ui.theme

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Full-screen luminous midnight backdrop with softly drifting Aurora Teal, Electric Sky,
 * and subtle Sakura Rose ambient orbs so translucent frosted-glass cards visibly glow.
 */
@Composable
fun AuroraGlassBackdrop(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    val infiniteTransition = rememberInfiniteTransition(label = "AuroraDrift")
    val drift by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 12_000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "AuroraOrbDrift"
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color(0xFF071020),
                        AbyssalBackground,
                        Color(0xFF050A14)
                    )
                )
            )
            .drawBehind {
                // Top-right luminous Aurora Teal orb
                val tealCenter = Offset(
                    x = size.width * (0.86f - 0.10f * drift),
                    y = size.height * (0.09f + 0.05f * drift)
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            AuroraTeal.copy(alpha = 0.24f),
                            AuroraTeal.copy(alpha = 0.07f),
                            Color.Transparent
                        ),
                        center = tealCenter,
                        radius = size.width * 0.85f
                    ),
                    radius = size.width * 0.85f,
                    center = tealCenter
                )

                // Mid-left Electric Sky orb
                val skyCenter = Offset(
                    x = size.width * (0.10f + 0.08f * drift),
                    y = size.height * (0.44f - 0.06f * drift)
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            AuroraSky.copy(alpha = 0.19f),
                            AuroraSky.copy(alpha = 0.05f),
                            Color.Transparent
                        ),
                        center = skyCenter,
                        radius = size.width * 0.78f
                    ),
                    radius = size.width * 0.78f,
                    center = skyCenter
                )

                // Bottom-right subtle Sakura Rose ambient glow
                val roseCenter = Offset(
                    x = size.width * (0.80f - 0.06f * drift),
                    y = size.height * (0.86f - 0.04f * drift)
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            AuroraRose.copy(alpha = 0.14f),
                            AuroraRose.copy(alpha = 0.03f),
                            Color.Transparent
                        ),
                        center = roseCenter,
                        radius = size.width * 0.70f
                    ),
                    radius = size.width * 0.70f,
                    center = roseCenter
                )
            },
        content = content
    )
}

/**
 * Translucent frosted glass panel with subtle top sheen and specular gradient border.
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(22.dp),
    containerColor: Color = GlassSurface,
    accentBorderColor: Color? = null,
    borderWidth: Dp = 1.dp,
    contentPadding: Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    val borderBrush = if (accentBorderColor != null) {
        Brush.linearGradient(
            colors = listOf(
                accentBorderColor.copy(alpha = 0.75f),
                accentBorderColor.copy(alpha = 0.25f)
            )
        )
    } else {
        Brush.linearGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.22f),
                Color.White.copy(alpha = 0.08f),
                Color.White.copy(alpha = 0.04f)
            )
        )
    }

    val sheenBrush = Brush.verticalGradient(
        colors = listOf(
            Color.White.copy(alpha = 0.09f),
            Color.White.copy(alpha = 0.02f),
            Color.Transparent
        )
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(containerColor)
            .background(sheenBrush)
            .border(BorderStroke(borderWidth, borderBrush), shape)
            .padding(contentPadding),
        content = content
    )
}

/**
 * Specular glass border brush for buttons, dialogs, chips, and floating docks.
 */
fun glassBorderBrush(accentColor: Color? = null): Brush {
    return if (accentColor != null) {
        Brush.linearGradient(
            colors = listOf(
                accentColor.copy(alpha = 0.72f),
                accentColor.copy(alpha = 0.24f)
            )
        )
    } else {
        Brush.linearGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.24f),
                Color.White.copy(alpha = 0.06f)
            )
        )
    }
}
