package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val KomaAuroraGlassColorScheme = darkColorScheme(
    primary = AuroraTeal,
    onPrimary = Color(0xFF03221F),
    primaryContainer = AuroraTealContainer,
    onPrimaryContainer = OnAuroraTealContainer,
    secondary = AuroraSky,
    onSecondary = Color(0xFF051C2B),
    secondaryContainer = AuroraSkyContainer,
    onSecondaryContainer = Color(0xFFBAE6FD),
    tertiary = AuroraRose,
    onTertiary = Color(0xFF2B081B),
    tertiaryContainer = AuroraRoseContainer,
    onTertiaryContainer = Color(0xFFFBCFE8),
    background = AbyssalBackground,
    onBackground = InkPrimary,
    surface = GlassSurface,
    onSurface = InkPrimary,
    surfaceVariant = GlassSurfaceElevated,
    onSurfaceVariant = InkSecondary,
    surfaceContainerLowest = AbyssalBackground,
    surfaceContainerLow = AbyssalDeep,
    surfaceContainer = GlassSurface,
    surfaceContainerHigh = GlassSurfaceElevated,
    surfaceContainerHighest = GlassSurfaceHighest,
    outline = GlassBorderBright,
    outlineVariant = GlassBorderSoft,
    error = CoralError,
    onError = Color(0xFF2C0610),
    errorContainer = CoralErrorContainer,
    onErrorContainer = Color(0xFFFFD1D9)
)

val KomaShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun KomaTLTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = KomaAuroraGlassColorScheme,
        typography = KomaTypography,
        shapes = KomaShapes,
        content = content
    )
}
