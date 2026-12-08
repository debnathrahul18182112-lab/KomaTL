package com.example.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.R
import com.example.data.ChapterExporter
import com.example.data.ImportProgress
import com.example.data.MangaChapter
import com.example.ui.screens.ImportMangaBottomSheet
import com.example.ui.screens.LibraryScreen
import com.example.ui.screens.MangaReaderScreen
import com.example.ui.screens.QueueScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.ObsidianBackground
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianSurface
import com.example.ui.theme.ObsidianSurfaceElevated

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

@Composable
fun KomaApp(
    viewModel: KomaViewModel = viewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    var selectedTab by rememberSaveable { mutableStateOf(KomaTab.LIBRARY) }
    var showImportSheet by remember { mutableStateOf(false) }
    var pendingExportChapter by remember { mutableStateOf<MangaChapter?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }

    val readerChapter = uiState.activeReaderChapter

    // Return to Library tab before exiting when on a secondary tab (and reader is closed)
    BackHandler(enabled = readerChapter == null && selectedTab != KomaTab.LIBRARY) {
        selectedTab = KomaTab.LIBRARY
    }

    // Modern ActivityResult launchers (API 26–36+, zero legacy requestCode)
    val archiveDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importDocument(uri)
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

    val exportCbzLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        val chapterToExport = pendingExportChapter
        pendingExportChapter = null
        if (uri != null && chapterToExport != null) {
            viewModel.exportChapterToCbz(chapterToExport, uri)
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
                isExportingCbz = uiState.isExportingCbz,
                onBack = viewModel::closeReader,
                onRetranslatePage = { pageIdx ->
                    viewModel.retranslatePage(readerChapter, pageIdx)
                },
                onExportCbz = {
                    pendingExportChapter = readerChapter
                    exportCbzLauncher.launch(
                        ChapterExporter.buildDefaultCbzFilename(readerChapter.title)
                    )
                }
            )

            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 96.dp, start = 16.dp, end = 16.dp)
            ) { data ->
                Snackbar(
                    snackbarData = data,
                    containerColor = ObsidianSurfaceElevated,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    actionColor = MaterialTheme.colorScheme.primary,
                    shape = RoundedCornerShape(14.dp)
                )
            }
        }
        return
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavRail = maxWidth >= 840.dp

        Row(modifier = Modifier.fillMaxSize()) {
            if (useNavRail) {
                NavigationRail(
                    containerColor = ObsidianSurface,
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
                                selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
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
                containerColor = ObsidianBackground,
                contentWindowInsets = WindowInsets.safeDrawing,
                snackbarHost = {
                    SnackbarHost(hostState = snackbarHostState) { data ->
                        Snackbar(
                            snackbarData = data,
                            containerColor = ObsidianSurfaceElevated,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            actionColor = MaterialTheme.colorScheme.primary,
                            shape = RoundedCornerShape(14.dp)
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
                                    style = MaterialTheme.typography.labelLarge
                                )
                            },
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = Color.White,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.testTag("import_manga_fab")
                        )
                    }
                },
                bottomBar = {
                    if (!useNavRail) {
                        NavigationBar(
                            containerColor = ObsidianSurface,
                            tonalElevation = 0.dp
                        ) {
                            KomaTab.entries.forEach { tab ->
                                val isSelected = selectedTab == tab
                                NavigationBarItem(
                                    selected = isSelected,
                                    onClick = { selectedTab = tab },
                                    icon = {
                                        TabIconWithOptionalBadge(
                                            tab = tab,
                                            selected = isSelected,
                                            queueCount = uiState.queuedChapterIds.size
                                        )
                                    },
                                    label = {
                                        Text(
                                            text = stringResource(tab.labelRes),
                                            style = MaterialTheme.typography.labelLarge
                                        )
                                    },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                        selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                        indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                    ),
                                    modifier = Modifier.testTag("nav_bar_${tab.route}")
                                )
                            }
                        }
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
                        transitionSpec = { fadeIn() togetherWith fadeOut() },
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
                                    onSearchQueryChange = viewModel::updateSearchQuery,
                                    onOpenImportSheet = { showImportSheet = true },
                                    onOpenReader = viewModel::openReader,
                                    onTranslateChapter = { chapter ->
                                        viewModel.translateChapter(chapter)
                                    },
                                    onDeleteChapter = viewModel::deleteChapter
                                )
                            }

                            KomaTab.QUEUE -> {
                                QueueScreen(
                                    allChapters = uiState.chapters,
                                    queuedChapters = uiState.queuedChapters,
                                    queueEngine = uiState.queueEngine,
                                    apiKeyCount = uiState.settings.apiKeys.size,
                                    activeModelId = uiState.settings.activeModelId,
                                    onToggleQueueChapter = viewModel::toggleQueueChapter,
                                    onMoveQueuedChapter = viewModel::moveQueuedChapter,
                                    onStartOrResumeQueue = viewModel::startOrResumeQueue,
                                    onPauseQueue = viewModel::pauseQueue,
                                    onCancelTranslation = viewModel::cancelActiveTranslation,
                                    onClearQueue = viewModel::clearQueue,
                                    onNavigateToSettings = { selectedTab = KomaTab.SETTINGS }
                                )
                            }

                            KomaTab.SETTINGS -> {
                                SettingsScreen(
                                    settings = uiState.settings,
                                    onAddApiKey = viewModel::addApiKey,
                                    onDeleteApiKey = viewModel::deleteApiKey,
                                    onMoveApiKey = viewModel::moveApiKey,
                                    onSelectModelPreset = viewModel::selectModelPreset,
                                    onSelectFetchedModel = viewModel::selectFetchedModel,
                                    onCustomModelChange = viewModel::updateCustomModelId,
                                    onTranslateSfxChange = viewModel::setTranslateSfx,
                                    onAutoRetryChange = viewModel::setAutoRetryRateLimit
                                )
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
                archiveDocumentLauncher.launch(arrayOf("*/*"))
            },
            onPickGalleryPhotos = {
                photoPickerLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
            },
            onPickMultipleImageFiles = {
                multiImageDocumentLauncher.launch(arrayOf("image/*"))
            }
        )
    }

    uiState.importProgress?.let { progress ->
        ImportProgressDialog(progress = progress)
    }
}

@Composable
private fun TabIconWithOptionalBadge(
    tab: KomaTab,
    selected: Boolean,
    queueCount: Int
) {
    val icon = if (selected) tab.selectedIcon else tab.unselectedIcon
    if (tab == KomaTab.QUEUE && queueCount > 0) {
        BadgedBox(
            badge = {
                Badge(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = Color.White
                ) {
                    Text(text = if (queueCount > 99) "99+" else queueCount.toString())
                }
            }
        ) {
            Icon(
                imageVector = icon,
                contentDescription = stringResource(tab.labelRes)
            )
        }
    } else {
        Icon(
            imageVector = icon,
            contentDescription = stringResource(tab.labelRes)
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
        Card(
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = ObsidianSurfaceElevated),
            border = BorderStroke(1.dp, ObsidianBorder),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("import_progress_dialog")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(22.dp),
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
                    LinearProgressIndicator(
                        progress = { (progress.currentPage.toFloat() / total.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = ObsidianSurface,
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
                            .height(6.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = ObsidianSurface,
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
