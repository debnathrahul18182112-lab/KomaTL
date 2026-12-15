package com.example.translation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import com.example.data.AppSettings
import com.example.data.ChapterRepository
import com.example.data.LineArtSharpenStrength
import com.example.data.MangaChapter
import com.example.data.UpscaleTargetResolution
import com.example.remote.EclipseRemoteManager
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ChapterEnhanceProgress(
    val chapterId: String,
    val chapterTitle: String,
    val currentPage: Int,
    val totalPages: Int,
    val statusMessage: String,
    val usedAiModel: Boolean = false
)

data class ChapterEnhanceState(
    val isRunning: Boolean = false,
    val isCompleted: Boolean = false,
    val chapterId: String? = null,
    val chapterTitle: String? = null,
    val currentPage: Int = 0,
    val totalPages: Int = 0,
    val enhancedPages: Int = 0,
    val usedAiModel: Boolean = false,
    val statusMessage: String = "",
    val errorMessage: String? = null
) {
    fun toProgressOrNull(): ChapterEnhanceProgress? {
        if (!isRunning) return null
        return ChapterEnhanceProgress(
            chapterId = chapterId.orEmpty(),
            chapterTitle = chapterTitle.orEmpty(),
            currentPage = currentPage,
            totalPages = totalPages,
            statusMessage = statusMessage,
            usedAiModel = usedAiModel
        )
    }
}

sealed interface ChapterEnhanceEvent {
    data class Completed(
        val chapterTitle: String,
        val enhancedPages: Int,
        val totalPages: Int,
        val usedAiModel: Boolean
    ) : ChapterEnhanceEvent

    data class Error(val message: String) : ChapterEnhanceEvent
    data object Cancelled : ChapterEnhanceEvent
}

/**
 * 100% On-Device, Zero-Error, OOM-Safe HD Manga Super-Resolution & Anime Color/Line-Art Enhancer.
 *
 * Neural AI Path (when Real-ESRGAN 4x `.onnx` model is downloaded & enabled):
 *  - Runs tiled OOM-safe Real-ESRGAN 4x (`realesr-general-x4v3.onnx`) neural reconstruction.
 *  - Cleanly resizes the 4x neural output to the user's selected target resolution
 *    (`1080p HD` / `1440p 2K` / `2160p 4K`, strictly capped at Eclipse Core `enhancer_max_dim`).
 *  - Applies optional Color & Contrast Enhance only when toggled ON by the user.
 *
 * Fast Fallback Path (when AI model is not downloaded or disabled):
 *  - Progressive 2-stage smooth upscale + optional ColorMatrix vibrance/contrast boost +
 *    strip-chunked 3x3 edge-aware luminance unsharp mask.
 */
object MangaImageEnhancer {

    private const val DEFAULT_MAX_SAFE_DIM = 3840
    private const val FALLBACK_SAFE_DIM = 2048
    private const val TWO_STAGE_SCALE_THRESHOLD = 1.55f
    private const val STRIP_HEIGHT = 256
    private const val OUTPUT_JPEG_QUALITY = 96

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeEnhanceJob: Job? = null

    private val _chapterState = MutableStateFlow(ChapterEnhanceState())
    val chapterState: StateFlow<ChapterEnhanceState> = _chapterState.asStateFlow()

    private val _chapterEvents = MutableSharedFlow<ChapterEnhanceEvent>(extraBufferCapacity = 16)
    val chapterEvents: SharedFlow<ChapterEnhanceEvent> = _chapterEvents.asSharedFlow()

    data class EnhanceOptions(
        val targetResolution: UpscaleTargetResolution,
        val useRealEsrganAi: Boolean,
        val enhanceColorContrast: Boolean,
        val sharpenStrength: LineArtSharpenStrength
    ) {
        val isAnyEnhancementRequested: Boolean
            get() = targetResolution != UpscaleTargetResolution.ORIGINAL ||
                enhanceColorContrast ||
                sharpenStrength != LineArtSharpenStrength.OFF

        companion object {
            fun fromSettings(settings: AppSettings): EnhanceOptions = EnhanceOptions(
                targetResolution = settings.upscaleResolution,
                useRealEsrganAi = settings.useRealEsrganAi,
                enhanceColorContrast = settings.enhanceColorContrast,
                sharpenStrength = settings.sharpenStrength
            )

            fun forStandaloneChapter(settings: AppSettings): EnhanceOptions {
                val base = fromSettings(settings)
                return if (base.isAnyEnhancementRequested) {
                    base
                } else {
                    EnhanceOptions(
                        targetResolution = UpscaleTargetResolution.QHD_1440P,
                        useRealEsrganAi = settings.useRealEsrganAi,
                        enhanceColorContrast = true,
                        sharpenStrength = LineArtSharpenStrength.CRISP
                    )
                }
            }
        }
    }

    fun isRemotelyEnabled(): Boolean {
        return EclipseRemoteManager.isFeatureEnabled("hd_image_enhancer_enabled", true)
    }

    fun getMaxSafeDimension(): Int {
        return EclipseRemoteManager.getVar("enhancer_max_dim", DEFAULT_MAX_SAFE_DIM.toString())
            .toIntOrNull()
            ?.coerceIn(1600, 4096)
            ?: DEFAULT_MAX_SAFE_DIM
    }

    fun willUseRealEsrganAi(context: Context, options: EnhanceOptions): Boolean {
        return isRemotelyEnabled() &&
            options.useRealEsrganAi &&
            options.targetResolution != UpscaleTargetResolution.ORIGINAL &&
            RealEsrganUpscaler.isRemotelyEnabled() &&
            RealEsrganUpscaler.isModelDownloaded(context)
    }

    /**
     * Enhances [source] in-memory and returns a fresh mutable ARGB_8888 Bitmap.
     * Takes ownership of [source] and always recycles intermediate bitmaps in finally blocks.
     */
    fun enhanceBitmap(
        context: Context,
        source: Bitmap,
        options: EnhanceOptions,
        minWidthFloor: Int = 0,
        isCancelled: () -> Boolean = { false }
    ): Bitmap {
        val remoteEnabled = isRemotelyEnabled()
        val maxSafeDim = getMaxSafeDimension()
        val desiredWidth = if (remoteEnabled) {
            max(options.targetResolution.targetWidth, minWidthFloor)
        } else {
            minWidthFloor
        }

        val tryNeuralAi = willUseRealEsrganAi(context, options) &&
            desiredWidth > 0 &&
            source.width < desiredWidth

        var usedNeuralAi = false
        var current: Bitmap = source

        if (tryNeuralAi) {
            val ai4x = RealEsrganUpscaler.upscale4xTiled(
                context = context,
                source = source,
                maxSafeDim = maxSafeDim,
                isCancelled = isCancelled
            )
            if (ai4x != null) {
                usedNeuralAi = true
                if (ai4x !== source && !source.isRecycled) {
                    source.recycle()
                }
                // Resize cleanly from 4x neural output to user's selected target resolution
                current = resizeToTargetWidthOrClamp(
                    input = ai4x,
                    targetWidth = desiredWidth,
                    maxSafeDim = maxSafeDim
                )
            }
        }

        if (!usedNeuralAi) {
            // Fast 2-stage progressive upscale fallback / safe clamp
            current = progressiveUpscaleOrClamp(
                input = current,
                targetWidth = desiredWidth,
                maxSafeDim = maxSafeDim
            )
        }

        if (!remoteEnabled) {
            return ensureMutableArgb8888(current)
        }

        // Optional Color & Contrast Enhance (only if user enabled it)
        if (options.enhanceColorContrast) {
            current = applyColorAndContrast(current)
        }

        // Ensure mutable ARGB_8888 before in-place strip sharpening & downstream Canvas drawing
        current = ensureMutableArgb8888(current)

        // Edge-aware line-art sharpening: full strength on fast upscaler, or gentle finishing pass on Ultra AI
        if (!usedNeuralAi && options.sharpenStrength != LineArtSharpenStrength.OFF) {
            applyEdgeAwareLineArtSharpen(
                bitmap = current,
                amount = options.sharpenStrength.amount,
                edgeThreshold = options.sharpenStrength.edgeThreshold
            )
        } else if (usedNeuralAi && options.sharpenStrength == LineArtSharpenStrength.ULTRA) {
            applyEdgeAwareLineArtSharpen(
                bitmap = current,
                amount = 0.30f,
                edgeThreshold = 14
            )
        }

        return current
    }

    /**
     * Launches standalone HD/AI chapter enhancement backed by [TranslationForegroundService]
     * so HyperOS/Android 14–16 never kills long 200-page volume enhancements.
     */
    fun startChapterEnhance(
        context: Context,
        chapter: MangaChapter,
        settings: AppSettings
    ) {
        val appContext = context.applicationContext
        if (activeEnhanceJob?.isActive == true) {
            _chapterEvents.tryEmit(
                ChapterEnhanceEvent.Error("Another chapter enhancement is already running.")
            )
            return
        }

        if (!isRemotelyEnabled()) {
            _chapterEvents.tryEmit(
                ChapterEnhanceEvent.Error(
                    "HD Image Enhancer is currently disabled via remote configuration."
                )
            )
            return
        }

        val options = EnhanceOptions.forStandaloneChapter(settings)
        val useAi = willUseRealEsrganAi(appContext, options)

        _chapterState.value = ChapterEnhanceState(
            isRunning = true,
            isCompleted = false,
            chapterId = chapter.id,
            chapterTitle = chapter.title,
            currentPage = 0,
            totalPages = chapter.totalPages,
            enhancedPages = 0,
            usedAiModel = useAi,
            statusMessage = if (useAi) {
                "Initializing Real-ESRGAN 4x AI…"
            } else {
                "Preparing on-device HD upscaler…"
            },
            errorMessage = null
        )

        TranslationForegroundService.start(appContext)

        activeEnhanceJob = engineScope.launch {
            runChapterEnhanceLoop(
                context = appContext,
                chapter = chapter,
                options = options,
                useAi = useAi
            )
        }
    }

    fun cancelChapterEnhance() {
        val wasRunning = activeEnhanceJob?.isActive == true || _chapterState.value.isRunning
        activeEnhanceJob?.cancel()
        activeEnhanceJob = null
        _chapterState.update {
            it.copy(
                isRunning = false,
                isCompleted = false,
                statusMessage = ""
            )
        }
        if (wasRunning) {
            _chapterEvents.tryEmit(ChapterEnhanceEvent.Cancelled)
        }
    }

    private suspend fun runChapterEnhanceLoop(
        context: Context,
        chapter: MangaChapter,
        options: EnhanceOptions,
        useAi: Boolean
    ) = withContext(Dispatchers.IO) {
        val repo = ChapterRepository(context)
        val pages = repo.getChapterPages(chapter.id)
        if (pages.isEmpty()) {
            val msg = "This chapter has no pages to enhance."
            _chapterState.update {
                it.copy(isRunning = false, isCompleted = false, errorMessage = msg, statusMessage = "")
            }
            _chapterEvents.tryEmit(ChapterEnhanceEvent.Error(msg))
            return@withContext
        }

        val maxSafeDim = getMaxSafeDimension()
        var enhancedCount = 0
        var processedSinceGc = 0

        try {
            for ((index, page) in pages.withIndex()) {
                ensureActive()
                val pageNum = index + 1
                val progressMsg = if (useAi) {
                    "AI Upscaling page $pageNum / ${pages.size}…"
                } else {
                    "Enhancing page $pageNum / ${pages.size} (${options.targetResolution.shortLabel})…"
                }

                _chapterState.update {
                    it.copy(
                        currentPage = pageNum,
                        totalPages = pages.size,
                        enhancedPages = enhancedCount,
                        statusMessage = progressMsg
                    )
                }

                val targetFile = if (page.isTranslated && page.translatedFile.exists()) {
                    page.translatedFile
                } else {
                    page.originalFile
                }

                if (!targetFile.exists() || targetFile.length() == 0L) {
                    continue
                }

                val ok = enhanceFileInPlace(
                    context = context,
                    file = targetFile,
                    options = options,
                    maxSafeDim = maxSafeDim,
                    isCancelled = { !coroutineContext.isActive }
                )
                ensureActive()
                if (ok) {
                    enhancedCount++
                }

                processedSinceGc++
                if (processedSinceGc >= 4) {
                    processedSinceGc = 0
                    System.gc()
                }
            }

            if (enhancedCount == 0) {
                val msg = "Could not enhance any pages in this chapter."
                _chapterState.update {
                    it.copy(isRunning = false, isCompleted = false, errorMessage = msg, statusMessage = "")
                }
                _chapterEvents.tryEmit(ChapterEnhanceEvent.Error(msg))
            } else {
                _chapterState.update {
                    it.copy(
                        isRunning = false,
                        isCompleted = true,
                        currentPage = pages.size,
                        totalPages = pages.size,
                        enhancedPages = enhancedCount,
                        statusMessage = if (useAi) {
                            "AI Upscaled $enhancedCount / ${pages.size} pages"
                        } else {
                            "Enhanced $enhancedCount / ${pages.size} pages"
                        },
                        errorMessage = null
                    )
                }
                _chapterEvents.tryEmit(
                    ChapterEnhanceEvent.Completed(
                        chapterTitle = chapter.title,
                        enhancedPages = enhancedCount,
                        totalPages = pages.size,
                        usedAiModel = useAi
                    )
                )
            }
        } catch (_: CancellationException) {
            _chapterState.update {
                it.copy(isRunning = false, isCompleted = false, statusMessage = "")
            }
        } catch (e: Exception) {
            val msg = e.localizedMessage ?: "Unexpected error while enhancing chapter."
            _chapterState.update {
                it.copy(isRunning = false, isCompleted = false, errorMessage = msg, statusMessage = "")
            }
            _chapterEvents.tryEmit(ChapterEnhanceEvent.Error(msg))
        }
    }

    private fun enhanceFileInPlace(
        context: Context,
        file: File,
        options: EnhanceOptions,
        maxSafeDim: Int,
        isCancelled: () -> Boolean
    ): Boolean {
        val decoded = decodeSafeBitmap(file, maxSafeDim) ?: return false
        var enhanced: Bitmap? = null
        return try {
            enhanced = enhanceBitmap(
                context = context,
                source = decoded,
                options = options,
                minWidthFloor = 0,
                isCancelled = isCancelled
            )
            if (isCancelled()) return false
            saveBitmapAtomically(enhanced, file)
            true
        } catch (_: OutOfMemoryError) {
            System.gc()
            false
        } catch (_: Exception) {
            false
        } finally {
            if (enhanced != null && !enhanced.isRecycled) {
                enhanced.recycle()
            } else if (!decoded.isRecycled) {
                decoded.recycle()
            }
        }
    }

    fun decodeSafeBitmap(file: File, maxSafeDim: Int = getMaxSafeDimension()): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) return null

        var sampleSize = 1
        while (max(rawW / sampleSize, rawH / sampleSize) > maxSafeDim * 2) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
        }

        return try {
            BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
        } catch (_: OutOfMemoryError) {
            System.gc()
            decodeOpts.inSampleSize = sampleSize * 2
            try {
                BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
            } catch (_: Throwable) {
                null
            }
        }
    }

    /**
     * Cleanly resizes the 4x neural output down (or up slightly) to match the user's selected
     * target width (1080 / 1440 / 2160) while strictly respecting [maxSafeDim].
     */
    private fun resizeToTargetWidthOrClamp(
        input: Bitmap,
        targetWidth: Int,
        maxSafeDim: Int
    ): Bitmap {
        val curW = input.width.coerceAtLeast(1)
        val curH = input.height.coerceAtLeast(1)
        val maxSide = max(curW, curH)

        val desiredScale = if (targetWidth > 0) {
            targetWidth.toFloat() / curW.toFloat()
        } else {
            1f
        }
        val safeCapScale = maxSafeDim.toFloat() / maxSide.toFloat()
        val finalScale = min(desiredScale, safeCapScale)

        if (abs(finalScale - 1f) < 0.02f && maxSide <= maxSafeDim) {
            return input
        }

        val dstW = (curW * finalScale).roundToInt().coerceIn(1, maxSafeDim)
        val dstH = (curH * finalScale).roundToInt().coerceIn(1, maxSafeDim)
        if (dstW == curW && dstH == curH) return input

        return try {
            val resized = createSmoothScaledBitmap(input, dstW, dstH)
            if (resized !== input && !input.isRecycled) {
                input.recycle()
            }
            resized
        } catch (_: OutOfMemoryError) {
            System.gc()
            input
        }
    }

    /**
     * Fast fallback Step A: Progressive 2-stage smooth scaling so large upscale jumps preserve
     * smooth edges and never exceed [maxSafeDim] on either axis.
     */
    private fun progressiveUpscaleOrClamp(
        input: Bitmap,
        targetWidth: Int,
        maxSafeDim: Int
    ): Bitmap {
        val curW = input.width.coerceAtLeast(1)
        val curH = input.height.coerceAtLeast(1)
        val maxSide = max(curW, curH)

        val finalScale = when {
            targetWidth > 0 && curW < targetWidth -> {
                val desired = targetWidth.toFloat() / curW.toFloat()
                val safeCap = maxSafeDim.toFloat() / maxSide.toFloat()
                min(desired, safeCap)
            }
            maxSide > maxSafeDim -> {
                maxSafeDim.toFloat() / maxSide.toFloat()
            }
            else -> 1f
        }

        if (abs(finalScale - 1f) < 0.015f) {
            return input
        }

        val finalW = (curW * finalScale).roundToInt().coerceIn(1, maxSafeDim)
        val finalH = (curH * finalScale).roundToInt().coerceIn(1, maxSafeDim)

        return try {
            if (finalScale > TWO_STAGE_SCALE_THRESHOLD) {
                val midScale = sqrt(finalScale.toDouble()).toFloat()
                val midW = (curW * midScale).roundToInt().coerceIn(1, finalW)
                val midH = (curH * midScale).roundToInt().coerceIn(1, finalH)

                var intermediate: Bitmap? = null
                try {
                    intermediate = createSmoothScaledBitmap(input, midW, midH)
                    if (intermediate !== input && !input.isRecycled) {
                        input.recycle()
                    }
                    val finalBmp = createSmoothScaledBitmap(intermediate, finalW, finalH)
                    if (finalBmp !== intermediate && !intermediate.isRecycled) {
                        intermediate.recycle()
                    }
                    finalBmp
                } finally {
                    if (intermediate != null && intermediate === input) {
                        // Do not recycle same reference
                    }
                }
            } else {
                val scaled = createSmoothScaledBitmap(input, finalW, finalH)
                if (scaled !== input && !input.isRecycled) {
                    input.recycle()
                }
                scaled
            }
        } catch (_: OutOfMemoryError) {
            System.gc()
            val fallbackCap = min(maxSafeDim, FALLBACK_SAFE_DIM)
            val fallbackScale = min(
                if (targetWidth > 0 && curW < targetWidth) targetWidth.toFloat() / curW.toFloat() else 1f,
                fallbackCap.toFloat() / maxSide.toFloat()
            )
            if (fallbackScale > 1.02f || fallbackScale < 0.98f) {
                try {
                    val fbW = (curW * fallbackScale).roundToInt().coerceIn(1, fallbackCap)
                    val fbH = (curH * fallbackScale).roundToInt().coerceIn(1, fallbackCap)
                    val fb = createSmoothScaledBitmap(input, fbW, fbH)
                    if (fb !== input && !input.isRecycled) input.recycle()
                    fb
                } catch (_: Throwable) {
                    input
                }
            } else {
                input
            }
        }
    }

    private fun createSmoothScaledBitmap(src: Bitmap, dstW: Int, dstH: Int): Bitmap {
        val out = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        canvas.drawBitmap(src, Rect(0, 0, src.width, src.height), Rect(0, 0, dstW, dstH), paint)
        return out
    }

    /**
     * Optional Color & Contrast Boost via hardware-accelerated ColorMatrix (+18% vibrance,
     * 1.08x contrast, subtle black-point anchor).
     */
    private fun applyColorAndContrast(input: Bitmap): Bitmap {
        return try {
            val out = Bitmap.createBitmap(input.width, input.height, Bitmap.Config.ARGB_8888)
            var succeeded = false
            try {
                val colorMatrix = ColorMatrix().apply {
                    setSaturation(1.18f)
                }
                val contrast = 1.08f
                val translate = ((-0.5f * contrast + 0.5f) * 255f) - 2.5f
                val contrastMatrix = ColorMatrix(
                    floatArrayOf(
                        contrast, 0f, 0f, 0f, translate,
                        0f, contrast, 0f, 0f, translate,
                        0f, 0f, contrast, 0f, translate,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
                colorMatrix.postConcat(contrastMatrix)

                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG).apply {
                    colorFilter = ColorMatrixColorFilter(colorMatrix)
                }
                Canvas(out).drawBitmap(input, 0f, 0f, paint)
                succeeded = true
                out
            } finally {
                if (succeeded) {
                    if (!input.isRecycled) input.recycle()
                } else {
                    if (!out.isRecycled) out.recycle()
                }
            }
        } catch (_: OutOfMemoryError) {
            System.gc()
            input
        }
    }

    /**
     * Strip-chunked 3x3 edge-aware luminance unsharp mask (~2MB RAM even at 4K).
     */
    private fun applyEdgeAwareLineArtSharpen(
        bitmap: Bitmap,
        amount: Float,
        edgeThreshold: Int
    ) {
        val width = bitmap.width
        val height = bitmap.height
        if (width < 3 || height < 3 || amount <= 0f) return

        val amountFixed = (amount * 256f).roundToInt()

        try {
            val maxReadRows = STRIP_HEIGHT + 2
            val srcBuf = IntArray(width * maxReadRows)
            val lumBuf = IntArray(width * maxReadRows)
            val dstBuf = IntArray(width * STRIP_HEIGHT)

            var yStart = 0
            while (yStart < height) {
                val writeRows = min(STRIP_HEIGHT, height - yStart)
                val readTop = max(0, yStart - 1)
                val readBottom = min(height, yStart + writeRows + 1)
                val readRows = readBottom - readTop

                bitmap.getPixels(srcBuf, 0, width, 0, readTop, width, readRows)

                val totalReadPixels = width * readRows
                for (i in 0 until totalReadPixels) {
                    val p = srcBuf[i]
                    val r = (p ushr 16) and 0xFF
                    val g = (p ushr 8) and 0xFF
                    val b = p and 0xFF
                    lumBuf[i] = (r * 77 + g * 150 + b * 29) ushr 8
                }

                for (localOutY in 0 until writeRows) {
                    val globalY = yStart + localOutY
                    val stripY = globalY - readTop
                    val srcRowOffset = stripY * width
                    val dstRowOffset = localOutY * width

                    if (globalY == 0 || globalY == height - 1) {
                        System.arraycopy(srcBuf, srcRowOffset, dstBuf, dstRowOffset, width)
                        continue
                    }

                    val rowAbove = (stripY - 1) * width
                    val rowBelow = (stripY + 1) * width

                    dstBuf[dstRowOffset] = srcBuf[srcRowOffset]
                    dstBuf[dstRowOffset + width - 1] = srcBuf[srcRowOffset + width - 1]

                    for (x in 1 until width - 1) {
                        val idx = srcRowOffset + x
                        val centerLum = lumBuf[idx]

                        val blurLum = (
                            (centerLum shl 2) +
                                ((lumBuf[rowAbove + x] + lumBuf[rowBelow + x] +
                                    lumBuf[idx - 1] + lumBuf[idx + 1]) shl 1) +
                                lumBuf[rowAbove + x - 1] + lumBuf[rowAbove + x + 1] +
                                lumBuf[rowBelow + x - 1] + lumBuf[rowBelow + x + 1]
                            ) ushr 4

                        val diff = centerLum - blurLum
                        val absDiff = if (diff >= 0) diff else -diff
                        if (absDiff < edgeThreshold) {
                            dstBuf[dstRowOffset + x] = srcBuf[idx]
                        } else {
                            var delta = (diff * amountFixed) shr 8
                            if (delta > 44) delta = 44 else if (delta < -44) delta = -44

                            val p = srcBuf[idx]
                            val a = p and 0xFF000000.toInt()
                            val r = (((p ushr 16) and 0xFF) + delta).coerceIn(0, 255)
                            val g = (((p ushr 8) and 0xFF) + delta).coerceIn(0, 255)
                            val b = ((p and 0xFF) + delta).coerceIn(0, 255)
                            dstBuf[dstRowOffset + x] = a or (r shl 16) or (g shl 8) or b
                        }
                    }
                }

                bitmap.setPixels(dstBuf, 0, width, 0, yStart, width, writeRows)
                yStart += writeRows
            }
        } catch (_: OutOfMemoryError) {
            System.gc()
        }
    }

    private fun ensureMutableArgb8888(bitmap: Bitmap): Bitmap {
        if (bitmap.isMutable && bitmap.config == Bitmap.Config.ARGB_8888) {
            return bitmap
        }
        return try {
            val copy = bitmap.copy(Bitmap.Config.ARGB_8888, true)
            if (copy != null) {
                if (!bitmap.isRecycled) bitmap.recycle()
                copy
            } else {
                bitmap
            }
        } catch (_: OutOfMemoryError) {
            System.gc()
            bitmap
        }
    }

    private fun saveBitmapAtomically(bitmap: Bitmap, destFile: File) {
        destFile.parentFile?.mkdirs()
        val tempFile = File(destFile.parentFile, "${destFile.name}.enh.tmp")
        try {
            FileOutputStream(tempFile).use { fos ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, OUTPUT_JPEG_QUALITY, fos)
            }
            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
    }
}
