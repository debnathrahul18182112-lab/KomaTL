package com.example.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color
import com.example.data.AppThemePreset

@Immutable
data class KomaThemePalette(
    val background: Color,
    val surface: Color,
    val surfaceVariant: Color,
    val surfaceElevated: Color,
    val navSurface: Color,
    val border: Color,
    val borderSubtle: Color,
    val primary: Color,
    val onPrimary: Color,
    val primaryContainer: Color,
    val onPrimaryContainer: Color,
    val secondary: Color,
    val onSecondary: Color,
    val secondaryContainer: Color,
    val onSecondaryContainer: Color,
    val textPrimary: Color,
    val textMuted: Color,
    val isAmoled: Boolean
)

// 1. Crimson Ink (Default)
val CrimsonInkPalette = KomaThemePalette(
    background = Color(0xFF09090B),
    surface = Color(0xFF141418),
    surfaceVariant = Color(0xFF1C1C22),
    surfaceElevated = Color(0xFF1C1C22),
    navSurface = Color(0xF5111116),
    border = Color(0xFF27272F),
    borderSubtle = Color(0xFF1E1E26),
    primary = Color(0xFFFF2E54),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF33111A),
    onPrimaryContainer = Color(0xFFFFD6DE),
    secondary = Color(0xFFFF6B86),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFF2A141C),
    onSecondaryContainer = Color(0xFFFFDCE3),
    textPrimary = Color(0xFFF5F5F7),
    textMuted = Color(0xFF9A9AA6),
    isAmoled = false
)

// 2. Obsidian Blue
val ObsidianBluePalette = KomaThemePalette(
    background = Color(0xFF090C14),
    surface = Color(0xFF121826),
    surfaceVariant = Color(0xFF1A2336),
    surfaceElevated = Color(0xFF1A2336),
    navSurface = Color(0xF50F1522),
    border = Color(0xFF24324D),
    borderSubtle = Color(0xFF1C2740),
    primary = Color(0xFF3B82F6),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF162B52),
    onPrimaryContainer = Color(0xFFDBEAFE),
    secondary = Color(0xFF60A5FA),
    onSecondary = Color(0xFF07162E),
    secondaryContainer = Color(0xFF162542),
    onSecondaryContainer = Color(0xFFBFDBFE),
    textPrimary = Color(0xFFF1F5FF),
    textMuted = Color(0xFF8FA3C4),
    isAmoled = false
)

// 3. AMOLED Ghost
val AmoledGhostPalette = KomaThemePalette(
    background = Color(0xFF000000),
    surface = Color(0xFF111111),
    surfaceVariant = Color(0xFF1A1A1A),
    surfaceElevated = Color(0xFF1A1A1A),
    navSurface = Color(0xFA0C0C0C),
    border = Color(0xFF2A2A2A),
    borderSubtle = Color(0xFF1E1E1E),
    primary = Color(0xFFFFFFFF),
    onPrimary = Color(0xFF000000),
    primaryContainer = Color(0xFF242424),
    onPrimaryContainer = Color(0xFFFAFAFA),
    secondary = Color(0xFFD4D4D8),
    onSecondary = Color(0xFF000000),
    secondaryContainer = Color(0xFF1F1F1F),
    onSecondaryContainer = Color(0xFFE4E4E7),
    textPrimary = Color(0xFFFAFAFA),
    textMuted = Color(0xFF8E8E93),
    isAmoled = true
)

fun paletteFor(preset: AppThemePreset): KomaThemePalette = when (preset) {
    AppThemePreset.CRIMSON_INK -> CrimsonInkPalette
    AppThemePreset.OBSIDIAN_BLUE -> ObsidianBluePalette
    AppThemePreset.AMOLED_GHOST -> AmoledGhostPalette
}

val LocalKomaThemeColors = compositionLocalOf { CrimsonInkPalette }
val LocalAppThemePreset = compositionLocalOf { AppThemePreset.CRIMSON_INK }

// Dynamic theme-aware tokens so every screen smoothly follows the active animated palette
val AbyssalBackground: Color
    @Composable
    @ReadOnlyComposable
    get() = LocalKomaThemeColors.current.background

val GlassSurface: Color
    @Composable
    @ReadOnlyComposable
    get() = LocalKomaThemeColors.current.surface

val GlassSurfaceElevated: Color
    @Composable
    @ReadOnlyComposable
    get() = LocalKomaThemeColors.current.surfaceVariant

val GlassSurfaceHighest: Color
    @Composable
    @ReadOnlyComposable
    get() = LocalKomaThemeColors.current.surfaceElevated

val GlassNavSurface: Color
    @Composable
    @ReadOnlyComposable
    get() = LocalKomaThemeColors.current.navSurface

val GlassBorderBright: Color
    @Composable
    @ReadOnlyComposable
    get() = LocalKomaThemeColors.current.border

val GlassBorderSoft: Color
    @Composable
    @ReadOnlyComposable
    get() = LocalKomaThemeColors.current.border

val GlassBorderSubtle: Color
    @Composable
    @ReadOnlyComposable
    get() = LocalKomaThemeColors.current.borderSubtle

val AuroraTeal: Color
    @Composable
    @ReadOnlyComposable
    get() = LocalKomaThemeColors.current.primary

val AuroraSky: Color
    @Composable
    @ReadOnlyComposable
    get() = LocalKomaThemeColors.current.secondary

val AuroraRose: Color
    @Composable
    @ReadOnlyComposable
    get() = LocalKomaThemeColors.current.primary

// Semantic Status Accents (crisp across Crimson Ink, Obsidian Blue, and AMOLED Ghost)
val EmeraldSuccess = Color(0xFF34D399)
val EmeraldContainer = Color(0xFF0E2920)
val AmberWarning = Color(0xFFFBBF24)
val AmberContainer = Color(0xFF2B200B)
val CoralError = Color(0xFFFF5C77)
val CoralErrorContainer = Color(0xFF31121A)
