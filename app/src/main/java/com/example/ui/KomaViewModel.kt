package com.example.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.BuildConfig
import com.example.data.AppSettings
import com.example.data.AppThemePreset
import com.example.data.ChapterExporter
import com.example.data.ChapterRepository
import com.example.data.ExportFormat
import com.example.data.ExportProgress
import com.example.data.ExportResult
import com.example.data.GoogleAccountSyncHelper
import com.example.data.GoogleSignInOutcome
import com.example.data.ImportProgress
import com.example.data.ImportResult
import com.example.data.KomaVaultBridge
import com.example.data.KomaVaultOpenResult
import com.example.data.LineArtSharpenStrength
import com.example.data.MangaChapter
import com.example.data.MangaImporter
import com.example.data.MangaPageItem
import com.example.data.ModelPreset
import com.example.data.SettingsRepository
import com.example.data.SharedGistSyncService
import com.example.data.TranslationEngineMode
import com.example.data.UpscaleTargetResolution
import com.example.translation.ChapterEnhanceEvent
import com.example.translation.ChapterEnhanceProgress
import com.example.translation.ColorMergeEngine
import com.example.translation.ColorMergeEvent
import com.example.translation.ColorMergeState
import com.example.translation.EsrganModelState
import com.example.translation.MangaImageEnhancer
import com.example.translation.QueueEngineEvent
import com.example.translation.QueueEngineState
import com.example.translation.RealEsrganUpscaler
import com.example.translation.TranslationQueueManager
import com.example.update.AppUpdateChecker
import com.example.update.AppUpdateInfo
import com.example.update.UpdateCheckResult
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class KomaUiState(
    val chapters: List<MangaChapter> = emptyList(),
    val queuedChapterIds: List<String> = emptyList(),
    val settings: AppSettings = AppSettings(),
    val queueEngine: QueueEngineState = QueueEngineState(),
    val colorMerge: ColorMergeState = ColorMergeState(),
    val isCheckingUpdates: Boolean = false,
    val availableUpdate: AppUpdateInfo? = null,
    val showUpdateDialog: Boolean = false,
    val updateStatusText: String? = null,
    val updateStatusIsError: Boolean = false,
    val importProgress: ImportProgress? = null,
    val exportProgress: ExportProgress? = null,
    val enhanceProgress: ChapterEnhanceProgress? = null,
    val esrganModelState: EsrganModelState = EsrganModelState(),
    val komaVaultProgress: ExportProgress? = null,
    val komaVaultInstallChapter: MangaChapter? = null,
    val incomingImportedChapter: MangaChapter? = null,
    val activeReaderChapterId: String? = null,
    val readerPages: List<MangaPageItem> = emptyList(),
    val isExporting: Boolean = false,
    val isSyncing: Boolean = false,
    val searchQuery: String = "",
    val isLoaded: Boolean = false
) {
    val queuedChapters: List<MangaChapter>
        get() {
            val map = chapters.associateBy { it.id }
            return queuedChapterIds.mapNotNull { map[it] }
        }

    val filteredChapters: List<MangaChapter>
        get() {
            val q = searchQuery.trim()
            if (q.isEmpty()) return chapters
            return chapters.filter {
                it.title.contains(q, ignoreCase = true) ||
                    it.sourceType.badgeLabel.contains(q, ignoreCase = true)
            }
        }

    val activeReaderChapter: MangaChapter?
        get() = activeReaderChapterId?.let { id -> chapters.firstOrNull { it.id == id } }
}

sealed interface KomaUiEvent {
    data class ShowSnackbar(val message: String) : KomaUiEvent
    data object LaunchSystemGoogleAccountPicker : KomaUiEvent
}

class KomaViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val chapterRepository = ChapterRepository(appContext)
    private val settingsRepository = SettingsRepository(appContext)
    private val mangaImporter = MangaImporter(appContext)
    private val chapterExporter = ChapterExporter(appContext)
    private val sharedGistSync = SharedGistSyncService()
    private val appUpdateChecker = AppUpdateChecker()

    // In-memory session update check throttling (10 min) & session-only dismissal tracking
    private var lastUpdateCheckTimeMs: Long = 0L
    private var dismissedVersionCode: Int? = null
    private var dismissedVersionName: String? = null

    private companion object {
        private const val UPDATE_RESUME_THROTTLE_MS = 10L * 60L * 1000L
    }

    private val _uiState = MutableStateFlow(
        KomaUiState(settings = settingsRepository.loadSettings())
    )
    val uiState: StateFlow<KomaUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<KomaUiEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<KomaUiEvent> = _events.asSharedFlow()

    init {
        RealEsrganUpscaler.refreshModelStatus(appContext)
        loadInitialData()
        observeTranslationEngine()
        // Always fire an automatic update check immediately on cold app launch
        checkForUpdates(isManual = false)
    }

    private fun loadInitialData() {
        viewModelScope.launch {
            val indexState = chapterRepository.loadIndex()
            val settings = settingsRepository.loadSettings()
            _uiState.update {
                it.copy(
                    chapters = indexState.chapters,
                    queuedChapterIds = indexState.queuedChapterIds,
                    settings = settings,
                    isLoaded = true
                )
            }
        }
    }

    private fun observeTranslationEngine() {
        viewModelScope.launch {
            TranslationQueueManager.state.collect { engineState ->
                _uiState.update { it.copy(queueEngine = engineState) }
            }
        }

        viewModelScope.launch {
            TranslationQueueManager.events.collect { event ->
                when (event) {
                    is QueueEngineEvent.Message -> {
                        _events.emit(KomaUiEvent.ShowSnackbar(event.text))
                    }

                    QueueEngineEvent.ChapterProgressChanged -> {
                        refreshChaptersAndReader()
                    }
                }
            }
        }

        viewModelScope.launch {
            ColorMergeEngine.state.collect { mergeState ->
                _uiState.update { it.copy(colorMerge = mergeState) }
            }
        }

        viewModelScope.launch {
            ColorMergeEngine.events.collect { event ->
                when (event) {
                    is ColorMergeEvent.Message -> {
                        _events.emit(KomaUiEvent.ShowSnackbar(event.text))
                    }

                    ColorMergeEvent.ProgressChanged -> {
                        refreshChaptersAndReader()
                    }

                    is ColorMergeEvent.Completed -> {
                        refreshChaptersAndReader()
                        _events.emit(
                            KomaUiEvent.ShowSnackbar(
                                "Color merge complete: \"${event.coloredChapterTitle}\" (${event.mergedPages}/${event.totalPages} pages)"
                            )
                        )
                    }
                }
            }
        }

        viewModelScope.launch {
            MangaImageEnhancer.chapterState.collect { enhanceState ->
                _uiState.update { it.copy(enhanceProgress = enhanceState.toProgressOrNull()) }
            }
        }

        viewModelScope.launch {
            MangaImageEnhancer.chapterEvents.collect { event ->
                when (event) {
                    is ChapterEnhanceEvent.Completed -> {
                        refreshChaptersAndReader()
                        val modeLabel = if (event.usedAiModel) "AI Upscaled" else "Enhanced"
                        _events.emit(
                            KomaUiEvent.ShowSnackbar(
                                "$modeLabel ${event.enhancedPages}/${event.totalPages} pages in \"${event.chapterTitle}\""
                            )
                        )
                    }

                    is ChapterEnhanceEvent.Error -> {
                        _events.emit(KomaUiEvent.ShowSnackbar(event.message))
                    }

                    ChapterEnhanceEvent.Cancelled -> {
                        _events.emit(KomaUiEvent.ShowSnackbar("Chapter enhancement canceled."))
                    }
                }
            }
        }

        viewModelScope.launch {
            RealEsrganUpscaler.modelState.collect { modelState ->
                _uiState.update { it.copy(esrganModelState = modelState) }
            }
        }
    }

    private suspend fun refreshChaptersAndReader() {
        val indexState = chapterRepository.loadIndex()
        val readerId = _uiState.value.activeReaderChapterId
        val updatedPages = if (readerId != null) {
            chapterRepository.getChapterPages(readerId)
        } else {
            emptyList()
        }
        _uiState.update {
            it.copy(
                chapters = indexState.chapters,
                queuedChapterIds = indexState.queuedChapterIds,
                readerPages = if (readerId != null) updatedPages else it.readerPages
            )
        }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun openReader(chapter: MangaChapter) {
        viewModelScope.launch {
            val pages = chapterRepository.getChapterPages(chapter.id)
            _uiState.update {
                it.copy(
                    activeReaderChapterId = chapter.id,
                    readerPages = pages
                )
            }
        }
    }

    fun closeReader() {
        _uiState.update {
            it.copy(
                activeReaderChapterId = null,
                readerPages = emptyList()
            )
        }
    }

    fun translateChapter(chapter: MangaChapter) {
        TranslationQueueManager.enqueueAndStart(appContext, chapter.id)
    }

    fun startOrResumeQueue() {
        TranslationQueueManager.startOrResume(appContext)
    }

    fun pauseQueue() {
        TranslationQueueManager.pause()
    }

    fun cancelActiveTranslation() {
        TranslationQueueManager.cancel()
    }

    fun startColorMerge(
        enChapter: MangaChapter,
        coloredChapter: MangaChapter,
        pageOffset: Int,
        useAiSmartMatch: Boolean
    ) {
        val currentSettings = settingsRepository.loadSettings()
        ColorMergeEngine.startMerge(
            context = appContext,
            enChapter = enChapter,
            coloredChapter = coloredChapter,
            pageOffset = pageOffset,
            useAiSmartMatch = useAiSmartMatch,
            settings = currentSettings
        )
    }

    fun cancelColorMerge() {
        ColorMergeEngine.cancel()
    }

    fun resetColorMergeBanner() {
        ColorMergeEngine.resetCompletedBanner()
    }

    fun checkForUpdates(isManual: Boolean = false) {
        if (_uiState.value.isCheckingUpdates) return
        val now = System.currentTimeMillis()
        if (!isManual && lastUpdateCheckTimeMs > 0L && (now - lastUpdateCheckTimeMs) < UPDATE_RESUME_THROTTLE_MS) {
            return
        }

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isCheckingUpdates = true,
                    updateStatusText = if (isManual) null else it.updateStatusText,
                    updateStatusIsError = if (isManual) false else it.updateStatusIsError
                )
            }

            val result = appUpdateChecker.checkForUpdates()
            lastUpdateCheckTimeMs = System.currentTimeMillis()

            when (result) {
                is UpdateCheckResult.UpdateAvailable -> {
                    val info = result.info
                    val isDismissedForExactSessionRelease = !isManual && (
                        if (info.latestVersionCode > 0) {
                            dismissedVersionCode == info.latestVersionCode
                        } else {
                            dismissedVersionName != null && info.latestVersion == dismissedVersionName
                        }
                        )
                    _uiState.update {
                        it.copy(
                            isCheckingUpdates = false,
                            availableUpdate = info,
                            showUpdateDialog = isManual || !isDismissedForExactSessionRelease,
                            updateStatusText = "New release v${info.latestVersion} ready to install in-app",
                            updateStatusIsError = false
                        )
                    }
                }

                is UpdateCheckResult.UpToDate -> {
                    if (isManual) {
                        val upToDateMsg = "You're on the latest version (v${BuildConfig.VERSION_NAME})"
                        _uiState.update {
                            it.copy(
                                isCheckingUpdates = false,
                                availableUpdate = null,
                                showUpdateDialog = false,
                                updateStatusText = upToDateMsg,
                                updateStatusIsError = false
                            )
                        }
                        _events.emit(KomaUiEvent.ShowSnackbar(upToDateMsg))
                    } else {
                        _uiState.update { it.copy(isCheckingUpdates = false) }
                    }
                }

                is UpdateCheckResult.Error -> {
                    if (isManual) {
                        _uiState.update {
                            it.copy(
                                isCheckingUpdates = false,
                                updateStatusText = result.message,
                                updateStatusIsError = true
                            )
                        }
                    } else {
                        _uiState.update { it.copy(isCheckingUpdates = false) }
                    }
                }
            }
        }
    }

    fun checkForUpdatesOnResumeIfStale() {
        val now = System.currentTimeMillis()
        if (lastUpdateCheckTimeMs == 0L || (now - lastUpdateCheckTimeMs) >= UPDATE_RESUME_THROTTLE_MS) {
            checkForUpdates(isManual = false)
        }
    }

    fun dismissUpdateDialog() {
        val current = _uiState.value.availableUpdate
        if (current != null) {
            if (current.latestVersionCode > 0) {
                dismissedVersionCode = current.latestVersionCode
            }
            dismissedVersionName = current.latestVersion
        }
        _uiState.update { it.copy(showUpdateDialog = false) }
    }

    fun markUpdateInstallerOpened(message: String) {
        _uiState.update {
            it.copy(
                showUpdateDialog = false,
                updateStatusText = message,
                updateStatusIsError = false
            )
        }
    }

    fun retranslatePage(chapter: MangaChapter, pageIndex: Int) {
        TranslationQueueManager.retranslateSinglePage(
            context = appContext,
            chapter = chapter,
            pageIndex = pageIndex
        ) { _, message ->
            viewModelScope.launch {
                refreshChaptersAndReader()
                _events.emit(KomaUiEvent.ShowSnackbar(message))
            }
        }
    }

    fun exportChapterToDocument(chapter: MangaChapter, format: ExportFormat, outputUri: Uri) {
        if (_uiState.value.isExporting) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isExporting = true,
                    exportProgress = ExportProgress("Preparing ${format.badge} export…")
                )
            }
            val result = chapterExporter.exportToDocumentUri(chapter, format, outputUri) { progress ->
                _uiState.update { it.copy(exportProgress = progress) }
            }
            handleExportResult(result)
        }
    }

    fun exportChapterToGallery(chapter: MangaChapter, format: ExportFormat) {
        if (_uiState.value.isExporting) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isExporting = true,
                    exportProgress = ExportProgress("Saving ${format.badge} images to Gallery…")
                )
            }
            val result = chapterExporter.exportToGallery(chapter, format) { progress ->
                _uiState.update { it.copy(exportProgress = progress) }
            }
            handleExportResult(result)
        }
    }

    private suspend fun handleExportResult(result: ExportResult) {
        _uiState.update { it.copy(isExporting = false, exportProgress = null) }
        when (result) {
            is ExportResult.Success -> {
                _events.emit(
                    KomaUiEvent.ShowSnackbar(
                        "${result.destinationHint} (${result.translatedPackaged}/${result.totalPackaged} translated pages)"
                    )
                )
            }

            is ExportResult.Error -> {
                _events.emit(KomaUiEvent.ShowSnackbar(result.message))
            }
        }
    }

    fun openChapterInKomaVault(chapter: MangaChapter) {
        if (_uiState.value.komaVaultProgress != null) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    komaVaultProgress = ExportProgress("Preparing \"${chapter.title}\" for Yomi…")
                )
            }
            val result = KomaVaultBridge.openChapterInKomaVault(appContext, chapter) { progress ->
                _uiState.update { it.copy(komaVaultProgress = progress) }
            }
            _uiState.update { it.copy(komaVaultProgress = null) }
            when (result) {
                is KomaVaultOpenResult.OpenedInKomaVault -> {
                    _events.emit(
                        KomaUiEvent.ShowSnackbar(
                            "Opened \"${result.chapterTitle}\" in Yomi (${result.translatedPages}/${result.totalPages} translated)"
                        )
                    )
                }

                is KomaVaultOpenResult.OpenedChooserFallback -> {
                    _events.emit(
                        KomaUiEvent.ShowSnackbar(
                            "Shared \"${result.chapterTitle}-EN.cbz\" (${result.translatedPages}/${result.totalPages} translated)"
                        )
                    )
                }

                is KomaVaultOpenResult.NotInstalled -> {
                    _uiState.update { it.copy(komaVaultInstallChapter = result.chapter) }
                }

                is KomaVaultOpenResult.Error -> {
                    _events.emit(KomaUiEvent.ShowSnackbar(result.message))
                }
            }
        }
    }

    fun dismissKomaVaultInstallDialog() {
        _uiState.update { it.copy(komaVaultInstallChapter = null) }
    }

    fun dismissIncomingChapterBanner() {
        _uiState.update { it.copy(incomingImportedChapter = null) }
    }

    fun importDocument(
        uri: Uri,
        onImported: ((MangaChapter) -> Unit)? = null
    ) {
        if (_uiState.value.importProgress != null) return
        viewModelScope.launch {
            _uiState.update { it.copy(importProgress = ImportProgress("Preparing import…")) }
            val result = mangaImporter.importDocument(uri) { progress ->
                _uiState.update { it.copy(importProgress = progress) }
            }
            handleImportResult(result, fromExternalIntent = false, onImported = onImported)
        }
    }

    fun importIncomingDocument(uri: Uri, chapterTitle: String?) {
        viewModelScope.launch {
            val label = chapterTitle?.takeIf { it.isNotBlank() } ?: "incoming chapter"
            _uiState.update { it.copy(importProgress = ImportProgress("Importing $label…")) }
            val result = mangaImporter.importDocument(
                uri = uri,
                titleOverride = chapterTitle
            ) { progress ->
                _uiState.update { it.copy(importProgress = progress) }
            }
            handleImportResult(result, fromExternalIntent = true)
        }
    }

    fun importGalleryImages(uris: List<Uri>) {
        if (uris.isEmpty() || _uiState.value.importProgress != null) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(importProgress = ImportProgress("Preparing ${uris.size} images…", 0, uris.size))
            }
            val result = mangaImporter.importGalleryImages(uris) { progress ->
                _uiState.update { it.copy(importProgress = progress) }
            }
            handleImportResult(result)
        }
    }

    private suspend fun handleImportResult(
        result: ImportResult,
        fromExternalIntent: Boolean = false,
        onImported: ((MangaChapter) -> Unit)? = null
    ) {
        when (result) {
            is ImportResult.Success -> {
                val updated = chapterRepository.addChapter(result.chapter)
                _uiState.update {
                    it.copy(
                        chapters = updated.chapters,
                        queuedChapterIds = updated.queuedChapterIds,
                        importProgress = null,
                        incomingImportedChapter = if (fromExternalIntent) result.chapter else it.incomingImportedChapter
                    )
                }
                onImported?.invoke(result.chapter)
                _events.emit(
                    KomaUiEvent.ShowSnackbar(
                        "Imported \"${result.chapter.title}\" (${result.chapter.totalPages} pages)"
                    )
                )
            }

            is ImportResult.Error -> {
                _uiState.update { it.copy(importProgress = null) }
                _events.emit(KomaUiEvent.ShowSnackbar(result.message))
            }
        }
    }

    fun deleteChapter(chapter: MangaChapter) {
        viewModelScope.launch {
            if (_uiState.value.queueEngine.activeChapterId == chapter.id) {
                TranslationQueueManager.cancel()
            }
            val updated = chapterRepository.deleteChapter(chapter.id)
            _uiState.update {
                it.copy(
                    chapters = updated.chapters,
                    queuedChapterIds = updated.queuedChapterIds,
                    activeReaderChapterId = if (it.activeReaderChapterId == chapter.id) null else it.activeReaderChapterId
                )
            }
            _events.emit(KomaUiEvent.ShowSnackbar("Deleted \"${chapter.title}\""))
        }
    }

    fun toggleQueueChapter(chapter: MangaChapter) {
        viewModelScope.launch {
            val wasQueued = chapter.id in _uiState.value.queuedChapterIds
            if (wasQueued && _uiState.value.queueEngine.activeChapterId == chapter.id) {
                TranslationQueueManager.pause()
            }
            val updated = chapterRepository.toggleQueueChapter(chapter.id)
            _uiState.update {
                it.copy(
                    chapters = updated.chapters,
                    queuedChapterIds = updated.queuedChapterIds
                )
            }
            val msg = if (wasQueued) {
                "Removed \"${chapter.title}\" from queue"
            } else {
                "Queued \"${chapter.title}\" for English translation"
            }
            _events.emit(KomaUiEvent.ShowSnackbar(msg))
        }
    }

    fun moveQueuedChapter(chapterId: String, delta: Int) {
        viewModelScope.launch {
            val updated = chapterRepository.moveQueuedChapter(chapterId, delta)
            _uiState.update {
                it.copy(
                    chapters = updated.chapters,
                    queuedChapterIds = updated.queuedChapterIds
                )
            }
        }
    }

    fun clearQueue() {
        viewModelScope.launch {
            TranslationQueueManager.cancel()
            val updated = chapterRepository.clearQueue()
            _uiState.update {
                it.copy(
                    chapters = updated.chapters,
                    queuedChapterIds = updated.queuedChapterIds
                )
            }
            _events.emit(KomaUiEvent.ShowSnackbar("Translation queue cleared"))
        }
    }

    fun addApiKey(rawKey: String, label: String) {
        val cleaned = rawKey.trim()
        if (cleaned.isEmpty()) return
        val updated = settingsRepository.addApiKey(cleaned, label)
        TranslationQueueManager.clearError()
        _uiState.update { it.copy(settings = updated) }
        viewModelScope.launch {
            _events.emit(KomaUiEvent.ShowSnackbar("Gemini API key saved locally"))
        }
    }

    fun deleteApiKey(id: String) {
        val updated = settingsRepository.deleteApiKey(id)
        _uiState.update { it.copy(settings = updated) }
        viewModelScope.launch {
            _events.emit(KomaUiEvent.ShowSnackbar("API key removed"))
        }
    }

    fun moveApiKey(id: String, delta: Int) {
        val updated = settingsRepository.moveApiKey(id, delta)
        _uiState.update { it.copy(settings = updated) }
    }

    fun selectModelPreset(preset: ModelPreset) {
        val updated = settingsRepository.updateModelPreset(preset)
        _uiState.update { it.copy(settings = updated) }
    }

    fun selectFetchedModel(modelId: String) {
        val updated = settingsRepository.selectFetchedModel(modelId)
        _uiState.update { it.copy(settings = updated) }
        viewModelScope.launch {
            _events.emit(KomaUiEvent.ShowSnackbar("Selected model: $modelId"))
        }
    }

    fun updateCustomModelId(modelId: String) {
        val updated = settingsRepository.updateCustomModelId(modelId)
        _uiState.update { it.copy(settings = updated) }
    }

    fun setTranslateSfx(enabled: Boolean) {
        val updated = settingsRepository.updateTranslateSfx(enabled)
        _uiState.update { it.copy(settings = updated) }
    }

    fun setAutoRetryRateLimit(enabled: Boolean) {
        val updated = settingsRepository.updateAutoRetryRateLimit(enabled)
        _uiState.update { it.copy(settings = updated) }
    }

    fun selectEngineMode(mode: TranslationEngineMode) {
        val updated = settingsRepository.updateEngineMode(mode)
        TranslationQueueManager.clearError()
        _uiState.update { it.copy(settings = updated) }
        viewModelScope.launch {
            _events.emit(KomaUiEvent.ShowSnackbar("Engine mode: ${mode.title}"))
        }
    }

    fun updateGroqApiKey(rawKey: String) {
        val cleaned = rawKey.trim()
        val updated = settingsRepository.updateGroqApiKey(cleaned)
        TranslationQueueManager.clearError()
        _uiState.update { it.copy(settings = updated) }
        viewModelScope.launch {
            val msg = if (cleaned.isEmpty()) "Groq API key cleared" else "Groq API key saved locally"
            _events.emit(KomaUiEvent.ShowSnackbar(msg))
        }
    }

    fun updateCloudflareConfig(rawAccountId: String, rawApiToken: String) {
        val cleanedId = rawAccountId.trim()
        val cleanedToken = rawApiToken.trim()
        val updated = settingsRepository.updateCloudflareConfig(cleanedId, cleanedToken)
        TranslationQueueManager.clearError()
        _uiState.update { it.copy(settings = updated) }
        viewModelScope.launch {
            val msg = when {
                cleanedId.isEmpty() && cleanedToken.isEmpty() ->
                    "Cloudflare Workers AI credentials cleared"
                cleanedId.isNotEmpty() && cleanedToken.isNotEmpty() ->
                    "Cloudflare Workers AI credentials saved locally"
                else ->
                    "Saved — add both Account ID and API Token to activate Cloudflare Workers AI"
            }
            _events.emit(KomaUiEvent.ShowSnackbar(msg))
        }
    }

    fun updateSarvamApiKey(rawKey: String) {
        val cleaned = rawKey.trim()
        val updated = settingsRepository.updateSarvamApiKey(cleaned)
        TranslationQueueManager.clearError()
        _uiState.update { it.copy(settings = updated) }
        viewModelScope.launch {
            val msg = if (cleaned.isEmpty()) "Sarvam.ai API key cleared" else "Sarvam.ai API key saved locally"
            _events.emit(KomaUiEvent.ShowSnackbar(msg))
        }
    }

    fun updateOpenRouterApiKey(rawKey: String) {
        val cleaned = rawKey.trim()
        val updated = settingsRepository.updateOpenRouterApiKey(cleaned)
        TranslationQueueManager.clearError()
        _uiState.update { it.copy(settings = updated) }
        viewModelScope.launch {
            val msg = if (cleaned.isEmpty()) "OpenRouter API key cleared" else "OpenRouter API key saved locally"
            _events.emit(KomaUiEvent.ShowSnackbar(msg))
        }
    }

    fun updateCharacterGlossary(glossary: String) {
        val cleaned = glossary.trim()
        val updated = settingsRepository.updateCharacterGlossary(cleaned)
        _uiState.update { it.copy(settings = updated) }
        viewModelScope.launch {
            val msg = if (cleaned.isEmpty()) {
                "Character glossary cleared"
            } else {
                "Character glossary saved locally"
            }
            _events.emit(KomaUiEvent.ShowSnackbar(msg))
        }
    }

    fun selectUpscaleResolution(resolution: UpscaleTargetResolution) {
        val updated = settingsRepository.updateUpscaleResolution(resolution)
        _uiState.update { it.copy(settings = updated) }
    }

    fun setEnhanceColorContrast(enabled: Boolean) {
        val updated = settingsRepository.updateEnhanceColorContrast(enabled)
        _uiState.update { it.copy(settings = updated) }
    }

    fun selectSharpenStrength(strength: LineArtSharpenStrength) {
        val updated = settingsRepository.updateSharpenStrength(strength)
        _uiState.update { it.copy(settings = updated) }
    }

    fun setUseRealEsrganAi(enabled: Boolean) {
        val updated = settingsRepository.updateUseRealEsrganAi(enabled)
        _uiState.update { it.copy(settings = updated) }
    }

    fun downloadRealEsrganModel() {
        if (RealEsrganUpscaler.modelState.value.isDownloading) return
        viewModelScope.launch {
            val result = RealEsrganUpscaler.downloadModel(appContext)
            result.fold(
                onSuccess = {
                    val updated = settingsRepository.updateUseRealEsrganAi(true)
                    _uiState.update { it.copy(settings = updated) }
                    _events.emit(
                        KomaUiEvent.ShowSnackbar("Real-ESRGAN 4x AI Upscaler ready (~5 MB)")
                    )
                },
                onFailure = { err ->
                    _events.emit(
                        KomaUiEvent.ShowSnackbar(
                            err.message ?: "Failed to download Real-ESRGAN AI model."
                        )
                    )
                }
            )
        }
    }

    fun enhanceChapter(chapter: MangaChapter) {
        if (MangaImageEnhancer.chapterState.value.isRunning) {
            viewModelScope.launch {
                _events.emit(KomaUiEvent.ShowSnackbar("Another chapter enhancement is already running."))
            }
            return
        }
        val currentSettings = settingsRepository.loadSettings()
        MangaImageEnhancer.startChapterEnhance(
            context = appContext,
            chapter = chapter,
            settings = currentSettings
        )
    }

    fun cancelEnhanceChapter() {
        MangaImageEnhancer.cancelChapterEnhance()
    }

    fun selectThemePreset(preset: AppThemePreset) {
        val updated = settingsRepository.updateThemePreset(preset)
        _uiState.update { it.copy(settings = updated) }
    }

    fun signInWithGoogle(activityContext: Context) {
        if (_uiState.value.isSyncing) return
        viewModelScope.launch {
            _uiState.update { it.copy(isSyncing = true) }
            val outcome = GoogleAccountSyncHelper.signInWithGoogle(activityContext)
            _uiState.update { it.copy(isSyncing = false) }
            when (outcome) {
                is GoogleSignInOutcome.Success -> {
                    val updated = settingsRepository.saveGoogleAccount(
                        email = outcome.account.email,
                        displayName = outcome.account.displayName,
                        photoUrl = outcome.account.photoUrl
                    )
                    _uiState.update { it.copy(settings = updated) }
                    _events.emit(KomaUiEvent.ShowSnackbar("Signed in as ${outcome.account.email}"))
                }

                GoogleSignInOutcome.Canceled -> {
                    _events.emit(KomaUiEvent.ShowSnackbar("Google Sign-In was canceled."))
                }

                GoogleSignInOutcome.FallbackToAccountPicker -> {
                    _events.emit(KomaUiEvent.LaunchSystemGoogleAccountPicker)
                }
            }
        }
    }

    fun completeGoogleAccountFallbackSignIn(email: String) {
        val cleaned = email.trim()
        if (cleaned.isEmpty()) return
        val displayName = cleaned.substringBefore("@").ifBlank { "Google Account" }
        val updated = settingsRepository.saveGoogleAccount(
            email = cleaned,
            displayName = displayName,
            photoUrl = ""
        )
        _uiState.update { it.copy(settings = updated) }
        viewModelScope.launch {
            _events.emit(KomaUiEvent.ShowSnackbar("Signed in as $cleaned"))
        }
    }

    fun signOutGoogle() {
        viewModelScope.launch {
            GoogleAccountSyncHelper.signOut(appContext)
            val updated = settingsRepository.clearGoogleAccount()
            _uiState.update { it.copy(settings = updated) }
            _events.emit(KomaUiEvent.ShowSnackbar("Signed out of Google account"))
        }
    }

    fun syncNow() {
        if (_uiState.value.isSyncing) return
        viewModelScope.launch {
            _uiState.update { it.copy(isSyncing = true) }
            val currentSettings = settingsRepository.loadSettings()
            val chapters = _uiState.value.chapters
            if (currentSettings.hasGistConfig) {
                val result = sharedGistSync.pushToSharedGist(
                    token = currentSettings.gistToken,
                    existingGistId = currentSettings.gistId,
                    settings = currentSettings,
                    chapters = chapters
                )
                _uiState.update { it.copy(isSyncing = false) }
                result.fold(
                    onSuccess = { outcome ->
                        var updated = settingsRepository.saveGistConfig(
                            currentSettings.gistToken,
                            outcome.gistId
                        )
                        updated = settingsRepository.updateLastSyncAt(outcome.syncedAt)
                        _uiState.update { it.copy(settings = updated) }
                        val acct = currentSettings.signedInEmail.ifBlank { "account" }
                        _events.emit(
                            KomaUiEvent.ShowSnackbar(
                                "Synced $acct with shared Gist (${outcome.gistId.take(8)}…)"
                            )
                        )
                    },
                    onFailure = { err ->
                        _events.emit(KomaUiEvent.ShowSnackbar(err.message ?: "Cloud sync failed"))
                    }
                )
            } else {
                val now = System.currentTimeMillis()
                val updated = settingsRepository.updateLastSyncAt(now)
                _uiState.update { it.copy(settings = updated, isSyncing = false) }
                _events.emit(
                    KomaUiEvent.ShowSnackbar(
                        "Synced ${chapters.size} chapter(s) locally — add your shared Yomi Gist below for cloud sync"
                    )
                )
            }
        }
    }

    fun saveGistConfig(token: String, gistId: String) {
        val updated = settingsRepository.saveGistConfig(token, gistId)
        _uiState.update { it.copy(settings = updated) }
        viewModelScope.launch {
            _events.emit(KomaUiEvent.ShowSnackbar("Shared Gist sync settings saved"))
        }
    }

    fun pushGistBackup(token: String, gistId: String) {
        if (_uiState.value.isSyncing) return
        val saved = settingsRepository.saveGistConfig(token, gistId)
        _uiState.update { it.copy(settings = saved, isSyncing = true) }
        viewModelScope.launch {
            val result = sharedGistSync.pushToSharedGist(
                token = saved.gistToken,
                existingGistId = saved.gistId,
                settings = saved,
                chapters = _uiState.value.chapters
            )
            _uiState.update { it.copy(isSyncing = false) }
            result.fold(
                onSuccess = { outcome ->
                    var updated = settingsRepository.saveGistConfig(saved.gistToken, outcome.gistId)
                    updated = settingsRepository.updateLastSyncAt(outcome.syncedAt)
                    _uiState.update { it.copy(settings = updated) }
                    _events.emit(
                        KomaUiEvent.ShowSnackbar(
                            "${outcome.message} (${outcome.gistId.take(8)}… • ${outcome.chaptersSynced} chapters)"
                        )
                    )
                },
                onFailure = { err ->
                    _events.emit(KomaUiEvent.ShowSnackbar(err.message ?: "Gist push failed"))
                }
            )
        }
    }

    fun pullGistBackup(token: String, gistId: String) {
        if (_uiState.value.isSyncing) return
        val saved = settingsRepository.saveGistConfig(token, gistId)
        _uiState.update { it.copy(settings = saved, isSyncing = true) }
        viewModelScope.launch {
            val result = sharedGistSync.pullFromSharedGist(
                token = saved.gistToken,
                gistId = saved.gistId
            )
            _uiState.update { it.copy(isSyncing = false) }
            result.fold(
                onSuccess = { pulled ->
                    val updated = settingsRepository.applyPulledSyncPreferences(
                        modelPresetId = pulled.modelPresetId,
                        customModelId = pulled.customModelId,
                        translateSfx = pulled.translateSfx,
                        autoRetryRateLimit = pulled.autoRetryRateLimit,
                        syncedAt = pulled.syncedAt
                    )
                    _uiState.update { it.copy(settings = updated) }
                    val summary = buildString {
                        append("Pulled shared sync: ")
                        append("${pulled.komaTlChaptersInCloud} Kana chapter(s)")
                        if (pulled.komaVaultComicsInCloud > 0 || pulled.komaVaultSitesInCloud > 0) {
                            append(" • ${pulled.komaVaultComicsInCloud} Yomi comic(s)")
                        }
                    }
                    _events.emit(KomaUiEvent.ShowSnackbar(summary))
                },
                onFailure = { err ->
                    _events.emit(KomaUiEvent.ShowSnackbar(err.message ?: "Gist restore failed"))
                }
            )
        }
    }
}
