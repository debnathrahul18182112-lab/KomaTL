package com.example.ui

import android.Manifest
import android.accounts.AccountManager
import android.app.Activity
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CollectionsBookmark
import androidx.compose.material.icons.filled.QueuePlayNext
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.CollectionsBookmark
import androidx.compose.material.icons.outlined.QueuePlayNext
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.R
import com.example.data.ChapterExporter
import com.example.data.ExportFormat
import com.example.data.GoogleAccountSyncHelper
import com.example.data.ImportProgress
import com.example.data.MangaChapter
import com.example.remote.DynamicLabsScreen
import com.example.remote.EclipseRemoteConfig
import com.example.remote.EclipseRemoteManager
import com.example.remote.MaintenanceGate
import com.example.ui.screens.ColorMergeSheet
import com.example.ui.screens.EnhanceProgressDialog
import com.example.ui.screens.ExportFormatBottomSheet
import com.example.ui.screens.ExportProgressDialog
import com.example.ui.screens.ImportMangaBottomSheet
import com.example.ui.screens.KomaVaultHandoffDialog
import com.example.ui.screens.KomaVaultInstallDialog
import com.example.ui.screens.LibraryScreen
import com.example.ui.screens.MangaReaderScreen
import com.example.ui.screens.QueueScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.UpdateAvailableDialog
import com.example.ui.theme.AuroraGlassBackdrop
import com.example.ui.theme.AuroraTeal
import com.example.ui.theme.GlassCard
import com.example.ui.theme.GlassNavSurface
import com.example.ui.theme.GlassSurface
import com.example.ui.theme.GlassSurfaceHighest
import com.example.ui.theme.KomaTLTheme
import com.example.ui.theme.glassBorderBrush
import com.example.update.ApkDownloadProgress
import com.example.update.ApkDownloadResult
import com.example.update.AppUpdateChecker
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class KomaTab(
    val route: String,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
) {
    LIBRARY(
        route = "library",
        labelRes = R.string.nav_library,
        selectedIcon = Icons.Filled.CollectionsBookmark,
        unselectedIcon = Icons.Outlined.CollectionsBookmark
    ),
    QUEUE(
        route = "queue",
        labelRes = R.string.nav_queue,
        selectedIcon = Icons.Filled.QueuePlayNext,
        unselectedIcon = Icons.Outlined.QueuePlayNext
    ),
    SETTINGS(
        route = "settings",
        labelRes = R.string.nav_settings,
        selectedIcon = Icons.Filled.Settings,
        unselectedIcon = Icons.Outlined.Settings
    )
}

data class IncomingChapterRequest(
    val id: Long,
    val uri: Uri,
    val chapterTitle: String?
)

@Composable
fun KomaApp(
    viewModel: KomaViewModel = viewModel(),
    incomingRequest: IncomingChapterRequest? = null,
    onConsumeIncomingRequest: (Long) -> Unit = {}
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val remoteConfig by EclipseRemoteManager.config.collectAsStateWithLifecycle()
    val isRefreshingRemote by EclipseRemoteManager.isRefreshing.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        EclipseRemoteManager.init(context)
    }

    // Re-check for updates on ON_RESUME (throttled to every 10 minutes inside KomaViewModel)
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.checkForUpdatesOnResumeIfStale()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    KomaTLTheme(themePreset = uiState.settings.themePreset) {
        Box(modifier = Modifier.fillMaxSize()) {
            MaintenanceGate(
                config = remoteConfig,
                isRefreshing = isRefreshingRemote,
                onRetry = { EclipseRemoteManager.refresh(context, force = true) }
            ) {
                KomaAppContent(
                    viewModel = viewModel,
                    uiState = uiState,
                    remoteConfig = remoteConfig,
                    incomingRequest = incomingRequest,
                    onConsumeIncomingRequest = onConsumeIncomingRequest
                )
            }

            // Absolute root In-App Update Available dialog (renders above Scaffold, tabs, Reader, and Labs)
            RootUpdateDialogHost(
                uiState = uiState,
                viewModel = viewModel
            )
        }
    }
}

@Composable
private fun RootUpdateDialogHost(
    uiState: KomaUiState,
    viewModel: KomaViewModel
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val updateChecker = remember { AppUpdateChecker() }

    var isDownloadingApk by remember { mutableStateOf(false) }
    var apkDownloadProgress by remember { mutableStateOf<ApkDownloadProgress?>(null) }
    var downloadedApkFile by remember { mutableStateOf<File?>(null) }
    var needsInstallPermission by remember { mutableStateOf(false) }
    var updateDialogError by remember { mutableStateOf<String?>(null) }
    var downloadJob by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(uiState.availableUpdate?.latestVersion, uiState.showUpdateDialog) {
        if (uiState.showUpdateDialog && !isDownloadingApk) {
            updateDialogError = null
            needsInstallPermission = false
        }
    }

    val unknownSourcesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        val apk = downloadedApkFile
        if (apk != null && apk.exists()) {
            if (updateChecker.canRequestPackageInstalls(context)) {
                needsInstallPermission = false
                val launched = updateChecker.launchApkInstaller(context, apk)
                if (launched) {
                    viewModel.markUpdateInstallerOpened("Installer opened for update.")
                } else {
                    updateDialogError = "Could not launch the Android installer for the downloaded APK."
                }
            } else {
                needsInstallPermission = true
                updateDialogError = "Please allow \"Install unknown apps\" for Kana so the update can install."
            }
        }
    }

    fun triggerApkInstall(apkFile: File) {
        if (updateChecker.canRequestPackageInstalls(context)) {
            needsInstallPermission = false
            val launched = updateChecker.launchApkInstaller(context, apkFile)
            if (launched) {
                viewModel.markUpdateInstallerOpened("Update downloaded — installer opened.")
            } else {
                updateDialogError = "Unable to launch package installer. Try tapping Install Update again."
            }
        } else {
            needsInstallPermission = true
            updateDialogError = null
        }
    }

    if (uiState.showUpdateDialog) {
        uiState.availableUpdate?.let { updateInfo ->
            UpdateAvailableDialog(
                updateInfo = updateInfo,
                isDownloadingApk = isDownloadingApk,
                apkDownloadProgress = apkDownloadProgress,
                downloadedApkFile = downloadedApkFile,
                needsInstallPermission = needsInstallPermission,
                updateDialogError = updateDialogError,
                onStartDownload = {
                    if (isDownloadingApk) return@UpdateAvailableDialog
                    isDownloadingApk = true
                    updateDialogError = null
                    apkDownloadProgress = ApkDownloadProgress(0L, -1L, -1)
                    downloadJob = scope.launch {
                        when (
                            val res = updateChecker.downloadApk(
                                context = context,
                                updateInfo = updateInfo,
                                onProgress = { p -> apkDownloadProgress = p }
                            )
                        ) {
                            is ApkDownloadResult.Success -> {
                                isDownloadingApk = false
                                downloadedApkFile = res.apkFile
                                triggerApkInstall(res.apkFile)
                            }

                            is ApkDownloadResult.Error -> {
                                isDownloadingApk = false
                                updateDialogError = res.message
                            }
                        }
                    }
                },
                onAllowInstallPermission = {
                    unknownSourcesLauncher.launch(
                        updateChecker.createUnknownSourcesIntent(context)
                    )
                },
                onInstallReadyApk = { apkFile -> triggerApkInstall(apkFile) },
                onDismissOrCancel = {
                    downloadJob?.cancel()
                    downloadJob = null
                    isDownloadingApk = false
                    viewModel.dismissUpdateDialog()
                }
            )
        }
    }
}

@Composable
private fun KomaAppContent(
    viewModel: KomaViewModel,
    uiState: KomaUiState,
    remoteConfig: EclipseRemoteConfig,
    incomingRequest: IncomingChapterRequest?,
    onConsumeIncomingRequest: (Long) -> Unit
) {
    val context = LocalContext.current
    val hdEnhancerEnabled = remoteConfig.isFeatureEnabled("hd_image_enhancer_enabled", true)
    val esrganRemoteEnabled = remoteConfig.isFeatureEnabled("realesrgan_ai_upscaler_enabled", true)

    var selectedTab by rememberSaveable { mutableStateOf(KomaTab.LIBRARY) }
    var showLabsScreen by rememberSaveable { mutableStateOf(false) }
    var dismissedBannerKey by rememberSaveable { mutableStateOf<String?>(null) }
    var showImportSheet by remember { mutableStateOf(false) }
    var showColorMergeSheet by remember { mutableStateOf(false) }
    var selectedMergeEnChapterId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedMergeColoredChapterId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingMergeImportTarget by remember { mutableStateOf<String?>(null) } // "en" or "colored"
    var exportSheetChapter by remember { mutableStateOf<MangaChapter?>(null) }
    var pendingExportRequest by remember { mutableStateOf<Pair<MangaChapter, ExportFormat>?>(null) }
    var askedNotificationPermission by rememberSaveable { mutableStateOf(false) }
    var pendingPostNotifAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        val action = pendingPostNotifAction
        pendingPostNotifAction = null
        action?.invoke()
    }

    val googleAccountPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val selectedEmail = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)?.trim()
            if (!selectedEmail.isNullOrEmpty()) {
                viewModel.completeGoogleAccountFallbackSignIn(selectedEmail)
            }
        }
    }

    LaunchedEffect(incomingRequest?.id) {
        val req = incomingRequest ?: return@LaunchedEffect
        viewModel.closeReader()
        selectedTab = KomaTab.LIBRARY
        onConsumeIncomingRequest(req.id)
        viewModel.importIncomingDocument(req.uri, req.chapterTitle)
    }

    fun runWithNotificationPermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !askedNotificationPermission) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                askedNotificationPermission = true
                pendingPostNotifAction = action
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        action()
    }

    val readerChapter = uiState.activeReaderChapter

    BackHandler(enabled = readerChapter == null && selectedTab != KomaTab.LIBRARY) {
        selectedTab = KomaTab.LIBRARY
    }

    val archiveDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val targetSlot = pendingMergeImportTarget
        pendingMergeImportTarget = null
        if (uri != null) {
            viewModel.importDocument(uri) { imported ->
                when (targetSlot) {
                    "en" -> selectedMergeEnChapterId = imported.id
                    "colored" -> selectedMergeColoredChapterId = imported.id
                }
            }
        }
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.importGalleryImages(uris)
        }
    }

    val multiImageDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.importGalleryImages(uris)
        }
    }

    val exportZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        val req = pendingExportRequest
        pendingExportRequest = null
        if (uri != null && req != null) {
            viewModel.exportChapterToDocument(req.first, req.second, uri)
        }
    }

    val exportPdfLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri ->
        val req = pendingExportRequest
        pendingExportRequest = null
        if (uri != null && req != null) {
            viewModel.exportChapterToDocument(req.first, req.second, uri)
        }
    }

    fun startExportFormat(chapter: MangaChapter, format: ExportFormat) {
        if (format.savesToGallery) {
            viewModel.exportChapterToGallery(chapter, format)
        } else {
            pendingExportRequest = chapter to format
            val filename = ChapterExporter.buildDefaultFilename(chapter.title, format)
            if (format == ExportFormat.PDF) {
                exportPdfLauncher.launch(filename)
            } else {
                exportZipLauncher.launch(filename)
            }
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is KomaUiEvent.ShowSnackbar -> {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    snackbarHostState.showSnackbar(
                        message = event.message,
                        duration = SnackbarDuration.Long
                    )
                }

                KomaUiEvent.LaunchSystemGoogleAccountPicker -> {
                    runCatching {
                        googleAccountPickerLauncher.launch(
                            GoogleAccountSyncHelper.createSystemGoogleAccountPickerIntent()
                        )
                    }.onFailure {
                        snackbarHostState.currentSnackbarData?.dismiss()
                        snackbarHostState.showSnackbar(
                            message = "Could not open Android Google Account chooser.",
                            duration = SnackbarDuration.Long
                        )
                    }
                }
            }
        }
    }

    if (readerChapter != null) {
        Box(modifier = Modifier.fillMaxSize()) {
            MangaReaderScreen(
                chapter = readerChapter,
                pages = uiState.readerPages,
                revision = uiState.queueEngine.revision,
                retranslatingPageIndex = uiState.queueEngine.retranslatingPageIndex,
                isExporting = uiState.isExporting,
                onBack = viewModel::closeReader,
                onRetranslatePage = { pageIdx ->
                    viewModel.retranslatePage(readerChapter, pageIdx)
                },
                onOpenExportOptions = {
                    exportSheetChapter = readerChapter
                },
                onOpenInKomaVault = {
                    viewModel.openChapterInKomaVault(readerChapter)
                }
            )

            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 104.dp, start = 16.dp, end = 16.dp)
            ) { data ->
                Snackbar(
                    snackbarData = data,
                    containerColor = GlassSurfaceHighest,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    actionColor = MaterialTheme.colorScheme.primary,
                    shape = RoundedCornerShape(16.dp)
                )
            }
        }

        exportSheetChapter?.let { ch ->
            ExportFormatBottomSheet(
                chapter = ch,
                onDismiss = { exportSheetChapter = null },
                onSelectFormat = { format -> startExportFormat(ch, format) },
                onOpenInKomaVault = { viewModel.openChapterInKomaVault(ch) }
            )
        }

        uiState.exportProgress?.let { progress ->
            ExportProgressDialog(progress = progress)
        }

        uiState.komaVaultProgress?.let { progress ->
            KomaVaultHandoffDialog(progress = progress)
        }

        uiState.komaVaultInstallChapter?.let { ch ->
            KomaVaultInstallDialog(
                chapter = ch,
                onDismiss = viewModel::dismissKomaVaultInstallDialog,
                onOpenNow = viewModel::openChapterInKomaVault
            )
        }
        return
    }

    if (showLabsScreen) {
        DynamicLabsScreen(
            modules = remoteConfig.enabledModules,
            onBack = { showLabsScreen = false }
        )
        return
    }

    AuroraGlassBackdrop {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val useNavRail = maxWidth >= 840.dp

            Row(modifier = Modifier.fillMaxSize()) {
                if (useNavRail) {
                    NavigationRail(
                        containerColor = GlassNavSurface,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.fillMaxHeight()
                    ) {
                        Spacer(modifier = Modifier.height(16.dp))
                        KomaTab.entries.forEach { tab ->
                            val isSelected = selectedTab == tab
                            NavigationRailItem(
                                selected = isSelected,
                                onClick = { selectedTab = tab },
                                icon = {
                                    TabIconWithOptionalBadge(
                                        tab = tab,
                                        selected = isSelected,
                                        queueCount = uiState.queuedChapterIds.size
                                    )
                                },
                                label = { Text(stringResource(tab.labelRes)) },
                                colors = NavigationRailItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.primary,
                                    selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                ),
                                modifier = Modifier.testTag("nav_rail_${tab.route}")
                            )
                        }
                    }
                }

                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    containerColor = Color.Transparent,
                    contentWindowInsets = WindowInsets.safeDrawing,
                    snackbarHost = {
                        SnackbarHost(hostState = snackbarHostState) { data ->
                            Snackbar(
                                snackbarData = data,
                                containerColor = GlassSurfaceHighest,
                                contentColor = MaterialTheme.colorScheme.onSurface,
                                actionColor = MaterialTheme.colorScheme.primary,
                                shape = RoundedCornerShape(16.dp)
                            )
                        }
                    },
                    floatingActionButton = {
                        if (selectedTab == KomaTab.LIBRARY) {
                            ExtendedFloatingActionButton(
                                onClick = { showImportSheet = true },
                                icon = {
                                    Icon(
                                        imageVector = Icons.Default.Add,
                                        contentDescription = stringResource(R.string.cd_import_manga)
                                    )
                                },
                                text = {
                                    Text(
                                        text = stringResource(R.string.library_import_fab),
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold
                                    )
                                },
                                containerColor = AuroraTeal,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                                shape = RoundedCornerShape(20.dp),
                                elevation = FloatingActionButtonDefaults.elevation(
                                    defaultElevation = 4.dp,
                                    pressedElevation = 2.dp
                                ),
                                modifier = Modifier
                                    .border(
                                        BorderStroke(1.dp, Color.White.copy(alpha = 0.35f)),
                                        RoundedCornerShape(20.dp)
                                    )
                                    .testTag("import_manga_fab")
                            )
                        }
                    },
                    bottomBar = {
                        if (!useNavRail) {
                            GlassPillBottomBar(
                                selectedTab = selectedTab,
                                queueCount = uiState.queuedChapterIds.size,
                                onSelectTab = { selectedTab = it }
                            )
                        }
                    }
                ) { innerPadding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    ) {
                        AnimatedContent(
                            targetState = selectedTab,
                            transitionSpec = {
                                (fadeIn(animationSpec = tween(260)) +
                                    scaleIn(
                                        initialScale = 0.975f,
                                        animationSpec = spring(
                                            dampingRatio = Spring.DampingRatioNoBouncy,
                                            stiffness = Spring.StiffnessMediumLow
                                        )
                                    )) togetherWith fadeOut(animationSpec = tween(170))
                            },
                            label = "KomaTabTransition"
                        ) { tab ->
                            when (tab) {
                                KomaTab.LIBRARY -> {
                                    LibraryScreen(
                                        chapters = uiState.filteredChapters,
                                        totalChapterCount = uiState.chapters.size,
                                        queuedChapterIds = uiState.queuedChapterIds.toSet(),
                                        activeTranslatingChapterId = if (uiState.queueEngine.isRunning) {
                                            uiState.queueEngine.activeChapterId
                                        } else {
                                            null
                                        },
                                        searchQuery = uiState.searchQuery,
                                        incomingImportedChapter = uiState.incomingImportedChapter,
                                        remoteBanner = remoteConfig.activeBanner?.takeIf {
                                            it.dismissKey != dismissedBannerKey
                                        },
                                        onDismissRemoteBanner = { banner ->
                                            dismissedBannerKey = banner.dismissKey
                                        },
                                        onSearchQueryChange = viewModel::updateSearchQuery,
                                        onDismissIncomingBanner = viewModel::dismissIncomingChapterBanner,
                                        onTranslateIncomingChapter = { chapter ->
                                            viewModel.dismissIncomingChapterBanner()
                                            runWithNotificationPermission {
                                                viewModel.translateChapter(chapter)
                                            }
                                        },
                                        onOpenImportSheet = { showImportSheet = true },
                                        onOpenColorMerge = {
                                            viewModel.resetColorMergeBanner()
                                            showColorMergeSheet = true
                                        },
                                        onOpenReader = viewModel::openReader,
                                        onOpenInKomaVault = viewModel::openChapterInKomaVault,
                                        onTranslateChapter = { chapter ->
                                            runWithNotificationPermission {
                                                viewModel.translateChapter(chapter)
                                            }
                                        },
                                        onEnhanceChapter = { chapter ->
                                            runWithNotificationPermission {
                                                viewModel.enhanceChapter(chapter)
                                            }
                                        },
                                        hdEnhancerEnabled = hdEnhancerEnabled,
                                        onExportChapter = { chapter ->
                                            exportSheetChapter = chapter
                                        },
                                        onDeleteChapter = viewModel::deleteChapter
                                    )
                                }

                                KomaTab.QUEUE -> {
                                    QueueScreen(
                                        allChapters = uiState.chapters,
                                        queuedChapters = uiState.queuedChapters,
                                        queueEngine = uiState.queueEngine,
                                        settings = uiState.settings,
                                        onToggleQueueChapter = viewModel::toggleQueueChapter,
                                        onMoveQueuedChapter = viewModel::moveQueuedChapter,
                                        onStartOrResumeQueue = {
                                            runWithNotificationPermission {
                                                viewModel.startOrResumeQueue()
                                            }
                                        },
                                        onPauseQueue = viewModel::pauseQueue,
                                        onCancelTranslation = viewModel::cancelActiveTranslation,
                                        onClearQueue = viewModel::clearQueue,
                                        onNavigateToSettings = { selectedTab = KomaTab.SETTINGS }
                                    )
                                }

                                KomaTab.SETTINGS -> {
                                    SettingsScreen(
                                        settings = uiState.settings,
                                        isSyncing = uiState.isSyncing,
                                        isCheckingUpdates = uiState.isCheckingUpdates,
                                        updateStatusText = uiState.updateStatusText,
                                        updateStatusIsError = uiState.updateStatusIsError,
                                        onCheckForUpdates = { viewModel.checkForUpdates(isManual = true) },
                                        onSignInGoogle = { viewModel.signInWithGoogle(context) },
                                        onSyncNow = viewModel::syncNow,
                                        onSignOutGoogle = viewModel::signOutGoogle,
                                        onSaveGistConfig = viewModel::saveGistConfig,
                                        onPushGist = viewModel::pushGistBackup,
                                        onPullGist = viewModel::pullGistBackup,
                                        onAddApiKey = viewModel::addApiKey,
                                        onDeleteApiKey = viewModel::deleteApiKey,
                                        onMoveApiKey = viewModel::moveApiKey,
                                        onSelectModelPreset = viewModel::selectModelPreset,
                                        onSelectFetchedModel = viewModel::selectFetchedModel,
                                        onCustomModelChange = viewModel::updateCustomModelId,
                                        onSelectEngineMode = viewModel::selectEngineMode,
                                        onSelectThemePreset = viewModel::selectThemePreset,
                                        onSaveGroqApiKey = viewModel::updateGroqApiKey,
                                        onSaveCloudflareConfig = viewModel::updateCloudflareConfig,
                                        onSaveSarvamApiKey = viewModel::updateSarvamApiKey,
                                        onSaveOpenRouterApiKey = viewModel::updateOpenRouterApiKey,
                                        onSaveCharacterGlossary = viewModel::updateCharacterGlossary,
                                        onSelectUpscaleResolution = viewModel::selectUpscaleResolution,
                                        onEnhanceColorContrastChange = viewModel::setEnhanceColorContrast,
                                        onSelectSharpenStrength = viewModel::selectSharpenStrength,
                                        esrganModelState = uiState.esrganModelState,
                                        esrganRemoteEnabled = esrganRemoteEnabled,
                                        onDownloadEsrganModel = viewModel::downloadRealEsrganModel,
                                        onUseRealEsrganAiChange = viewModel::setUseRealEsrganAi,
                                        onTranslateSfxChange = viewModel::setTranslateSfx,
                                        onAutoRetryChange = viewModel::setAutoRetryRateLimit,
                                        hdEnhancerEnabled = hdEnhancerEnabled,
                                        enabledLabsCount = remoteConfig.enabledModules.size,
                                        onOpenLabs = { showLabsScreen = true }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showImportSheet) {
        ImportMangaBottomSheet(
            onDismiss = { showImportSheet = false },
            onPickArchiveOrPdf = {
                pendingMergeImportTarget = null
                archiveDocumentLauncher.launch(arrayOf("*/*"))
            },
            onPickGalleryPhotos = {
                photoPickerLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
            },
            onPickMultipleImageFiles = {
                multiImageDocumentLauncher.launch(arrayOf("image/*"))
            },
            onOpenColorMerge = {
                viewModel.resetColorMergeBanner()
                showColorMergeSheet = true
            }
        )
    }

    if (showColorMergeSheet) {
        ColorMergeSheet(
            chapters = uiState.chapters,
            selectedEnChapterId = selectedMergeEnChapterId,
            selectedColoredChapterId = selectedMergeColoredChapterId,
            mergeState = uiState.colorMerge,
            hasAnyCloudKey = uiState.settings.hasGeminiKey ||
                uiState.settings.hasGroqKey ||
                uiState.settings.hasCloudflareConfig ||
                uiState.settings.hasSarvamKey ||
                uiState.settings.hasOpenRouterKey,
            onSelectEnChapter = { selectedMergeEnChapterId = it },
            onSelectColoredChapter = { selectedMergeColoredChapterId = it },
            onImportEnglishChapter = {
                pendingMergeImportTarget = "en"
                archiveDocumentLauncher.launch(arrayOf("*/*"))
            },
            onImportColoredChapter = {
                pendingMergeImportTarget = "colored"
                archiveDocumentLauncher.launch(arrayOf("*/*"))
            },
            onStartMerge = { enChapter, coloredChapter, pageOffset, useAiSmartMatch ->
                runWithNotificationPermission {
                    viewModel.startColorMerge(enChapter, coloredChapter, pageOffset, useAiSmartMatch)
                }
            },
            onCancelMerge = viewModel::cancelColorMerge,
            onOpenMergedInReader = viewModel::openReader,
            onOpenMergedInYomi = viewModel::openChapterInKomaVault,
            onDismiss = { showColorMergeSheet = false }
        )
    }

    exportSheetChapter?.let { ch ->
        ExportFormatBottomSheet(
            chapter = ch,
            onDismiss = { exportSheetChapter = null },
            onSelectFormat = { format -> startExportFormat(ch, format) },
            onOpenInKomaVault = { viewModel.openChapterInKomaVault(ch) }
        )
    }

    uiState.importProgress?.let { progress ->
        ImportProgressDialog(progress = progress)
    }

    uiState.exportProgress?.let { progress ->
        ExportProgressDialog(progress = progress)
    }

    uiState.enhanceProgress?.let { progress ->
        EnhanceProgressDialog(
            progress = progress,
            onCancel = viewModel::cancelEnhanceChapter
        )
    }

    uiState.komaVaultProgress?.let { progress ->
        KomaVaultHandoffDialog(progress = progress)
    }

    uiState.komaVaultInstallChapter?.let { ch ->
        KomaVaultInstallDialog(
            chapter = ch,
            onDismiss = viewModel::dismissKomaVaultInstallDialog,
            onOpenNow = viewModel::openChapterInKomaVault
        )
    }
}

/**
 * Floating translucent frosted-glass pill navigation dock with smooth spring transitions
 * and safe navigation bar inset handling.
 */
@Composable
private fun GlassPillBottomBar(
    selectedTab: KomaTab,
    queueCount: Int,
    onSelectTab: (KomaTab) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        val dockShape = RoundedCornerShape(28.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(dockShape)
                .background(GlassNavSurface)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.10f),
                            Color.Transparent
                        )
                    )
                )
                .border(BorderStroke(1.dp, glassBorderBrush()), dockShape)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            KomaTab.entries.forEach { tab ->
                val isSelected = selectedTab == tab
                val pillBg by animateColorAsState(
                    targetValue = if (isSelected) {
                        AuroraTeal.copy(alpha = 0.22f)
                    } else {
                        Color.Transparent
                    },
                    animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                    label = "TabPillBg_${tab.route}"
                )
                val pillBorder by animateColorAsState(
                    targetValue = if (isSelected) {
                        AuroraTeal.copy(alpha = 0.48f)
                    } else {
                        Color.Transparent
                    },
                    animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                    label = "TabPillBorder_${tab.route}"
                )
                val contentTint by animateColorAsState(
                    targetValue = if (isSelected) {
                        AuroraTeal
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    animationSpec = tween(220),
                    label = "TabContentTint_${tab.route}"
                )

                val itemShape = RoundedCornerShape(22.dp)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                        .clip(itemShape)
                        .background(pillBg)
                        .border(BorderStroke(1.dp, pillBorder), itemShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = ripple(color = AuroraTeal.copy(alpha = 0.35f)),
                            onClick = { onSelectTab(tab) }
                        )
                        .testTag("nav_bar_${tab.route}"),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        TabIconWithOptionalBadge(
                            tab = tab,
                            selected = isSelected,
                            queueCount = queueCount,
                            tint = contentTint
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(tab.labelRes),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            color = contentTint,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TabIconWithOptionalBadge(
    tab: KomaTab,
    selected: Boolean,
    queueCount: Int,
    tint: Color = Color.Unspecified
) {
    val icon = if (selected) tab.selectedIcon else tab.unselectedIcon
    if (tab == KomaTab.QUEUE && queueCount > 0) {
        BadgedBox(
            badge = {
                Badge(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                ) {
                    Text(
                        text = if (queueCount > 99) "99+" else queueCount.toString(),
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        ) {
            Icon(
                imageVector = icon,
                contentDescription = stringResource(tab.labelRes),
                tint = if (tint != Color.Unspecified) tint else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(21.dp)
            )
        }
    } else {
        Icon(
            imageVector = icon,
            contentDescription = stringResource(tab.labelRes),
            tint = if (tint != Color.Unspecified) tint else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(21.dp)
        )
    }
}

@Composable
private fun ImportProgressDialog(progress: ImportProgress) {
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
            modifier = Modifier.testTag("import_progress_dialog")
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(22.dp),
                        strokeWidth = 2.5.dp,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = stringResource(R.string.import_working_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                Text(
                    text = progress.status,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                val total = progress.totalPages
                if (total != null && total > 0) {
                    val animatedProgress by animateFloatAsState(
                        targetValue = (progress.currentPage.toFloat() / total.toFloat()).coerceIn(0f, 1f),
                        animationSpec = spring(stiffness = Spring.StiffnessLow),
                        label = "ImportProgress"
                    )
                    LinearProgressIndicator(
                        progress = { animatedProgress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(7.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = GlassSurface,
                        strokeCap = StrokeCap.Round
                    )
                    Text(
                        text = "Page ${progress.currentPage} of $total",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(7.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = GlassSurface,
                        strokeCap = StrokeCap.Round
                    )
                    if (progress.currentPage > 0) {
                        Text(
                            text = "${progress.currentPage} pages extracted",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
    }
}
