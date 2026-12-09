package com.example.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.AppThemePreset
import com.example.ui.theme.GlassCard
import com.example.ui.theme.LocalKomaThemeColors
import com.example.ui.theme.paletteFor

@Composable
internal fun AppThemeSelectorCard(
    selectedPreset: AppThemePreset,
    onSelectPreset: (AppThemePreset) -> Unit
) {
    GlassCard(
        shape = RoundedCornerShape(22.dp),
        contentPadding = 16.dp,
        modifier = Modifier.testTag("settings_app_theme_card")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Palette,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.settings_theme_section),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(999.dp)
            ) {
                Text(
                    text = selectedPreset.displayName,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        Text(
            text = stringResource(R.string.settings_theme_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(14.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            AppThemePreset.entries.forEach { preset ->
                ThemePresetPill(
                    preset = preset,
                    isSelected = preset == selectedPreset,
                    onClick = { onSelectPreset(preset) },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun ThemePresetPill(
    preset: AppThemePreset,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activePalette = LocalKomaThemeColors.current
    val previewPalette = remember(preset) { paletteFor(preset) }

    val borderColor by animateColorAsState(
        targetValue = if (isSelected) activePalette.primary else activePalette.border,
        animationSpec = tween(durationMillis = 320),
        label = "ThemePillBorder_${preset.id}"
    )
    val containerColor by animateColorAsState(
        targetValue = if (isSelected) {
            activePalette.primary.copy(alpha = 0.14f)
        } else {
            activePalette.surfaceVariant
        },
        animationSpec = tween(durationMillis = 320),
        label = "ThemePillBg_${preset.id}"
    )
    val labelColor by animateColorAsState(
        targetValue = if (isSelected) activePalette.textPrimary else activePalette.textMuted,
        animationSpec = tween(durationMillis = 320),
        label = "ThemePillText_${preset.id}"
    )

    val pillShape = RoundedCornerShape(16.dp)
    Box(
        modifier = modifier
            .clip(pillShape)
            .background(containerColor)
            .border(
                BorderStroke(width = if (isSelected) 1.5.dp else 1.dp, color = borderColor),
                pillShape
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(color = previewPalette.primary.copy(alpha = 0.30f)),
                onClick = onClick
            )
            .padding(horizontal = 8.dp, vertical = 12.dp)
            .testTag("settings_theme_pill_${preset.id}"),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Dual-dot visual preview: dark surface dot + vibrant accent swatch + active check
            Box(
                modifier = Modifier.height(28.dp),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    // Dark theme canvas preview dot
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(previewPalette.background)
                            .border(1.dp, previewPalette.border, CircleShape)
                    )
                    // Accent swatch dot slightly overlapping for sleek editorial look
                    Box(
                        modifier = Modifier
                            .offset(x = (-6).dp)
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(previewPalette.primary)
                            .border(1.5.dp, previewPalette.surface, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isSelected) {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = null,
                                tint = previewPalette.onPrimary,
                                modifier = Modifier.size(13.dp)
                            )
                        }
                    }
                }
            }

            Text(
                text = preset.displayName,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                color = labelColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
        }
    }
}
