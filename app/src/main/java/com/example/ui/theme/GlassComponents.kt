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
import androidx.compose.material3.MaterialTheme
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
 * Full-screen themed backdrop using the active KomaThemePalette.
 * Crimson Ink & Obsidian Blue add subtle atmospheric accent glow over the dark canvas;
 * AMOLED Ghost keeps pure #000000 OLED black with zero glow bleed.
 */
@Composable
fun AuroraGlassBackdrop(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    val palette = LocalKomaThemeColors.current
    val infiniteTransition = rememberInfiniteTransition(label = "ThemeAmbientDrift")
    val drift by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 14_000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "ThemeOrbDrift"
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(palette.background)
            .drawBehind {
                if (!palette.isAmoled) {
                    val topOrbCenter = Offset(
                        x = size.width * (0.85f - 0.08f * drift),
                        y = size.height * (0.07f + 0.04f * drift)
                    )
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                palette.primary.copy(alpha = 0.13f),
                                palette.primary.copy(alpha = 0.03f),
                                Color.Transparent
                            ),
                            center = topOrbCenter,
                            radius = size.width * 0.80f
                        ),
                        radius = size.width * 0.80f,
                        center = topOrbCenter
                    )

                    val midOrbCenter = Offset(
                        x = size.width * (0.12f + 0.06f * drift),
                        y = size.height * (0.50f - 0.05f * drift)
                    )
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                palette.secondary.copy(alpha = 0.08f),
                                palette.secondary.copy(alpha = 0.02f),
                                Color.Transparent
                            ),
                            center = midOrbCenter,
                            radius = size.width * 0.72f
                        ),
                        radius = size.width * 0.72f,
                        center = midOrbCenter
                    )
                }
            },
        content = content
    )
}

/**
 * Elevated opaque themed card with crisp themed border and whisper-subtle top edge sheen.
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(22.dp),
    containerColor: Color = MaterialTheme.colorScheme.surface,
    accentBorderColor: Color? = null,
    borderWidth: Dp = 1.dp,
    contentPadding: Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    val palette = LocalKomaThemeColors.current
    val borderBrush = if (accentBorderColor != null) {
        Brush.linearGradient(
            colors = listOf(
                accentBorderColor.copy(alpha = 0.80f),
                accentBorderColor.copy(alpha = 0.32f)
            )
        )
    } else {
        Brush.linearGradient(
            colors = listOf(
                palette.border,
                palette.borderSubtle
            )
        )
    }

    val sheenAlpha = if (palette.isAmoled) 0.025f else 0.045f
    val sheenBrush = Brush.verticalGradient(
        colors = listOf(
            Color.White.copy(alpha = sheenAlpha),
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
 * Themed border brush for buttons, dialogs, chips, and floating docks.
 */
@Composable
fun glassBorderBrush(accentColor: Color? = null): Brush {
    val palette = LocalKomaThemeColors.current
    return if (accentColor != null) {
        Brush.linearGradient(
            colors = listOf(
                accentColor.copy(alpha = 0.78f),
                accentColor.copy(alpha = 0.30f)
            )
        )
    } else {
        Brush.linearGradient(
            colors = listOf(
                palette.border,
                palette.borderSubtle
            )
        )
    }
}
