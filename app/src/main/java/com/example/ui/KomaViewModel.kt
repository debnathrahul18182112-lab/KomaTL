package com.example.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.AppSettings
import com.example.data.ChapterExporter
import com.example.data.ChapterRepository
import com.example.data.ExportFormat
import com.example.data.ExportProgress
import com.example.data.ExportResult
import com.example.data.ImportProgress
import com.example.data.ImportResult
import com.example.data.KomaVaultBridge
import com.example.data.KomaVaultOpenResult
import com.example.data.MangaChapter
import com.example.data.MangaImporter
import com.example.data.MangaPageItem
import com.example.data.ModelPreset
import com.example.data.SettingsRepository
import com.example.translation.QueueEngineEvent
import com.example.translation.QueueEngineState
import com.example.translation.TranslationQueueManager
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
    val importProgress: ImportProgress? = null,
    val exportProgress: ExportProgress? = null,
    val komaVaultProgress: ExportProgress? = null,
    val komaVaultInstallChapter: MangaChapter? = null,
    val activeReaderChapterId: String? = null,
    val readerPages: List<MangaPageItem> = emptyList(),
    val isExporting: Boolean = false,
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
}

class KomaViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val chapterRepository = ChapterRepository(appContext)
    private val settingsRepository = SettingsRepository(appContext)
    private val mangaImporter = MangaImporter(appContext)
    private val chapterExporter = ChapterExporter(appContext)

    private val _uiState = MutableStateFlow(KomaUiState())
    val uiState: StateFlow<KomaUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<KomaUiEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<KomaUiEvent> = _events.asSharedFlow()

    init {
        loadInitialData()
        observeTranslationEngine()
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
        if (!KomaVaultBridge.isKomaVaultInstalled(appContext)) {
            _uiState.update { it.copy(komaVaultInstallChapter = chapter) }
            return
        }
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    komaVaultProgress = ExportProgress("Preparing \"${chapter.title}\" for KomaVault…")
                )
            }
            val result = KomaVaultBridge.openChapterInKomaVault(appContext, chapter) { progress ->
                _uiState.update { it.copy(komaVaultProgress = progress) }
            }
            _uiState.update { it.copy(komaVaultProgress = null) }
            when (result) {
                is KomaVaultOpenResult.Opened -> {
                    _events.emit(
                        KomaUiEvent.ShowSnackbar(
                            "Opened \"${result.chapterTitle}\" in KomaVault (${result.translatedPages}/${result.totalPages} translated)"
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

    fun importDocument(uri: Uri) {
        if (_uiState.value.importProgress != null) return
        viewModelScope.launch {
            _uiState.update { it.copy(importProgress = ImportProgress("Preparing import…")) }
            val result = mangaImporter.importDocument(uri) { progress ->
                _uiState.update { it.copy(importProgress = progress) }
            }
            handleImportResult(result)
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

    private suspend fun handleImportResult(result: ImportResult) {
        when (result) {
            is ImportResult.Success -> {
                val updated = chapterRepository.addChapter(result.chapter)
                _uiState.update {
                    it.copy(
                        chapters = updated.chapters,
                        queuedChapterIds = updated.queuedChapterIds,
                        importProgress = null
                    )
                }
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
}
