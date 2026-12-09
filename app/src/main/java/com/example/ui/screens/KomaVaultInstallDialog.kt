package com.example.ui.screens

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.InstallMobile
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.data.ExportProgress
import com.example.data.KomaVaultBridge
import com.example.data.MangaChapter
import com.example.ui.theme.AuroraSky
import com.example.ui.theme.AuroraTeal
import com.example.ui.theme.CoralError
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.GlassCard
import com.example.ui.theme.GlassSurface
import com.example.ui.theme.GlassSurfaceElevated
import com.example.ui.theme.GlassSurfaceHighest
import com.example.ui.theme.glassBorderBrush
import com.example.update.ApkDownloadProgress
import com.example.update.ApkDownloadResult
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * In-app install prompt shown when a user taps "Read in KomaVault" and KomaVault
 * is not yet installed on the device. Downloads the signed KomaVault APK directly inside KomaTL
 * with live progress and launches Android's native Package Installer.
 */
@Composable
fun KomaVaultInstallDialog(
    chapter: MangaChapter,
    onDismiss: () -> Unit,
    onOpenNow: (MangaChapter) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var isInstalledNow by remember { mutableStateOf(KomaVaultBridge.isKomaVaultInstalled(context)) }
    var isDownloading by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableStateOf<ApkDownloadProgress?>(null) }
    var downloadedApkFile by remember { mutableStateOf<File?>(null) }
    var needsInstallPermission by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var downloadJob by remember { mutableStateOf<Job?>(null) }

    // Re-check KomaVault installation & Unknown Sources permission when user returns from installer/settings
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val installed = KomaVaultBridge.isKomaVaultInstalled(context)
                isInstalledNow = installed
                if (!installed && needsInstallPermission && KomaVaultBridge.canRequestPackageInstalls(context)) {
                    needsInstallPermission = false
                    downloadedApkFile?.let { file ->
                        KomaVaultBridge.launchApkInstaller(context, file)
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            downloadJob?.cancel()
        }
    }

    fun triggerInstall(apkFile: File) {
        if (KomaVaultBridge.canRequestPackageInstalls(context)) {
            needsInstallPermission = false
            val launched = KomaVaultBridge.launchApkInstaller(context, apkFile)
            if (!launched) {
                errorMessage = "Could not open Android Package Installer. Try GitHub Releases below."
            }
        } else {
            needsInstallPermission = true
            try {
                context.startActivity(KomaVaultBridge.createUnknownSourcesIntent(context))
            } catch (_: Exception) {
                errorMessage = "Enable \"Install unknown apps\" for KomaTL in Android Settings."
            }
        }
    }

    fun startDownload() {
        if (isDownloading) return
        errorMessage = null
        needsInstallPermission = false
        isDownloading = true
        downloadProgress = ApkDownloadProgress(0L, -1L, -1)
        downloadJob = scope.launch {
            val result = KomaVaultBridge.downloadKomaVaultApk(context) { prog ->
                downloadProgress = prog
            }
            isDownloading = false
            when (result) {
                is ApkDownloadResult.Success -> {
                    downloadedApkFile = result.apkFile
                    triggerInstall(result.apkFile)
                }

                is ApkDownloadResult.Error -> {
                    errorMessage = result.message
                }
            }
        }
    }

    Dialog(
        onDismissRequest = {
            if (!isDownloading) onDismiss()
        },
        properties = DialogProperties(
            dismissOnBackPress = !isDownloading,
            dismissOnClickOutside = !isDownloading
        )
    ) {
        GlassCard(
            shape = RoundedCornerShape(26.dp),
            containerColor = GlassSurfaceHighest,
            contentPadding = 22.dp,
            modifier = Modifier.testTag("komavault_install_dialog")
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Header
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        color = if (isInstalledNow) EmeraldContainer else AuroraSky.copy(alpha = 0.20f),
                        border = BorderStroke(
                            1.dp,
                            if (isInstalledNow) EmeraldSuccess.copy(alpha = 0.50f) else AuroraSky.copy(alpha = 0.45f)
                        ),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.size(48.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (isInstalledNow) {
                                    Icons.Default.CheckCircle
                                } else {
                                    Icons.AutoMirrored.Filled.MenuBook
                                },
                                contentDescription = null,
                                tint = if (isInstalledNow) EmeraldSuccess else AuroraSky,
                                modifier = Modifier.size(26.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.width(12.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isInstalledNow) {
                                stringResource(R.string.komavault_installed_title)
                            } else {
                                stringResource(R.string.komavault_install_title)
                            },
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = stringResource(R.string.komavault_companion_badge),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isInstalledNow) EmeraldSuccess else AuroraSky
                        )
                    }
                }

                // Body Description
                Text(
                    text = if (isInstalledNow) {
                        stringResource(R.string.komavault_installed_desc, chapter.title)
                    } else {
                        stringResource(R.string.komavault_install_desc)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                // Feature highlights pill row when not yet installed
                if (!isInstalledNow && !isDownloading) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf("Webtoon Scroll", "RTL / LTR", "Offline Vault").forEach { tag ->
                            Surface(
                                color = GlassSurfaceElevated,
                                border = BorderStroke(1.dp, glassBorderBrush()),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text(
                                    text = tag,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = AuroraTeal,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                }

                // Download progress indicator
                if (isDownloading) {
                    val prog = downloadProgress
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.komavault_downloading),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            if (prog != null && prog.percent in 0..100) {
                                Text(
                                    text = "${prog.percent}%",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = AuroraTeal,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }

                        if (prog != null && prog.percent in 0..100) {
                            val animated by animateFloatAsState(
                                targetValue = prog.percent / 100f,
                                animationSpec = spring(stiffness = Spring.StiffnessLow),
                                label = "KomaVaultApkProgress"
                            )
                            LinearProgressIndicator(
                                progress = { animated },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(7.dp)
                                    .clip(RoundedCornerShape(4.dp)),
                                color = AuroraTeal,
                                trackColor = GlassSurface,
                                strokeCap = StrokeCap.Round
                            )
                            if (prog.totalBytes > 0) {
                                Text(
                                    text = "${formatMegabytes(prog.downloadedBytes)} / ${formatMegabytes(prog.totalBytes)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(7.dp)
                                    .clip(RoundedCornerShape(4.dp)),
                                color = AuroraTeal,
                                trackColor = GlassSurface,
                                strokeCap = StrokeCap.Round
                            )
                        }
                    }
                }

                // Permission hint banner
                if (needsInstallPermission && !isInstalledNow) {
                    Surface(
                        color = AuroraSky.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, AuroraSky.copy(alpha = 0.45f)),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.komavault_permission_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }

                // Error banner
                errorMessage?.let { err ->
                    Surface(
                        color = CoralError.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, CoralError.copy(alpha = 0.45f)),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.ErrorOutline,
                                contentDescription = null,
                                tint = CoralError,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }

                // Primary Action Button
                if (isInstalledNow) {
                    Button(
                        onClick = {
                            onDismiss()
                            onOpenNow(chapter)
                        },
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = EmeraldSuccess,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("komavault_open_after_install_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.MenuBook,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.komavault_read_now),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                    }
                } else {
                    val readyApk = downloadedApkFile?.takeIf { it.exists() && it.length() > 0L }
                    Button(
                        onClick = {
                            if (readyApk != null) {
                                triggerInstall(readyApk)
                            } else {
                                startDownload()
                            }
                        },
                        enabled = !isDownloading,
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AuroraTeal,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("komavault_install_apk_button")
                    ) {
                        if (isDownloading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                        } else {
                            Icon(
                                imageVector = if (readyApk != null) {
                                    Icons.Default.InstallMobile
                                } else {
                                    Icons.Default.Download
                                },
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = when {
                                isDownloading -> stringResource(R.string.komavault_downloading)
                                needsInstallPermission -> stringResource(R.string.settings_update_allow_install)
                                readyApk != null -> stringResource(R.string.komavault_install_ready)
                                else -> stringResource(R.string.komavault_install_cta)
                            },
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                // Secondary Actions: GitHub Releases + Cancel
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!isInstalledNow) {
                        OutlinedButton(
                            onClick = { KomaVaultBridge.openReleasesInBrowser(context) },
                            enabled = !isDownloading,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, glassBorderBrush()),
                            modifier = Modifier.testTag("komavault_github_releases_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.komavault_github_fallback),
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    } else {
                        Spacer(modifier = Modifier.width(1.dp))
                    }

                    TextButton(
                        onClick = {
                            downloadJob?.cancel()
                            onDismiss()
                        },
                        modifier = Modifier.testTag("komavault_cancel_button")
                    ) {
                        Text(
                            text = if (isDownloading) {
                                stringResource(R.string.library_cancel)
                            } else {
                                stringResource(R.string.settings_update_later)
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun KomaVaultHandoffDialog(progress: ExportProgress) {
    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false
        )
    ) {
        GlassCard(
            shape = RoundedCornerShape(24.dp),
            containerColor = GlassSurfaceHighest,
            contentPadding = 22.dp,
            modifier = Modifier.testTag("komavault_handoff_dialog")
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(22.dp),
                        strokeWidth = 2.5.dp,
                        color = AuroraSky
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = stringResource(R.string.komavault_opening_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                Text(
                    text = progress.status,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (progress.totalPages > 0) {
                    val animated by animateFloatAsState(
                        targetValue = (progress.currentPage.toFloat() / progress.totalPages.toFloat()).coerceIn(0f, 1f),
                        animationSpec = spring(stiffness = Spring.StiffnessLow),
                        label = "KomaVaultHandoffAnim"
                    )
                    LinearProgressIndicator(
                        progress = { animated },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(7.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = AuroraSky,
                        trackColor = GlassSurface,
                        strokeCap = StrokeCap.Round
                    )
                    Text(
                        text = "Page ${progress.currentPage} of ${progress.totalPages}",
                        style = MaterialTheme.typography.labelMedium,
                        color = AuroraSky
                    )
                }
            }
        }
    }
}

private fun formatMegabytes(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return String.format(Locale.US, "%.1f MB", mb)
}
