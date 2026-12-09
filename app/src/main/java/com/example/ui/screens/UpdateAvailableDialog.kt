package com.example.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.InstallMobile
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.animation.core.animateFloatAsState
import com.example.BuildConfig
import com.example.R
import com.example.ui.theme.CoralError
import com.example.ui.theme.CoralErrorContainer
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LocalKomaThemeColors
import com.example.update.ApkDownloadProgress
import com.example.update.AppUpdateInfo
import java.io.File
import java.util.Locale

private enum class UpdateActionState {
    IDLE,
    DOWNLOADING,
    NEEDS_PERMISSION,
    READY_TO_INSTALL
}

/**
 * 100% solid opaque Material 3 In-App Update dialog with rich darkened scrim,
 * zero background text bleed-through, unique version transition header,
 * parsed scrollable bullet changelog card, smooth download progress bar,
 * and animated pill footer actions.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UpdateAvailableDialog(
    updateInfo: AppUpdateInfo,
    isDownloadingApk: Boolean,
    apkDownloadProgress: ApkDownloadProgress?,
    downloadedApkFile: File?,
    needsInstallPermission: Boolean,
    updateDialogError: String?,
    onStartDownload: () -> Unit,
    onAllowInstallPermission: () -> Unit,
    onInstallReadyApk: (File) -> Unit,
    onDismissOrCancel: () -> Unit
) {
    val palette = LocalKomaThemeColors.current
    val readyApk = downloadedApkFile?.takeIf { it.exists() }
    val actionState = when {
        isDownloadingApk -> UpdateActionState.DOWNLOADING
        readyApk != null && needsInstallPermission -> UpdateActionState.NEEDS_PERMISSION
        readyApk != null -> UpdateActionState.READY_TO_INSTALL
        else -> UpdateActionState.IDLE
    }

    val changelogItems = remember(updateInfo.releaseNotes) {
        parseReleaseNotesBullets(updateInfo.releaseNotes)
    }

    val cardShape = RoundedCornerShape(28.dp)
    val accentBorderBrush = Brush.linearGradient(
        colors = listOf(
            palette.primary.copy(alpha = 0.55f),
            palette.border,
            palette.primary.copy(alpha = 0.22f)
        )
    )

    Dialog(
        onDismissRequest = {
            if (!isDownloadingApk) {
                onDismissOrCancel()
            }
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = !isDownloadingApk,
            dismissOnClickOutside = !isDownloadingApk
        )
    ) {
        // Rich darkened scrim guaranteeing zero visual bleed-through behind the opaque card
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.72f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = !isDownloadingApk,
                    onClick = onDismissOrCancel
                )
                .padding(horizontal = 20.dp, vertical = 24.dp),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                shape = cardShape,
                color = palette.surface.copy(alpha = 1f),
                shadowElevation = 18.dp,
                border = BorderStroke(1.dp, accentBorderBrush),
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 420.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {}
                    )
                    .testTag("update_available_dialog")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    // 1. Unique Header Layout: Accent Icon Badge + "Update Ready" Title
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(palette.primaryContainer)
                                .border(
                                    width = 1.dp,
                                    color = palette.primary.copy(alpha = 0.45f),
                                    shape = CircleShape
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.AutoAwesome,
                                contentDescription = null,
                                tint = palette.primary,
                                modifier = Modifier.size(24.dp)
                            )
                        }

                        Spacer(modifier = Modifier.width(14.dp))

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.settings_update_ready_title),
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.Bold,
                                color = palette.textPrimary
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = stringResource(R.string.settings_update_ready_subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.textMuted
                            )
                        }
                    }

                    // 2. Crisp Horizontal Version Transition Pill + In-Place Badge
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = palette.surfaceVariant,
                            border = BorderStroke(1.dp, palette.border)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "v${BuildConfig.VERSION_NAME}",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontFamily = JetBrainsMonoFontFamily,
                                    color = palette.textMuted
                                )
                                Text(
                                    text = " → ",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.primary,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "v${updateInfo.latestVersion}",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontFamily = JetBrainsMonoFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    color = palette.primary
                                )
                            }
                        }

                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = palette.primaryContainer.copy(alpha = 0.72f),
                            border = BorderStroke(1.dp, palette.primary.copy(alpha = 0.28f))
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.VerifiedUser,
                                    contentDescription = null,
                                    tint = palette.onPrimaryContainer,
                                    modifier = Modifier.size(13.dp)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = stringResource(R.string.settings_update_inplace_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.onPrimaryContainer
                                )
                            }
                        }
                    }

                    // 3. Clean Scrollable Changelog inside an Inner Rounded surfaceVariant Card
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = palette.surfaceVariant,
                        border = BorderStroke(1.dp, palette.borderSubtle),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 220.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.settings_update_whats_new),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = palette.textMuted
                            )

                            changelogItems.forEach { bullet ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .padding(top = 6.dp)
                                            .size(6.dp)
                                            .clip(CircleShape)
                                            .background(palette.primary)
                                    )
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Text(
                                        text = bullet,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.textPrimary,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }
                    }

                    // 4. Silky-Smooth Download Progress Section
                    AnimatedVisibility(
                        visible = isDownloadingApk,
                        enter = fadeIn(tween(200)) + expandVertically(tween(240)),
                        exit = fadeOut(tween(160)) + shrinkVertically(tween(200))
                    ) {
                        val prog = apkDownloadProgress
                        val hasPercent = prog != null && prog.percent >= 0
                        val targetFraction = if (hasPercent) {
                            (prog.percent / 100f).coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                        val animatedProgress by animateFloatAsState(
                            targetValue = targetFraction,
                            animationSpec = tween(durationMillis = 250),
                            label = "SmoothApkDownloadProgress"
                        )

                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = palette.surfaceVariant,
                            border = BorderStroke(1.dp, palette.primary.copy(alpha = 0.35f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("update_download_progress_section")
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = stringResource(R.string.settings_update_downloading),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = palette.textPrimary
                                    )

                                    if (hasPercent) {
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = palette.primaryContainer
                                        ) {
                                            Text(
                                                text = "${prog.percent}%",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontFamily = JetBrainsMonoFontFamily,
                                                fontWeight = FontWeight.Bold,
                                                color = palette.onPrimaryContainer,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }

                                if (hasPercent) {
                                    LinearProgressIndicator(
                                        progress = { animatedProgress },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(8.dp)
                                            .clip(RoundedCornerShape(999.dp)),
                                        color = palette.primary,
                                        trackColor = palette.background,
                                        strokeCap = StrokeCap.Round
                                    )
                                } else {
                                    LinearProgressIndicator(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(8.dp)
                                            .clip(RoundedCornerShape(999.dp)),
                                        color = palette.primary,
                                        trackColor = palette.background,
                                        strokeCap = StrokeCap.Round
                                    )
                                }

                                if (prog != null && prog.downloadedBytes > 0) {
                                    val dlMb = prog.downloadedBytes / (1024f * 1024f)
                                    val sizeLabel = if (prog.totalBytes > 0) {
                                        val totMb = prog.totalBytes / (1024f * 1024f)
                                        String.format(Locale.US, "%.1f MB / %.1f MB", dlMb, totMb)
                                    } else {
                                        String.format(Locale.US, "%.1f MB downloaded", dlMb)
                                    }
                                    Text(
                                        text = sizeLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = JetBrainsMonoFontFamily,
                                        color = palette.textMuted
                                    )
                                }
                            }
                        }
                    }

                    // Optional Install Unknown Apps Hint
                    if (needsInstallPermission) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = palette.primaryContainer,
                            border = BorderStroke(1.dp, palette.primary.copy(alpha = 0.40f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Security,
                                    contentDescription = null,
                                    tint = palette.onPrimaryContainer,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(
                                    text = stringResource(R.string.settings_update_permission_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.onPrimaryContainer
                                )
                            }
                        }
                    }

                    // Optional Download / Verification Error
                    updateDialogError?.let { err ->
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = CoralErrorContainer,
                            border = BorderStroke(1.dp, CoralError.copy(alpha = 0.45f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.textPrimary,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }

                    // 5. Refined Side-by-Side Pill Footer Actions
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = onDismissOrCancel,
                            shape = RoundedCornerShape(999.dp),
                            border = BorderStroke(1.dp, palette.border),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = palette.surfaceVariant,
                                contentColor = palette.textPrimary
                            ),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                            modifier = Modifier
                                .weight(0.9f)
                                .height(48.dp)
                                .testTag("dialog_update_later_button")
                        ) {
                            Text(
                                text = if (isDownloadingApk) {
                                    stringResource(R.string.library_cancel)
                                } else {
                                    stringResource(R.string.settings_update_later)
                                },
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        val primaryTag = when (actionState) {
                            UpdateActionState.NEEDS_PERMISSION -> "dialog_allow_install_button"
                            UpdateActionState.READY_TO_INSTALL -> "dialog_install_update_button"
                            else -> "dialog_download_update_button"
                        }

                        Button(
                            onClick = {
                                when (actionState) {
                                    UpdateActionState.IDLE -> onStartDownload()
                                    UpdateActionState.NEEDS_PERMISSION -> onAllowInstallPermission()
                                    UpdateActionState.READY_TO_INSTALL -> readyApk?.let(onInstallReadyApk)
                                    UpdateActionState.DOWNLOADING -> Unit
                                }
                            },
                            enabled = actionState != UpdateActionState.DOWNLOADING,
                            shape = RoundedCornerShape(999.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.primary,
                                contentColor = palette.onPrimary,
                                disabledContainerColor = palette.primary.copy(alpha = 0.55f),
                                disabledContentColor = palette.onPrimary.copy(alpha = 0.90f)
                            ),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                            modifier = Modifier
                                .weight(1.3f)
                                .height(48.dp)
                                .testTag(primaryTag)
                        ) {
                            AnimatedContent(
                                targetState = actionState,
                                transitionSpec = {
                                    fadeIn(tween(180)) togetherWith fadeOut(tween(140))
                                },
                                label = "UpdatePrimaryActionTransition"
                            ) { state ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.Center
                                ) {
                                    when (state) {
                                        UpdateActionState.DOWNLOADING -> {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(16.dp),
                                                strokeWidth = 2.dp,
                                                color = palette.onPrimary
                                            )
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Text(
                                                text = stringResource(R.string.settings_update_downloading_short),
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }

                                        UpdateActionState.NEEDS_PERMISSION -> {
                                            Icon(
                                                imageVector = Icons.Default.Security,
                                                contentDescription = null,
                                                modifier = Modifier.size(17.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(
                                                text = stringResource(R.string.settings_update_allow_install),
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }

                                        UpdateActionState.READY_TO_INSTALL -> {
                                            Icon(
                                                imageVector = Icons.Default.InstallMobile,
                                                contentDescription = null,
                                                modifier = Modifier.size(17.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(
                                                text = stringResource(R.string.settings_update_install_now),
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }

                                        UpdateActionState.IDLE -> {
                                            Icon(
                                                imageVector = Icons.Default.Download,
                                                contentDescription = null,
                                                modifier = Modifier.size(17.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(
                                                text = stringResource(R.string.settings_update_download),
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.Bold,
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
            }
        }
    }
}

private fun parseReleaseNotesBullets(rawNotes: String): List<String> {
    val cleaned = rawNotes
        .replace("\r\n", "\n")
        .split('\n')
        .map { line ->
            line.trim()
                .removePrefix("- ")
                .removePrefix("• ")
                .removePrefix("* ")
                .removePrefix("– ")
                .removePrefix("— ")
                .trim()
        }
        .filter { it.isNotEmpty() }

    return cleaned.ifEmpty {
        listOf("A newer release of KomaTL is ready to download and install right inside the app.")
    }
}
