package com.example.translation

import android.content.Context
import com.example.data.ChapterRepository
import com.example.data.MangaChapter
import com.example.data.SettingsRepository
import com.example.data.TranslationEngineMode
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
    private const val OFFLINE_COOLDOWN_MS = 350L
    private const val TRANSIENT_QUEUE_RETRY_SECONDS = 30

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val orchestrator = TranslationOrchestrator()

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
        if (!settings.canTranslateNow) {
            val missingMsg = settings.missingEngineRequirementMessage
            _state.update {
                it.copy(
                    isRunning = false,
                    isPaused = false,
                    lastError = missingMsg,
                    isMissingApiKey = true
                )
            }
            _events.tryEmit(QueueEngineEvent.Message(missingMsg))
            return
        }

        _state.update {
            it.copy(
                isRunning = true,
                isPaused = false,
                lastError = null,
                isMissingApiKey = false,
                totalKeys = settings.apiKeys.size,
                activeKeyIndex = if (settings.apiKeys.isNotEmpty()) (nextKeyPointer % settings.apiKeys.size) + 1 else 0,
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
            if (!settings.canTranslateNow) {
                val missingMsg = settings.missingEngineRequirementMessage
                _state.update {
                    it.copy(
                        lastError = "Chapter queued, but no translation engine is ready yet.",
                        isMissingApiKey = true
                    )
                }
                _events.tryEmit(QueueEngineEvent.Message("Chapter queued — $missingMsg"))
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
            if (!settings.canTranslateNow) {
                onComplete(false, settings.missingEngineRequirementMessage)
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
                val result = orchestrator.translatePage(
                    imageFile = targetPage.originalFile,
                    settings = settings,
                    startingGeminiKeyIndex = nextKeyPointer,
                    onStatusUpdate = { status, keyIdx ->
                        _state.update {
                            it.copy(
                                activeKeyIndex = if (settings.apiKeys.isNotEmpty()) keyIdx + 1 else 0,
                                statusMessage = status
                            )
                        }
                    }
                )

                when (result) {
                    is PageTranslationResult.Success -> {
                        if (settings.apiKeys.isNotEmpty()) {
                            nextKeyPointer = result.usedKeyIndex
                        }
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

                        // Reload latest settings on every attempt so key additions / engine changes apply live
                        val activeSettings = settingsRepo.loadSettings()
                        if (!activeSettings.canTranslateNow) {
                            _state.update {
                                it.copy(
                                    isRunning = false,
                                    isPaused = true,
                                    totalKeys = activeSettings.apiKeys.size,
                                    activeKeyIndex = 0,
                                    lastError = activeSettings.missingEngineRequirementMessage,
                                    isMissingApiKey = true
                                )
                            }
                            return
                        }

                        val keyCount = activeSettings.apiKeys.size
                        _state.update {
                            it.copy(
                                currentPage = translatedSoFar,
                                totalPages = totalPages,
                                totalKeys = keyCount,
                                activeKeyIndex = if (keyCount > 0) (nextKeyPointer % keyCount) + 1 else 0,
                                lastError = null,
                                statusMessage = "Translating page $displayPageNumber of $totalPages…"
                            )
                        }

                        val result = orchestrator.translatePage(
                            imageFile = page.originalFile,
                            settings = activeSettings,
                            startingGeminiKeyIndex = nextKeyPointer,
                            onStatusUpdate = { status, keyIdx ->
                                _state.update {
                                    it.copy(
                                        activeKeyIndex = if (keyCount > 0) keyIdx + 1 else 0,
                                        totalKeys = keyCount,
                                        statusMessage = "Page $displayPageNumber/$totalPages: $status"
                                    )
                                }
                            }
                        )

                        when (result) {
                            is PageTranslationResult.Success -> {
                                currentCoroutineContext().ensureActive()
                                if (keyCount > 0) {
                                    nextKeyPointer = result.usedKeyIndex
                                }

                                _state.update {
                                    it.copy(
                                        activeKeyIndex = if (keyCount > 0) result.usedKeyIndex + 1 else 0,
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

                                // Polite inter-page pacing delay (fast in pure offline mode, 2500ms for cloud APIs)
                                if (translatedSoFar < totalPages) {
                                    currentCoroutineContext().ensureActive()
                                    val cooldownMs = if (activeSettings.engineMode == TranslationEngineMode.OFFLINE_MLKIT) {
                                        OFFLINE_COOLDOWN_MS
                                    } else {
                                        PAGE_COOLDOWN_MS
                                    }
                                    delay(cooldownMs)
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
