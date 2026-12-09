package com.example.ui.theme

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.example.data.AppThemePreset

private const val THEME_ANIM_MS = 320

val KomaShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun KomaTLTheme(
    themePreset: AppThemePreset = AppThemePreset.CRIMSON_INK,
    content: @Composable () -> Unit
) {
    val target = paletteFor(themePreset)
    val animSpec = tween<Color>(durationMillis = THEME_ANIM_MS)

    val background by animateColorAsState(target.background, animSpec, label = "ThemeBackground")
    val surface by animateColorAsState(target.surface, animSpec, label = "ThemeSurface")
    val surfaceVariant by animateColorAsState(target.surfaceVariant, animSpec, label = "ThemeSurfaceVariant")
    val surfaceElevated by animateColorAsState(target.surfaceElevated, animSpec, label = "ThemeSurfaceElevated")
    val navSurface by animateColorAsState(target.navSurface, animSpec, label = "ThemeNavSurface")
    val border by animateColorAsState(target.border, animSpec, label = "ThemeBorder")
    val borderSubtle by animateColorAsState(target.borderSubtle, animSpec, label = "ThemeBorderSubtle")
    val primary by animateColorAsState(target.primary, animSpec, label = "ThemePrimary")
    val onPrimary by animateColorAsState(target.onPrimary, animSpec, label = "ThemeOnPrimary")
    val primaryContainer by animateColorAsState(target.primaryContainer, animSpec, label = "ThemePrimaryContainer")
    val onPrimaryContainer by animateColorAsState(target.onPrimaryContainer, animSpec, label = "ThemeOnPrimaryContainer")
    val secondary by animateColorAsState(target.secondary, animSpec, label = "ThemeSecondary")
    val onSecondary by animateColorAsState(target.onSecondary, animSpec, label = "ThemeOnSecondary")
    val secondaryContainer by animateColorAsState(target.secondaryContainer, animSpec, label = "ThemeSecondaryContainer")
    val onSecondaryContainer by animateColorAsState(target.onSecondaryContainer, animSpec, label = "ThemeOnSecondaryContainer")
    val textPrimary by animateColorAsState(target.textPrimary, animSpec, label = "ThemeTextPrimary")
    val textMuted by animateColorAsState(target.textMuted, animSpec, label = "ThemeTextMuted")

    val animatedPalette = KomaThemePalette(
        background = background,
        surface = surface,
        surfaceVariant = surfaceVariant,
        surfaceElevated = surfaceElevated,
        navSurface = navSurface,
        border = border,
        borderSubtle = borderSubtle,
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = primaryContainer,
        onPrimaryContainer = onPrimaryContainer,
        secondary = secondary,
        onSecondary = onSecondary,
        secondaryContainer = secondaryContainer,
        onSecondaryContainer = onSecondaryContainer,
        textPrimary = textPrimary,
        textMuted = textMuted,
        isAmoled = target.isAmoled
    )

    val colorScheme = darkColorScheme(
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = primaryContainer,
        onPrimaryContainer = onPrimaryContainer,
        secondary = secondary,
        onSecondary = onSecondary,
        secondaryContainer = secondaryContainer,
        onSecondaryContainer = onSecondaryContainer,
        tertiary = secondary,
        onTertiary = onSecondary,
        tertiaryContainer = secondaryContainer,
        onTertiaryContainer = onSecondaryContainer,
        background = background,
        onBackground = textPrimary,
        surface = surface,
        onSurface = textPrimary,
        surfaceVariant = surfaceVariant,
        onSurfaceVariant = textMuted,
        surfaceContainerLowest = background,
        surfaceContainerLow = surface,
        surfaceContainer = surface,
        surfaceContainerHigh = surfaceVariant,
        surfaceContainerHighest = surfaceElevated,
        outline = border,
        outlineVariant = borderSubtle,
        error = CoralError,
        onError = Color(0xFFFFFFFF),
        errorContainer = CoralErrorContainer,
        onErrorContainer = Color(0xFFFFD1D9)
    )

    CompositionLocalProvider(
        LocalKomaThemeColors provides animatedPalette,
        LocalAppThemePreset provides themePreset
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = KomaTypography,
            shapes = KomaShapes,
            content = content
        )
    }
}
