package com.example.translation

import android.content.Context
import com.example.data.ChapterRepository
import com.example.data.MangaChapter
import com.example.data.SettingsRepository
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class QueueEngineState(
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val activeChapterId: String? = null,
    val activeChapterTitle: String? = null,
    val currentPage: Int = 0,
    val totalPages: Int = 0,
    val activeKeyIndex: Int = 0,
    val totalKeys: Int = 0,
    val statusMessage: String = "",
    val lastError: String? = null,
    val isMissingApiKey: Boolean = false,
    val retranslatingPageIndex: Int? = null,
    val revision: Long = 0L
)

sealed interface QueueEngineEvent {
    data class Message(val text: String) : QueueEngineEvent
    data object ChapterProgressChanged : QueueEngineEvent
}

/**
 * Process-wide singleton coroutine queue manager so manga translation continues smoothly
 * across tab switches and screen transitions, automatically skipping already-translated pages.
 */
object TranslationQueueManager {

    private const val PAGE_COOLDOWN_MS = 2_500L
    private const val TRANSIENT_QUEUE_RETRY_SECONDS = 30

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val translator = GeminiMangaTranslator()

    private val _state = MutableStateFlow(QueueEngineState())
    val state: StateFlow<QueueEngineState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<QueueEngineEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<QueueEngineEvent> = _events.asSharedFlow()

    private var activeJob: Job? = null
    private var singlePageJob: Job? = null
    private var nextKeyPointer: Int = 0

    fun startOrResume(context: Context) {
        val appContext = context.applicationContext
        if (activeJob?.isActive == true) return

        val settings = SettingsRepository(appContext).loadSettings()
        if (settings.apiKeys.isEmpty()) {
            _state.update {
                it.copy(
                    isRunning = false,
                    isPaused = false,
                    lastError = "No Gemini API key configured. Add a key in Settings to translate.",
                    isMissingApiKey = true
                )
            }
            _events.tryEmit(
                QueueEngineEvent.Message("Add a Gemini API key in Settings to start translating")
            )
            return
        }

        _state.update {
            it.copy(
                isRunning = true,
                isPaused = false,
                lastError = null,
                isMissingApiKey = false,
                totalKeys = settings.apiKeys.size,
                statusMessage = "Starting translation queue…"
            )
        }

        TranslationForegroundService.start(appContext)

        activeJob = scope.launch {
            runQueueLoop(appContext)
        }
    }

    fun enqueueAndStart(context: Context, chapterId: String) {
        val appContext = context.applicationContext
        scope.launch {
            val repo = ChapterRepository(appContext)
            repo.enqueueChapter(chapterId)
            _events.tryEmit(QueueEngineEvent.ChapterProgressChanged)

            val settings = SettingsRepository(appContext).loadSettings()
            if (settings.apiKeys.isEmpty()) {
                _state.update {
                    it.copy(
                        lastError = "Chapter queued, but no Gemini API key is configured yet.",
                        isMissingApiKey = true
                    )
                }
                _events.tryEmit(
                    QueueEngineEvent.Message("Chapter queued — add a Gemini API key in Settings to translate")
                )
            } else if (activeJob?.isActive != true) {
                startOrResume(appContext)
            } else {
                _events.tryEmit(QueueEngineEvent.Message("Added to active translation queue"))
            }
        }
    }

    fun pause() {
        val wasRunning = activeJob?.isActive == true
        activeJob?.cancel()
        activeJob = null
        if (wasRunning) {
            _state.update {
                it.copy(
                    isRunning = false,
                    isPaused = true,
                    statusMessage = "Paused — tap Resume to continue from the next untranslated page"
                )
            }
        }
    }

    fun cancel() {
        activeJob?.cancel()
        activeJob = null
        _state.update {
            it.copy(
                isRunning = false,
                isPaused = false,
                activeChapterId = null,
                activeChapterTitle = null,
                currentPage = 0,
                totalPages = 0,
                statusMessage = "",
                lastError = null,
                isMissingApiKey = false
            )
        }
    }

    fun clearError() {
        _state.update { it.copy(lastError = null, isMissingApiKey = false) }
    }

    fun retranslateSinglePage(
        context: Context,
        chapter: MangaChapter,
        pageIndex: Int,
        onComplete: (Boolean, String) -> Unit
    ) {
        val appContext = context.applicationContext
        if (singlePageJob?.isActive == true) {
            onComplete(false, "Another page re-translation is already in progress")
            return
        }

        singlePageJob = scope.launch {
            val settings = SettingsRepository(appContext).loadSettings()
            if (settings.apiKeys.isEmpty()) {
                onComplete(false, "Add a Gemini API key in Settings first")
                return@launch
            }

            val repo = ChapterRepository(appContext)
            val renderer = MangaBubbleRenderer(appContext)
            val pages = repo.getChapterPages(chapter.id)
            val targetPage = pages.getOrNull(pageIndex)
            if (targetPage == null) {
                onComplete(false, "Page not found")
                return@launch
            }

            _state.update {
                it.copy(
                    retranslatingPageIndex = pageIndex,
                    totalKeys = settings.apiKeys.size
                )
            }

            try {
                val result = translator.translatePage(
                    imageFile = targetPage.originalFile,
                    apiKeys = settings.apiKeys,
                    startingKeyIndex = nextKeyPointer,
                    modelId = settings.activeModelId,
                    translateSfx = settings.translateSfx,
                    autoRetryRateLimit = settings.autoRetryRateLimit,
                    onStatusUpdate = { status, keyIdx ->
                        _state.update {
                            it.copy(
                                activeKeyIndex = keyIdx + 1,
                                statusMessage = status
                            )
                        }
                    }
                )

                when (result) {
                    is PageTranslationResult.Success -> {
                        nextKeyPointer = result.usedKeyIndex
                        renderer.renderAndSave(
                            originalFile = targetPage.originalFile,
                            outputFile = targetPage.translatedFile,
                            bubbles = result.bubbles
                        )
                        val refreshedPages = repo.getChapterPages(chapter.id)
                        val doneCount = refreshedPages.count { it.isTranslated }
                        repo.updateTranslatedCount(chapter.id, doneCount)

                        _state.update {
                            it.copy(
                                retranslatingPageIndex = null,
                                revision = it.revision + 1L
                            )
                        }
                        _events.tryEmit(QueueEngineEvent.ChapterProgressChanged)
                        onComplete(true, "Re-translated page ${pageIndex + 1} (${result.bubbles.size} text regions)")
                    }

                    is PageTranslationResult.Failure -> {
                        _state.update { it.copy(retranslatingPageIndex = null) }
                        onComplete(false, result.message)
                    }
                }
            } catch (e: CancellationException) {
                _state.update { it.copy(retranslatingPageIndex = null) }
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(retranslatingPageIndex = null) }
                onComplete(false, "Re-translation failed: ${e.localizedMessage ?: "Unknown error"}")
            }
        }
    }

    private suspend fun runQueueLoop(appContext: Context) {
        val repo = ChapterRepository(appContext)
        val settingsRepo = SettingsRepository(appContext)
        val renderer = MangaBubbleRenderer(appContext)

        try {
            while (true) {
                currentCoroutineContext().ensureActive()

                val indexState = repo.loadIndex()
                val nextChapterId = indexState.queuedChapterIds.firstOrNull()
                if (nextChapterId == null) {
                    _state.update {
                        it.copy(
                            isRunning = false,
                            isPaused = false,
                            activeChapterId = null,
                            activeChapterTitle = null,
                            currentPage = 0,
                            totalPages = 0,
                            statusMessage = "All queued chapters finished!",
                            lastError = null
                        )
                    }
                    _events.tryEmit(QueueEngineEvent.ChapterProgressChanged)
                    return
                }

                val chapter = indexState.chapters.firstOrNull { it.id == nextChapterId }
                if (chapter == null) {
                    repo.removeFromQueue(nextChapterId)
                    continue
                }

                val pages = repo.getChapterPages(chapter.id)
                if (pages.isEmpty()) {
                    repo.removeFromQueue(chapter.id)
                    _events.tryEmit(QueueEngineEvent.ChapterProgressChanged)
                    continue
                }

                val totalPages = pages.size
                var translatedSoFar = pages.count { it.isTranslated }

                _state.update {
                    it.copy(
                        isRunning = true,
                        isPaused = false,
                        activeChapterId = chapter.id,
                        activeChapterTitle = chapter.title,
                        currentPage = translatedSoFar,
                        totalPages = totalPages,
                        statusMessage = if (translatedSoFar > 0) {
                            "Resuming — skipped $translatedSoFar already-translated pages"
                        } else {
                            "Preparing ${chapter.title}…"
                        }
                    )
                }

                for (page in pages) {
                    currentCoroutineContext().ensureActive()

                    // Automatically skip pages that already exist in translated/
                    if (page.isTranslated) {
                        continue
                    }

                    val displayPageNumber = page.pageIndex + 1

                    // Retry this page seamlessly if transient server overload (503/502/504/429)
                    // or a network timeout occurs — NEVER pause the queue for transient errors!
                    while (true) {
                        currentCoroutineContext().ensureActive()

                        // Reload latest settings on every attempt so key additions / model edits apply live
                        val activeSettings = settingsRepo.loadSettings()
                        if (activeSettings.apiKeys.isEmpty()) {
                            _state.update {
                                it.copy(
                                    isRunning = false,
                                    isPaused = true,
                                    totalKeys = 0,
                                    lastError = "No Gemini API keys available. Add a key in Settings to resume.",
                                    isMissingApiKey = true
                                )
                            }
                            return
                        }

                        _state.update {
                            it.copy(
                                currentPage = translatedSoFar,
                                totalPages = totalPages,
                                totalKeys = activeSettings.apiKeys.size,
                                activeKeyIndex = (nextKeyPointer % activeSettings.apiKeys.size) + 1,
                                lastError = null,
                                statusMessage = "Translating page $displayPageNumber of $totalPages…"
                            )
                        }

                        val result = translator.translatePage(
                            imageFile = page.originalFile,
                            apiKeys = activeSettings.apiKeys,
                            startingKeyIndex = nextKeyPointer,
                            modelId = activeSettings.activeModelId,
                            translateSfx = activeSettings.translateSfx,
                            autoRetryRateLimit = activeSettings.autoRetryRateLimit,
                            onStatusUpdate = { status, keyIdx ->
                                _state.update {
                                    it.copy(
                                        activeKeyIndex = keyIdx + 1,
                                        totalKeys = activeSettings.apiKeys.size,
                                        statusMessage = "Page $displayPageNumber/$totalPages: $status"
                                    )
                                }
                            }
                        )

                        when (result) {
                            is PageTranslationResult.Success -> {
                                currentCoroutineContext().ensureActive()
                                nextKeyPointer = result.usedKeyIndex

                                _state.update {
                                    it.copy(
                                        activeKeyIndex = result.usedKeyIndex + 1,
                                        statusMessage = "Typesetting page $displayPageNumber of $totalPages…"
                                    )
                                }

                                renderer.renderAndSave(
                                    originalFile = page.originalFile,
                                    outputFile = page.translatedFile,
                                    bubbles = result.bubbles
                                )

                                translatedSoFar++
                                repo.updateTranslatedCount(chapter.id, translatedSoFar)
                                _state.update {
                                    it.copy(
                                        currentPage = translatedSoFar,
                                        revision = it.revision + 1L
                                    )
                                }
                                _events.tryEmit(QueueEngineEvent.ChapterProgressChanged)

                                // Polite 2500ms inter-page pacing delay so rapid bursts don't trigger
                                // HTTP 503/429 on Free-Tier keys and thermal/RAM load stays low.
                                if (translatedSoFar < totalPages) {
                                    currentCoroutineContext().ensureActive()
                                    delay(PAGE_COOLDOWN_MS)
                                    currentCoroutineContext().ensureActive()
                                }
                                break
                            }

                            is PageTranslationResult.Failure -> {
                                // Only pause the queue on permanent auth errors (401/403 invalid key)
                                // or missing API keys — NEVER pause on transient 503/429/network overload!
                                if (result.isPermanentAuthError || result.isMissingKey) {
                                    _state.update {
                                        it.copy(
                                            isRunning = false,
                                            isPaused = true,
                                            lastError = result.message,
                                            isMissingApiKey = result.isMissingKey,
                                            statusMessage = "Paused on page $displayPageNumber due to API key error"
                                        )
                                    }
                                    _events.tryEmit(QueueEngineEvent.Message(result.message))
                                    return
                                }

                                nextKeyPointer = (nextKeyPointer + 1) % activeSettings.apiKeys.size.coerceAtLeast(1)
                                for (remaining in TRANSIENT_QUEUE_RETRY_SECONDS downTo 1) {
                                    currentCoroutineContext().ensureActive()
                                    _state.update {
                                        it.copy(
                                            statusMessage = "Page $displayPageNumber/$totalPages: Server busy — retrying in ${remaining}s…"
                                        )
                                    }
                                    delay(1_000L)
                                }
                            }
                        }
                    }
                }

                // Chapter completed cleanly!
                repo.updateTranslatedCount(chapter.id, totalPages)
                repo.removeFromQueue(chapter.id)
                _state.update {
                    it.copy(
                        currentPage = totalPages,
                        revision = it.revision + 1L
                    )
                }
                _events.tryEmit(QueueEngineEvent.ChapterProgressChanged)
                _events.tryEmit(QueueEngineEvent.Message("Finished translating \"${chapter.title}\""))
            }
        } catch (e: CancellationException) {
            // Pause or cancel was requested cleanly
            throw e
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    isRunning = false,
                    isPaused = true,
                    lastError = "Unexpected error: ${e.localizedMessage ?: "Translation stopped"}",
                    statusMessage = "Translation paused due to an error"
                )
            }
        }
    }
}
