package com.example.translation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.content.res.ResourcesCompat
import com.example.R
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Strict 2-PASS HD Manga Bubble Cleaner & English Typesetter (v1.5.0):
 * - HD Canvas Upscaling: Smoothly upscales pages with width < 1600px up to >= 1600px (max side 3200px)
 *   before any erasing or typesetting, and saves at JPEG quality 96 with subpixel anti-aliased text.
 * - PASS 1 (Complete Solid Wipe-Out for ALL Dialogue/Narration Bubbles FIRST):
 *   Takes each bubble's full OCR-unioned eraseRect (+4% L/T/B, +10% right for vertical furigana),
 *   probes outward safely inside pure neutral bubble white/dark (stopping at outlines, skin, hair,
 *   and colored artwork), and paints a 100% solid opaque fill (alpha = 255, NO per-pixel color
 *   filtering) across the entire eraseRect — or a solid #F8F8FA rounded pill card with 2px #222222
 *   border for floating narration over detailed artwork.
 * - PASS 2 (Draw Large, Crisp HD English Text On Top AFTER Pass 1 Finishes):
 *   Renders bold, crisp, large HD English lettering centered cleanly inside every wiped bubble
 *   using the full safe horizontal bubble width, followed by bold outlined SFX overlays.
 */
class MangaBubbleRenderer(private val context: Context) {

    companion object {
        private const val MIN_HD_WIDTH = 1600
        private const val MAX_RENDER_DIM = 3200
        private const val OUTPUT_JPEG_QUALITY = 96
        private const val TEXT_PAINT_FLAGS =
            Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG

        private const val PAD_RATIO_STANDARD = 0.04f
        private const val PAD_RATIO_RIGHT_FURIGANA = 0.10f
        private const val PAD_MIN_STANDARD_PX = 8f
        private const val PAD_MIN_RIGHT_PX = 16f

        private const val DARK_BUBBLE_AVG_LUM_THRESHOLD = 95.0
        private const val BORDER_UNIFORM_THRESHOLD = 0.52f
        private const val BORDER_MAX_LUM_VARIANCE = 1150.0
    }

    private val mangaTypeface: Typeface by lazy {
        try {
            ResourcesCompat.getFont(context, R.font.comic_neue)
                ?.let { Typeface.create(it, Typeface.BOLD) }
                ?: Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        } catch (_: Exception) {
            Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
    }

    private val sfxTypeface: Typeface by lazy {
        try {
            ResourcesCompat.getFont(context, R.font.bangers)
                ?: Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD_ITALIC)
        } catch (_: Exception) {
            Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD_ITALIC)
        }
    }

    private data class BubbleClassification(
        val isDarkBubble: Boolean,
        val isFloatingOverArtwork: Boolean,
        val fillColor: Int,
        val textColor: Int
    )

    private data class PreparedDialogueDraw(
        val displayText: String,
        val textRect: RectF,
        val textColor: Int
    )

    suspend fun renderAndSave(
        originalFile: File,
        outputFile: File,
        bubbles: List<TranslatedBubble>
    ): File = withContext(Dispatchers.IO) {
        val mutableBitmap = decodeMutableCappedBitmap(originalFile)
        try {
            if (bubbles.isNotEmpty()) {
                val canvas = Canvas(mutableBitmap)
                val imgW = mutableBitmap.width.toFloat()
                val imgH = mutableBitmap.height.toFloat()

                val dialogueBubbles = bubbles.filterNot { it.isSfx }
                val sfxBubbles = bubbles.filter { it.isSfx }

                // =========================================================================
                // PASS 1: COMPLETE SOLID-WHITE / SOLID-DARK JAPANESE WIPE-OUT (ALL BUBBLES)
                // Runs completely BEFORE any English text is drawn on the canvas.
                // =========================================================================
                val preparedForPass2 = ArrayList<PreparedDialogueDraw>(dialogueBubbles.size)
                for (bubble in dialogueBubbles) {
                    val prepared = executePass1WipeOut(
                        canvas = canvas,
                        bitmap = mutableBitmap,
                        bubble = bubble,
                        imgW = imgW,
                        imgH = imgH
                    )
                    if (prepared != null) {
                        preparedForPass2.add(prepared)
                    }
                }

                // =========================================================================
                // PASS 2: DRAW LARGE, CRISP HD ENGLISH TEXT ON TOP (AFTER PASS 1 FINISHES)
                // =========================================================================
                for (item in preparedForPass2) {
                    executePass2DrawEnglish(
                        canvas = canvas,
                        item = item,
                        imgW = imgW,
                        imgH = imgH
                    )
                }

                // Finally, render bold outlined English SFX overlays keeping artwork intact
                for (sfx in sfxBubbles) {
                    drawSfxOverlay(canvas, sfx, imgW, imgH)
                }
            }

            outputFile.parentFile?.mkdirs()
            val tempOut = File(outputFile.parentFile, "${outputFile.name}.tmp")
            FileOutputStream(tempOut).use { fos ->
                mutableBitmap.compress(Bitmap.CompressFormat.JPEG, OUTPUT_JPEG_QUALITY, fos)
            }
            if (!tempOut.renameTo(outputFile)) {
                tempOut.copyTo(outputFile, overwrite = true)
                tempOut.delete()
            }
            outputFile
        } finally {
            mutableBitmap.recycle()
        }
    }

    /**
     * Decodes the manga page and ensures an HD canvas (width >= 1600px, max side capped at 3200px)
     * with smooth bilinear upscaling so English typography renders razor-sharp with zero pixelation.
     */
    private fun decodeMutableCappedBitmap(file: File): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val rawW = bounds.outWidth.coerceAtLeast(1)
        val rawH = bounds.outHeight.coerceAtLeast(1)

        var sampleSize = 1
        while (max(rawW / sampleSize, rawH / sampleSize) > MAX_RENDER_DIM * 2) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
        }

        val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
            ?: throw IllegalStateException("Unable to decode manga page: ${file.name}")

        val curW = decoded.width.coerceAtLeast(1)
        val curH = decoded.height.coerceAtLeast(1)
        val maxSide = max(curW, curH)

        val sized = when {
            curW < MIN_HD_WIDTH -> {
                // Smoothly upscale so width >= 1600px while respecting MAX_RENDER_DIM = 3200px cap
                val desiredScale = MIN_HD_WIDTH.toFloat() / curW.toFloat()
                val maxAllowedScale = MAX_RENDER_DIM.toFloat() / maxSide.toFloat()
                val scale = min(desiredScale, maxAllowedScale)
                if (scale > 1.01f) {
                    val targetW = (curW * scale).roundToInt().coerceAtLeast(1)
                    val targetH = (curH * scale).roundToInt().coerceAtLeast(1)
                    val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
                    if (scaled !== decoded) decoded.recycle()
                    scaled
                } else {
                    decoded
                }
            }

            maxSide > MAX_RENDER_DIM -> {
                val scale = MAX_RENDER_DIM.toFloat() / maxSide.toFloat()
                val targetW = (curW * scale).roundToInt().coerceAtLeast(1)
                val targetH = (curH * scale).roundToInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
                if (scaled !== decoded) decoded.recycle()
                scaled
            }

            else -> decoded
        }

        return if (sized.isMutable && sized.config == Bitmap.Config.ARGB_8888) {
            sized
        } else {
            val copy = sized.copy(Bitmap.Config.ARGB_8888, true)
            sized.recycle()
            copy
        }
    }

    /**
     * PASS 1: Completely wipes out 100% of Japanese kanji, kana, colored ink, and furigana for one
     * bubble using a 100% solid opaque fill (alpha = 255, NO per-pixel color filtering) and returns
     * the clean full-width text rectangle ready for PASS 2.
     */
    private fun executePass1WipeOut(
        canvas: Canvas,
        bitmap: Bitmap,
        bubble: TranslatedBubble,
        imgW: Float,
        imgH: Float
    ): PreparedDialogueDraw? {
        val eraseBase = bubbleToEraseRectF(bubble, imgW, imgH)
        if (eraseBase.width() < 12f || eraseBase.height() < 12f) return null

        // Generous safety padding: +4% left/top/bottom, +10% right side for vertical furigana
        val padL = max(PAD_MIN_STANDARD_PX, eraseBase.width() * PAD_RATIO_STANDARD)
        val padT = max(PAD_MIN_STANDARD_PX, eraseBase.height() * PAD_RATIO_STANDARD)
        val padB = max(PAD_MIN_STANDARD_PX, eraseBase.height() * PAD_RATIO_STANDARD)
        val padR = max(PAD_MIN_RIGHT_PX, eraseBase.width() * PAD_RATIO_RIGHT_FURIGANA)

        val paddedEraseRect = RectF(
            (eraseBase.left - padL).coerceIn(0f, imgW),
            (eraseBase.top - padT).coerceIn(0f, imgH),
            (eraseBase.right + padR).coerceIn(0f, imgW),
            (eraseBase.bottom + padB).coerceIn(0f, imgH)
        )
        if (paddedEraseRect.width() < 16f || paddedEraseRect.height() < 16f) return null

        val classification = classifyBubble(
            bitmap = bitmap,
            baseRect = eraseBase,
            shape = bubble.shape
        )
        val displayText = formatMangaDialogueText(bubble.text)

        // Floating text over detailed artwork (no uniform white/black bubble):
        // Draw solid opaque #F8F8FA rounded pill box with subtle 2px #222222 border covering 100% of eraseRect
        if (classification.isFloatingOverArtwork) {
            val cardRadius = (min(paddedEraseRect.width(), paddedEraseRect.height()) * 0.16f)
                .coerceIn(10f, 24f)

            val shadowOffset = 3f
            val shadowRect = RectF(
                paddedEraseRect.left + shadowOffset,
                paddedEraseRect.top + shadowOffset,
                (paddedEraseRect.right + shadowOffset).coerceAtMost(imgW),
                (paddedEraseRect.bottom + shadowOffset).coerceAtMost(imgH)
            )
            val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.argb(58, 17, 17, 24)
            }
            canvas.drawRoundRect(shadowRect, cardRadius, cardRadius, shadowPaint)

            val cardFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.parseColor("#F8F8FA")
                alpha = 255
            }
            canvas.drawRoundRect(paddedEraseRect, cardRadius, cardRadius, cardFillPaint)

            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = Color.parseColor("#222222")
                strokeWidth = 2f
            }
            val insetStroke = 1f
            val borderRect = RectF(
                paddedEraseRect.left + insetStroke,
                paddedEraseRect.top + insetStroke,
                paddedEraseRect.right - insetStroke,
                paddedEraseRect.bottom - insetStroke
            )
            canvas.drawRoundRect(borderRect, cardRadius, cardRadius, borderPaint)

            val innerPadX = (paddedEraseRect.width() * 0.06f).coerceIn(6f, 16f)
            val innerPadY = (paddedEraseRect.height() * 0.06f).coerceIn(5f, 14f)
            val textRect = RectF(
                paddedEraseRect.left + innerPadX,
                paddedEraseRect.top + innerPadY,
                paddedEraseRect.right - innerPadX,
                paddedEraseRect.bottom - innerPadY
            )
            return PreparedDialogueDraw(
                displayText = displayText,
                textRect = textRect,
                textColor = Color.parseColor("#111111")
            )
        }

        // Normal light (#FFFFFF) or dark (#141414) speech/narration bubble:
        // Probe outward left/right (and slightly vertically) inside pure neutral bubble white/dark
        // to recover the full clean interior width without touching outlines, skin, hair, or art.
        val probedInterior = probeCleanBubbleInterior(
            bitmap = bitmap,
            eraseRect = paddedEraseRect,
            isDarkBubble = classification.isDarkBubble,
            imgW = imgW,
            imgH = imgH
        )

        val solidPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = classification.fillColor
            alpha = 255
        }

        // First wipe the full probed clean bubble interior with a smooth solid oval/roundRect
        if (probedInterior != null) {
            if (bubble.shape == "rect") {
                val r = (min(probedInterior.width(), probedInterior.height()) * 0.08f).coerceIn(4f, 14f)
                canvas.drawRoundRect(probedInterior, r, r, solidPaint)
            } else {
                canvas.drawOval(probedInterior, solidPaint)
            }
        }

        // ALWAYS paint a 100% solid opaque rounded rect across the ENTIRE paddedEraseRect
        // (alpha = 255, NO per-pixel color filtering) so EVERY black, pink, red, and blue
        // Japanese character and furigana column is 100% wiped out!
        val eraseCornerRadius = if (bubble.shape == "rect") {
            (min(paddedEraseRect.width(), paddedEraseRect.height()) * 0.08f).coerceIn(4f, 12f)
        } else {
            (min(paddedEraseRect.width(), paddedEraseRect.height()) * 0.22f).coerceIn(10f, 28f)
        }
        canvas.drawRoundRect(paddedEraseRect, eraseCornerRadius, eraseCornerRadius, solidPaint)

        // Build full-width safe text area combining the wiped eraseRect + probed bubble width
        val safeTextLeft: Float
        val safeTextRight: Float
        val safeTextTop: Float
        val safeTextBottom: Float

        if (probedInterior != null) {
            // Use the wider safe horizontal span of the bubble so English wraps cleanly with large text
            val insetProbedX = (probedInterior.width() * 0.07f).coerceIn(6f, 20f)
            val insetProbedY = (probedInterior.height() * 0.07f).coerceIn(6f, 18f)
            val pLeft = probedInterior.left + insetProbedX
            val pRight = probedInterior.right - insetProbedX
            val pTop = probedInterior.top + insetProbedY
            val pBottom = probedInterior.bottom - insetProbedY

            safeTextLeft = min(paddedEraseRect.left + 4f, pLeft)
            safeTextRight = max(paddedEraseRect.right - 4f, pRight)
            safeTextTop = min(paddedEraseRect.top + 4f, pTop)
            safeTextBottom = max(paddedEraseRect.bottom - 4f, pBottom)
        } else {
            val insetX = (paddedEraseRect.width() * 0.04f).coerceIn(4f, 12f)
            val insetY = (paddedEraseRect.height() * 0.04f).coerceIn(4f, 12f)
            safeTextLeft = paddedEraseRect.left + insetX
            safeTextRight = paddedEraseRect.right - insetX
            safeTextTop = paddedEraseRect.top + insetY
            safeTextBottom = paddedEraseRect.bottom - insetY
        }

        val textRect = RectF(
            safeTextLeft.coerceIn(0f, imgW),
            safeTextTop.coerceIn(0f, imgH),
            safeTextRight.coerceIn(safeTextLeft + 16f, imgW),
            safeTextBottom.coerceIn(safeTextTop + 16f, imgH)
        )

        return PreparedDialogueDraw(
            displayText = displayText,
            textRect = textRect,
            textColor = classification.textColor
        )
    }

    /**
     * PASS 2: Draws crisp, large HD English text centered cleanly inside the already-wiped bubble.
     */
    private fun executePass2DrawEnglish(
        canvas: Canvas,
        item: PreparedDialogueDraw,
        imgW: Float,
        imgH: Float
    ) {
        val textRect = item.textRect
        val availW = textRect.width().roundToInt().coerceAtLeast(24)
        val availH = textRect.height().coerceAtLeast(24f)

        val textPaint = TextPaint(TEXT_PAINT_FLAGS).apply {
            color = item.textColor
            typeface = mangaTypeface
            letterSpacing = 0.02f
        }

        // Large, clear, HD font sizing calibrated for 1600px+ upscaled canvas
        val minTextSize = (imgW * 0.018f).coerceAtLeast(26f)
        val maxTextSize = (imgW * 0.038f).coerceAtLeast(48f)

        val layout = fitHdMangaTextLayout(
            text = item.displayText,
            paint = textPaint,
            maxWidth = availW,
            maxHeight = availH,
            preferredMinSize = minTextSize,
            maxTextSize = maxTextSize
        )

        val drawX = textRect.left + ((textRect.width() - layout.width) / 2f)
        val drawY = textRect.top + ((availH - layout.height) / 2f).coerceAtLeast(0f)

        canvas.save()
        canvas.translate(drawX, drawY)
        layout.draw(canvas)
        canvas.restore()
    }

    /**
     * Determines light vs dark bubble polarity (average luminance < 95 -> dark #141414, else #FFFFFF)
     * and detects whether the text is floating over detailed artwork rather than a uniform bubble.
     */
    private fun classifyBubble(
        bitmap: Bitmap,
        baseRect: RectF,
        shape: String
    ): BubbleClassification {
        val maxX = (bitmap.width - 1).coerceAtLeast(0)
        val maxY = (bitmap.height - 1).coerceAtLeast(0)

        var lumSum = 0.0
        var lumCount = 0
        val gridSteps = 8
        for (iy in 0..gridSteps) {
            val y = (baseRect.top + (baseRect.height() * iy) / gridSteps).roundToInt().coerceIn(0, maxY)
            for (ix in 0..gridSteps) {
                val x = (baseRect.left + (baseRect.width() * ix) / gridSteps).roundToInt().coerceIn(0, maxX)
                val c = bitmap.getPixel(x, y)
                val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
                lumSum += lum
                lumCount++
            }
        }
        val avgLum = if (lumCount > 0) lumSum / lumCount else 255.0

        // Sample perimeter ring around baseRect to verify uniform white/dark bubble vs detailed artwork
        val l = baseRect.left.roundToInt().coerceIn(0, maxX)
        val t = baseRect.top.roundToInt().coerceIn(0, maxY)
        val r = baseRect.right.roundToInt().coerceIn(l, maxX)
        val b = baseRect.bottom.roundToInt().coerceIn(t, maxY)

        val borderLums = ArrayList<Double>(128)
        var borderNeutralWhite = 0
        var borderNeutralDark = 0
        var borderTotal = 0

        fun sampleBorder(px: Int, py: Int) {
            val cx = px.coerceIn(0, maxX)
            val cy = py.coerceIn(0, maxY)
            val c = bitmap.getPixel(cx, cy)
            val cr = Color.red(c)
            val cg = Color.green(c)
            val cb = Color.blue(c)
            val lum = 0.299 * cr + 0.587 * cg + 0.114 * cb
            borderLums.add(lum)
            borderTotal++
            if (isNeutralBubbleWhite(c)) {
                borderNeutralWhite++
            } else if (isNeutralBubbleDark(c)) {
                borderNeutralDark++
            }
        }

        val samples = 16
        val offsets = intArrayOf(3, 7)
        for (off in offsets) {
            for (i in 0..samples) {
                val x = l + ((r - l) * i) / samples
                sampleBorder(x, t - off)
                sampleBorder(x, b + off)
            }
            for (i in 0..samples) {
                val y = t + ((b - t) * i) / samples
                sampleBorder(l - off, y)
                sampleBorder(r + off, y)
            }
        }

        val isDarkBubble = avgLum < DARK_BUBBLE_AVG_LUM_THRESHOLD && borderNeutralDark >= borderNeutralWhite
        val matchingNeutral = if (isDarkBubble) borderNeutralDark else borderNeutralWhite
        val uniformRatio = if (borderTotal > 0) matchingNeutral.toFloat() / borderTotal.toFloat() else 0f
        val borderVariance = computeVariance(borderLums)

        val isFloating = shape == "none" ||
            uniformRatio < BORDER_UNIFORM_THRESHOLD ||
            borderVariance > BORDER_MAX_LUM_VARIANCE

        val fillColor = if (isDarkBubble) Color.parseColor("#141414") else Color.WHITE
        val textColor = if (isDarkBubble) Color.WHITE else Color.parseColor("#111111")

        return BubbleClassification(
            isDarkBubble = isDarkBubble,
            isFloatingOverArtwork = isFloating,
            fillColor = fillColor,
            textColor = textColor
        )
    }

    /**
     * Probes outward left/right (and slightly up/down) from [eraseRect] strictly inside pure
     * neutral bubble white (`r >= 240, g >= 240, b >= 240, max-min <= 12`) or dark bubble fill,
     * stopping immediately at black bubble outlines or skin/hair/colored artwork.
     * Recovers the full clean speech-bubble interior width for large horizontal English text.
     */
    private fun probeCleanBubbleInterior(
        bitmap: Bitmap,
        eraseRect: RectF,
        isDarkBubble: Boolean,
        imgW: Float,
        imgH: Float
    ): RectF? {
        val bw = bitmap.width
        val bh = bitmap.height
        val maxX = bw - 1
        val maxY = bh - 1
        if (maxX <= 0 || maxY <= 0) return null

        fun isCleanBg(c: Int): Boolean {
            return if (isDarkBubble) isNeutralBubbleDark(c) else isNeutralBubbleWhite(c)
        }

        val maxProbeX = max(eraseRect.width() * 0.45f, imgW * 0.09f).roundToInt().coerceAtMost(bw / 4)
        val maxProbeY = max(eraseRect.height() * 0.22f, imgH * 0.04f).roundToInt().coerceAtMost(bh / 8)

        val leftEdges = IntArray(7)
        val rightEdges = IntArray(7)
        val startL = eraseRect.left.roundToInt().coerceIn(0, maxX)
        val startR = eraseRect.right.roundToInt().coerceIn(startL, maxX)
        val startT = eraseRect.top.roundToInt().coerceIn(0, maxY)
        val startB = eraseRect.bottom.roundToInt().coerceIn(startT, maxY)
        val hSpan = (startB - startT).coerceAtLeast(1)
        val wSpan = (startR - startL).coerceAtLeast(1)

        // Probe horizontally along 7 scanlines across the vertical core (20%..80%)
        for (i in 0 until 7) {
            val frac = 0.20f + (i * 0.10f)
            val y = (startT + (hSpan * frac).roundToInt()).coerceIn(0, maxY)

            var lx = startL
            var steps = 0
            while (lx > 0 && steps < maxProbeX && isCleanBg(bitmap.getPixel(lx - 1, y))) {
                lx--
                steps++
            }
            leftEdges[i] = lx

            var rx = startR
            steps = 0
            while (rx < maxX && steps < maxProbeX && isCleanBg(bitmap.getPixel(rx + 1, y))) {
                rx++
                steps++
            }
            rightEdges[i] = rx
        }

        // Probe vertically along 5 columns across the horizontal core (25%..75%)
        val topEdges = IntArray(5)
        val botEdges = IntArray(5)
        for (i in 0 until 5) {
            val frac = 0.25f + (i * 0.125f)
            val x = (startL + (wSpan * frac).roundToInt()).coerceIn(0, maxX)

            var ty = startT
            var steps = 0
            while (ty > 0 && steps < maxProbeY && isCleanBg(bitmap.getPixel(x, ty - 1))) {
                ty--
                steps++
            }
            topEdges[i] = ty

            var by = startB
            steps = 0
            while (by < maxY && steps < maxProbeY && isCleanBg(bitmap.getPixel(x, by + 1))) {
                by++
                steps++
            }
            botEdges[i] = by
        }

        leftEdges.sort()
        rightEdges.sort()
        topEdges.sort()
        botEdges.sort()

        // Use conservative inner percentile so curved bubble outlines and hair spikes are NEVER crossed
        val wallGuard = 3f
        val safeLeft = (leftEdges[4].toFloat() + wallGuard).coerceAtMost(eraseRect.left)
        val safeRight = (rightEdges[2].toFloat() - wallGuard).coerceAtLeast(eraseRect.right)
        val safeTop = (topEdges[3].toFloat() + wallGuard).coerceAtMost(eraseRect.top)
        val safeBottom = (botEdges[1].toFloat() - wallGuard).coerceAtLeast(eraseRect.bottom)

        val probed = RectF(
            safeLeft.coerceIn(0f, imgW),
            safeTop.coerceIn(0f, imgH),
            safeRight.coerceIn(0f, imgW),
            safeBottom.coerceIn(0f, imgH)
        )
        return if (probed.width() >= eraseRect.width() && probed.height() >= eraseRect.height()) {
            probed
        } else {
            null
        }
    }

    private fun isNeutralBubbleWhite(c: Int): Boolean {
        val r = Color.red(c)
        val g = Color.green(c)
        val b = Color.blue(c)
        if (r < 240 || g < 240 || b < 240) return false
        return (maxOf(r, g, b) - minOf(r, g, b)) <= 12
    }

    private fun isNeutralBubbleDark(c: Int): Boolean {
        val r = Color.red(c)
        val g = Color.green(c)
        val b = Color.blue(c)
        if (r > 32 || g > 32 || b > 32) return false
        return (maxOf(r, g, b) - minOf(r, g, b)) <= 12
    }

    private fun computeVariance(values: List<Double>): Double {
        if (values.size < 2) return 0.0
        var sum = 0.0
        for (v in values) sum += v
        val mean = sum / values.size
        var sqSum = 0.0
        for (v in values) {
            val d = v - mean
            sqSum += d * d
        }
        return sqSum / values.size
    }

    private fun drawSfxOverlay(
        canvas: Canvas,
        sfx: TranslatedBubble,
        imgW: Float,
        imgH: Float
    ) {
        val rect = bubbleToRectF(sfx, imgW, imgH)
        if (rect.width() < 12f || rect.height() < 12f) return

        val sfxText = sfx.text.trim().uppercase(Locale.US)
        val availW = rect.width().roundToInt().coerceAtLeast(24)
        val availH = rect.height().coerceAtLeast(20f)

        val fillPaint = TextPaint(TEXT_PAINT_FLAGS).apply {
            color = Color.WHITE
            typeface = sfxTypeface
            style = Paint.Style.FILL
            letterSpacing = 0.05f
        }

        val minSize = (imgW * 0.018f).coerceAtLeast(26f)
        val maxSize = (imgW * 0.044f).coerceAtLeast(56f)

        val fittedLayout = fitHdMangaTextLayout(
            text = sfxText,
            paint = fillPaint,
            maxWidth = availW,
            maxHeight = availH,
            preferredMinSize = minSize,
            maxTextSize = maxSize
        )

        val strokePaint = TextPaint(fillPaint).apply {
            color = Color.parseColor("#111111")
            style = Paint.Style.STROKE
            strokeWidth = (fillPaint.textSize * 0.24f).coerceIn(4f, 12f)
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }

        val strokeLayout = buildBalancedLayout(sfxText, strokePaint, availW)

        val drawX = rect.left
        val drawY = rect.top + ((availH - fittedLayout.height) / 2f).coerceAtLeast(0f)

        canvas.save()
        canvas.translate(drawX, drawY)
        strokeLayout.draw(canvas)
        fittedLayout.draw(canvas)
        canvas.restore()
    }

    /**
     * Binary-searches the largest crisp HD font size inside [[preferredMinSize], [maxTextSize]]
     * that fits cleanly inside [maxWidth] x [maxHeight] with zero mid-word breaks.
     * If a tiny bubble cannot fit even [preferredMinSize] without overflowing or splitting a word,
     * falls back cleanly to the largest fitting size down to 14f so text is never clipped.
     */
    private fun fitHdMangaTextLayout(
        text: String,
        paint: TextPaint,
        maxWidth: Int,
        maxHeight: Float,
        preferredMinSize: Float,
        maxTextSize: Float
    ): StaticLayout {
        val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }

        fun fitsAt(size: Float): Boolean {
            paint.textSize = size
            for (word in words) {
                if (paint.measureText(word) > maxWidth * 0.98f) return false
            }
            val candidate = buildBalancedLayout(text, paint, maxWidth)
            return candidate.height <= maxHeight && maxLineWidth(candidate) <= maxWidth + 1f
        }

        val hiBound = max(preferredMinSize, maxTextSize)
        val loBound = if (fitsAt(preferredMinSize)) preferredMinSize else 14f

        var low = loBound
        var high = if (loBound == preferredMinSize) hiBound else preferredMinSize
        var bestSize = low

        repeat(14) {
            val mid = (low + high) / 2f
            if (fitsAt(mid)) {
                bestSize = mid
                low = mid
            } else {
                high = mid
            }
        }

        paint.textSize = bestSize.coerceAtLeast(12f)
        return buildBalancedLayout(text, paint, maxWidth)
    }

    private fun buildBalancedLayout(text: String, paint: TextPaint, width: Int): StaticLayout {
        return StaticLayout.Builder
            .obtain(text, 0, text.length, paint, width.coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .setLineSpacing(0f, 0.96f)
            .setIncludePad(false)
            .build()
    }

    private fun maxLineWidth(layout: StaticLayout): Float {
        var maxW = 0f
        for (i in 0 until layout.lineCount) {
            val lineW = layout.getLineWidth(i)
            if (lineW > maxW) maxW = lineW
        }
        return maxW
    }

    private fun formatMangaDialogueText(raw: String): String {
        return raw.trim()
            .replace("...", "…")
            .uppercase(Locale.US)
            .replace("…", "...")
    }

    private fun bubbleToRectF(bubble: TranslatedBubble, imgW: Float, imgH: Float): RectF {
        val left = (bubble.xmin / 1000f) * imgW
        val top = (bubble.ymin / 1000f) * imgH
        val right = (bubble.xmax / 1000f) * imgW
        val bottom = (bubble.ymax / 1000f) * imgH
        return RectF(
            left.coerceIn(0f, imgW),
            top.coerceIn(0f, imgH),
            right.coerceIn(0f, imgW),
            bottom.coerceIn(0f, imgH)
        )
    }

    private fun bubbleToEraseRectF(bubble: TranslatedBubble, imgW: Float, imgH: Float): RectF {
        var ymin = min(bubble.ymin, bubble.eraseYmin)
        var xmin = min(bubble.xmin, bubble.eraseXmin)
        var ymax = max(bubble.ymax, bubble.eraseYmax)
        var xmax = max(bubble.xmax, bubble.eraseXmax)

        bubble.ocrYmin?.let { ymin = min(ymin, it) }
        bubble.ocrXmin?.let { xmin = min(xmin, it) }
        bubble.ocrYmax?.let { ymax = max(ymax, it) }
        bubble.ocrXmax?.let { xmax = max(xmax, it) }

        val left = (xmin / 1000f) * imgW
        val top = (ymin / 1000f) * imgH
        val right = (xmax / 1000f) * imgW
        val bottom = (ymax / 1000f) * imgH
        return RectF(
            left.coerceIn(0f, imgW),
            top.coerceIn(0f, imgH),
            right.coerceIn(0f, imgW),
            bottom.coerceIn(0f, imgH)
        )
    }
}
