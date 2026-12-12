package com.example.translation

import android.content.Context
import com.example.data.AppSettings
import com.example.data.ChapterRepository
import com.example.data.MangaChapter
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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

data class ColorMergeState(
    val isRunning: Boolean = false,
    val isCompleted: Boolean = false,
    val enChapterId: String? = null,
    val coloredChapterId: String? = null,
    val coloredChapterTitle: String? = null,
    val currentPage: Int = 0,
    val totalPages: Int = 0,
    val mergedPages: Int = 0,
    val matchedBubblesTotal: Int = 0,
    val statusMessage: String = "",
    val lastError: String? = null,
    val revision: Long = 0L
)

sealed interface ColorMergeEvent {
    data class Message(val text: String) : ColorMergeEvent
    data object ProgressChanged : ColorMergeEvent
    data class Completed(
        val coloredChapterId: String,
        val coloredChapterTitle: String,
        val mergedPages: Int,
        val totalPages: Int
    ) : ColorMergeEvent
}

/**
 * EN -> Colored Merge Engine:
 * Transfers exact human-translated English dialogue from a B&W English manga chapter directly
 * onto a matching Raw Colored Japanese manga chapter, using 100% free on-device ML Kit Latin +
 * Japanese OCR with 1-to-1 spatial bubble matching (and optional AI Smart-Match assist),
 * then renders crisp typeset dialogue cleanly onto the colored artwork via MangaBubbleRenderer.
 */
object ColorMergeEngine {

    private const val MAX_CENTER_DIST = 0.16f
    private const val MIN_IOU = 0.12f

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val enOcrDetector = EnglishOcrDetector()
    private val jpOcrDetector = JapaneseOcrDetector()
    private val smartMatcher = ColorMergeSmartMatcher()

    private val _state = MutableStateFlow(ColorMergeState())
    val state: StateFlow<ColorMergeState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<ColorMergeEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<ColorMergeEvent> = _events.asSharedFlow()

    @Volatile
    private var mergeJob: Job? = null

    fun startMerge(
        context: Context,
        enChapter: MangaChapter,
        coloredChapter: MangaChapter,
        pageOffset: Int,
        useAiSmartMatch: Boolean,
        settings: AppSettings
    ) {
        val appContext = context.applicationContext
        mergeJob?.cancel()

        _state.value = ColorMergeState(
            isRunning = true,
            isCompleted = false,
            enChapterId = enChapter.id,
            coloredChapterId = coloredChapter.id,
            coloredChapterTitle = coloredChapter.title,
            currentPage = 0,
            totalPages = 0,
            mergedPages = 0,
            matchedBubblesTotal = 0,
            statusMessage = "Preparing EN → Colored merge…",
            lastError = null,
            revision = _state.value.revision + 1L
        )

        TranslationForegroundService.start(appContext)

        mergeJob = engineScope.launch {
            val chapterRepo = ChapterRepository(appContext)
            val renderer = MangaBubbleRenderer(appContext)

            try {
                val enPages = chapterRepo.getChapterPages(enChapter.id)
                val coloredPages = chapterRepo.getChapterPages(coloredChapter.id)

                if (enPages.isEmpty() || coloredPages.isEmpty()) {
                    failMerge("One of the selected chapters has no readable pages.")
                    return@launch
                }

                // Pair EN page i -> Colored page (i + pageOffset) within valid bounds
                val pairs = buildList {
                    for (enIdx in enPages.indices) {
                        val coloredIdx = enIdx + pageOffset
                        if (coloredIdx in coloredPages.indices) {
                            add(enPages[enIdx] to coloredPages[coloredIdx])
                        }
                    }
                }

                if (pairs.isEmpty()) {
                    failMerge("No overlapping pages for offset ${formatOffset(pageOffset)}. Adjust the page offset and try again.")
                    return@launch
                }

                val totalPairs = pairs.size
                val canUseSmartMatch = useAiSmartMatch && smartMatcher.hasConfiguredCloudProvider(settings)
                if (useAiSmartMatch && !canUseSmartMatch) {
                    _events.tryEmit(
                        ColorMergeEvent.Message(
                            "No cloud AI key configured — using instant offline spatial bubble matching."
                        )
                    )
                }

                _state.update {
                    it.copy(
                        totalPages = totalPairs,
                        statusMessage = "Merging page 1 / $totalPairs…"
                    )
                }

                var processedSinceGc = 0
                var mergedPagesCount = 0
                var totalBubblesMatched = 0

                for ((pairIdx, pair) in pairs.withIndex()) {
                    ensureActive()
                    val (enPage, coloredPage) = pair
                    val displayNum = pairIdx + 1

                    // Resume cleanly: skip already-merged/translated pages inside the colored chapter
                    if (coloredPage.isTranslated) {
                        mergedPagesCount++
                        _state.update {
                            it.copy(
                                currentPage = displayNum,
                                mergedPages = mergedPagesCount,
                                statusMessage = "Skipped already-merged page $displayNum / $totalPairs"
                            )
                        }
                        continue
                    }

                    _state.update {
                        it.copy(
                            currentPage = pairIdx,
                            statusMessage = "Scanning bubbles on page $displayNum / $totalPairs…"
                        )
                    }

                    // Step (a): Run on-device ML Kit Latin OCR on EN page + Japanese OCR on Raw Colored page
                    val enBlocks = enOcrDetector.detectBlocks(enPage.originalFile)
                    ensureActive()
                    val jpBlocks = jpOcrDetector.detectBlocks(coloredPage.originalFile)
                    ensureActive()

                    // Step (b): Spatial 1-to-1 Bubble Matching (100% Free & Offline default)
                    val spatialMatches = matchBubblesSpatially(jpBlocks, enBlocks)

                    // Step (c): Optional AI Smart-Match Assist (verbatim EN mapping + extra JP bubbles)
                    val finalBubbles = if (canUseSmartMatch && jpBlocks.isNotEmpty()) {
                        val aiMap = smartMatcher.matchBubbles(
                            jpBlocks = jpBlocks,
                            enBlocks = enBlocks,
                            settings = settings,
                            onStatusUpdate = { aiStatus ->
                                _state.update {
                                    it.copy(statusMessage = "Page $displayNum / $totalPairs • $aiStatus")
                                }
                            }
                        )
                        if (aiMap != null) {
                            buildBubblesWithSmartMatch(
                                jpBlocks = jpBlocks,
                                smartMatches = aiMap,
                                spatialFallback = spatialMatches,
                                translateSfx = settings.translateSfx
                            )
                        } else {
                            buildBubblesFromSpatialMatches(jpBlocks, spatialMatches)
                        }
                    } else {
                        buildBubblesFromSpatialMatches(jpBlocks, spatialMatches)
                    }

                    ensureActive()

                    // Step (d): Erase Japanese text on the Raw Colored page and typeset exact English dialogue
                    _state.update {
                        it.copy(
                            statusMessage = "Rendering colored page $displayNum / $totalPairs (${finalBubbles.size} bubbles)…"
                        )
                    }

                    val renderedFile = renderer.renderAndSave(
                        originalFile = coloredPage.originalFile,
                        outputFile = coloredPage.translatedFile,
                        bubbles = finalBubbles
                    )
                    if (!renderedFile.exists() || renderedFile.length() == 0L) {
                        failMerge("Could not render colored page $displayNum. Check available storage space.")
                        return@launch
                    }

                    mergedPagesCount++
                    totalBubblesMatched += finalBubbles.size

                    // Refresh translated page count on disk & notify UI
                    val refreshedPages = chapterRepo.getChapterPages(coloredChapter.id)
                    val totalTranslatedNow = refreshedPages.count { it.isTranslated }
                    chapterRepo.updateTranslatedCount(coloredChapter.id, totalTranslatedNow)

                    _state.update {
                        it.copy(
                            currentPage = displayNum,
                            mergedPages = mergedPagesCount,
                            matchedBubblesTotal = totalBubblesMatched,
                            statusMessage = "Merged page $displayNum / $totalPairs",
                            revision = it.revision + 1L
                        )
                    }
                    _events.tryEmit(ColorMergeEvent.ProgressChanged)

                    // Periodic HyperOS/MIUI memory cool-down
                    processedSinceGc++
                    if (processedSinceGc >= 8) {
                        processedSinceGc = 0
                        System.gc()
                        delay(150L)
                    }
                }

                _state.update {
                    it.copy(
                        isRunning = false,
                        isCompleted = true,
                        currentPage = totalPairs,
                        mergedPages = mergedPagesCount,
                        matchedBubblesTotal = totalBubblesMatched,
                        statusMessage = "Merged $mergedPagesCount / $totalPairs colored pages ($totalBubblesMatched bubbles)",
                        lastError = null,
                        revision = it.revision + 1L
                    )
                }
                _events.tryEmit(ColorMergeEvent.ProgressChanged)
                _events.tryEmit(
                    ColorMergeEvent.Completed(
                        coloredChapterId = coloredChapter.id,
                        coloredChapterTitle = coloredChapter.title,
                        mergedPages = mergedPagesCount,
                        totalPages = totalPairs
                    )
                )
            } catch (_: CancellationException) {
                _state.update {
                    it.copy(
                        isRunning = false,
                        isCompleted = false,
                        statusMessage = "Color merge canceled."
                    )
                }
            } catch (e: Exception) {
                failMerge("Color merge error: ${e.localizedMessage ?: "Unexpected error"}")
            }
        }
    }

    fun cancel() {
        mergeJob?.cancel()
        mergeJob = null
        _state.update {
            it.copy(
                isRunning = false,
                isCompleted = false,
                statusMessage = "Color merge canceled."
            )
        }
    }

    fun resetCompletedBanner() {
        if (!_state.value.isRunning) {
            _state.update {
                it.copy(
                    isCompleted = false,
                    lastError = null,
                    statusMessage = ""
                )
            }
        }
    }

    private fun failMerge(message: String) {
        _state.update {
            it.copy(
                isRunning = false,
                isCompleted = false,
                lastError = message,
                statusMessage = message
            )
        }
        _events.tryEmit(ColorMergeEvent.Message(message))
    }

    /**
     * 1-to-1 greedy spatial assignment matching each Japanese bubble on the colored page to
     * its best English bubble on the B&W English page using normalized IoU + center-point proximity.
     * Guarantees no English bubble is ever duplicated onto two Japanese bubbles.
     */
    internal fun matchBubblesSpatially(
        jpBlocks: List<OcrBlock>,
        enBlocks: List<EnglishOcrBlock>
    ): Map<Int, EnglishOcrBlock> {
        if (jpBlocks.isEmpty() || enBlocks.isEmpty()) return emptyMap()

        data class CandidatePair(
            val jpId: Int,
            val enBlock: EnglishOcrBlock,
            val score: Float
        )

        val candidates = mutableListOf<CandidatePair>()
        for (jp in jpBlocks) {
            val jpL = jp.xmin / 1000f
            val jpT = jp.ymin / 1000f
            val jpR = jp.xmax / 1000f
            val jpB = jp.ymax / 1000f
            val jpCx = (jpL + jpR) * 0.5f
            val jpCy = (jpT + jpB) * 0.5f
            val jpArea = max(1e-6f, (jpR - jpL) * (jpB - jpT))

            for (en in enBlocks) {
                val enL = en.xmin / 1000f
                val enT = en.ymin / 1000f
                val enR = en.xmax / 1000f
                val enB = en.ymax / 1000f
                val enCx = (enL + enR) * 0.5f
                val enCy = (enT + enB) * 0.5f
                val enArea = max(1e-6f, (enR - enL) * (enB - enT))

                val interW = (min(jpR, enR) - max(jpL, enL)).coerceAtLeast(0f)
                val interH = (min(jpB, enB) - max(jpT, enT)).coerceAtLeast(0f)
                val interArea = interW * interH
                val unionArea = (jpArea + enArea - interArea).coerceAtLeast(1e-6f)
                val iou = interArea / unionArea

                val centerDist = hypot((jpCx - enCx).toDouble(), (jpCy - enCy).toDouble()).toFloat()

                if (centerDist < MAX_CENTER_DIST || iou > MIN_IOU) {
                    val proximityScore = ((MAX_CENTER_DIST - centerDist).coerceAtLeast(0f) / MAX_CENTER_DIST)
                    val combinedScore = (iou * 2.2f) + (proximityScore * 1.4f)
                    candidates.add(CandidatePair(jp.id, en, combinedScore))
                }
            }
        }

        // Greedy 1-to-1 assignment from highest score downward
        candidates.sortByDescending { it.score }
        val claimedJpIds = mutableSetOf<Int>()
        val claimedEnIds = mutableSetOf<Int>()
        val result = LinkedHashMap<Int, EnglishOcrBlock>()

        for (pair in candidates) {
            if (pair.jpId in claimedJpIds || pair.enBlock.id in claimedEnIds) continue
            claimedJpIds.add(pair.jpId)
            claimedEnIds.add(pair.enBlock.id)
            result[pair.jpId] = pair.enBlock
        }
        return result
    }

    private fun buildBubblesFromSpatialMatches(
        jpBlocks: List<OcrBlock>,
        spatialMatches: Map<Int, EnglishOcrBlock>
    ): List<TranslatedBubble> {
        return jpBlocks.mapNotNull { jp ->
            val matchedEn = spatialMatches[jp.id] ?: return@mapNotNull null
            toTranslatedBubble(jp = jp, text = matchedEn.text, isSfx = false)
        }
    }

    private fun buildBubblesWithSmartMatch(
        jpBlocks: List<OcrBlock>,
        smartMatches: Map<Int, SmartMatchedBubble>,
        spatialFallback: Map<Int, EnglishOcrBlock>,
        translateSfx: Boolean
    ): List<TranslatedBubble> {
        return jpBlocks.mapNotNull { jp ->
            val aiMatch = smartMatches[jp.id]
            if (aiMatch != null) {
                if (aiMatch.isSfx && !translateSfx) return@mapNotNull null
                toTranslatedBubble(jp = jp, text = aiMatch.text, isSfx = aiMatch.isSfx)
            } else {
                val fallbackEn = spatialFallback[jp.id] ?: return@mapNotNull null
                toTranslatedBubble(jp = jp, text = fallbackEn.text, isSfx = false)
            }
        }
    }

    private fun toTranslatedBubble(
        jp: OcrBlock,
        text: String,
        isSfx: Boolean
    ): TranslatedBubble {
        return TranslatedBubble(
            ymin = jp.ymin,
            xmin = jp.xmin,
            ymax = jp.ymax,
            xmax = jp.xmax,
            text = text,
            isSfx = isSfx,
            shape = if (isSfx) "none" else "oval",
            id = jp.id,
            ocrYmin = jp.ymin,
            ocrXmin = jp.xmin,
            ocrYmax = jp.ymax,
            ocrXmax = jp.xmax,
            eraseYmin = jp.ymin,
            eraseXmin = jp.xmin,
            eraseYmax = jp.ymax,
            eraseXmax = jp.xmax
        )
    }

    private fun formatOffset(offset: Int): String = if (offset >= 0) "+$offset" else offset.toString()
}
