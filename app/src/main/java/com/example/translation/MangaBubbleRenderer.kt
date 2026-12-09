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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Manga Bubble Cleaner & English Typesetter (v1.4.0):
 * 1. Guaranteed Colored Text & Furigana Erasure: Expands every dialogue/narration eraseRect
 *    (+6px left/top/bottom, +max(14px, 12% width) right for vertical furigana) and ALWAYS paints
 *    a clean opaque rounded fill (Color.WHITE or #141414) across the entire eraseRect without
 *    skipping colored/saturated Japanese ink (pink, red, blue).
 * 2. Clean Pill Backdrop for Floating Narration Over Artwork: Detects boxes over detailed artwork
 *    (border luminance variance high or < 55% uniform white/black border pixels), skips flood-fill,
 *    and draws a crisp rounded-rectangle card (#F8F8FA with subtle #222222 border & shadow) covering
 *    the padded eraseRect so zero Japanese characters bleed through.
 * 3. Strict Anti-Skin-Leak Flood-Fill: For normal speech bubbles, enforces strict neutral-chroma
 *    pixel checks (white: RGB >= 242 & chroma <= 10; dark: RGB <= 28 & chroma <= 10) AND a hard
 *    bounding clamp of box_2d + max 6% margin so flood-fill never leaks onto pale skin or faces.
 * 4. Artwork-Safe SFX: Renders bold outlined Bangers SFX directly over artwork without solid boxes.
 */
class MangaBubbleRenderer(private val context: Context) {

    companion object {
        private const val MAX_RENDER_DIM = 2600
        private const val OUTPUT_JPEG_QUALITY = 92
        private const val MAX_ROI_PIXELS = 2_400_000
        private const val PAD_STANDARD_PX = 6f
        private const val PAD_RIGHT_MIN_PX = 14f
        private const val PAD_RIGHT_WIDTH_RATIO = 0.12f
        private const val FLOOD_FILL_MAX_MARGIN_RATIO = 0.06f
        private const val BORDER_UNIFORM_THRESHOLD = 0.55f
        private const val BORDER_MAX_LUM_VARIANCE = 1100.0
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

    private data class BubbleAnalysis(
        val isDarkBubble: Boolean,
        val isFloatingOverArtwork: Boolean,
        val fillColor: Int,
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

                dialogueBubbles.forEach { bubble ->
                    drawDialogueBubble(canvas, mutableBitmap, bubble, imgW, imgH)
                }
                sfxBubbles.forEach { sfx ->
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

        val maxSide = max(decoded.width, decoded.height)
        val sized = if (maxSide > MAX_RENDER_DIM) {
            val scale = MAX_RENDER_DIM.toFloat() / maxSide.toFloat()
            val targetW = (decoded.width * scale).roundToInt().coerceAtLeast(1)
            val targetH = (decoded.height * scale).roundToInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
            if (scaled !== decoded) {
                decoded.recycle()
            }
            scaled
        } else {
            decoded
        }

        return if (sized.isMutable && sized.config == Bitmap.Config.ARGB_8888) {
            sized
        } else {
            val copy = sized.copy(Bitmap.Config.ARGB_8888, true)
            sized.recycle()
            copy
        }
    }

    private fun drawDialogueBubble(
        canvas: Canvas,
        bitmap: Bitmap,
        bubble: TranslatedBubble,
        imgW: Float,
        imgH: Float
    ) {
        val rawRect = bubbleToRectF(bubble, imgW, imgH)
        if (rawRect.width() < 10f || rawRect.height() < 10f) return

        val ocrRect = bubbleToOcrRectF(bubble, imgW, imgH)
        val baseRect = if (ocrRect != null) {
            RectF(
                min(rawRect.left, ocrRect.left),
                min(rawRect.top, ocrRect.top),
                max(rawRect.right, ocrRect.right),
                max(rawRect.bottom, ocrRect.bottom)
            )
        } else {
            RectF(rawRect)
        }

        // Expand eraseRect (+6px L/T/B, +max(14px, 12% width) RIGHT for vertical furigana columns)
        val rightPad = max(PAD_RIGHT_MIN_PX, baseRect.width() * PAD_RIGHT_WIDTH_RATIO)
        val eraseRect = RectF(
            (baseRect.left - PAD_STANDARD_PX).coerceIn(0f, imgW),
            (baseRect.top - PAD_STANDARD_PX).coerceIn(0f, imgH),
            (baseRect.right + rightPad).coerceIn(0f, imgW),
            (baseRect.bottom + PAD_STANDARD_PX).coerceIn(0f, imgH)
        )
        if (eraseRect.width() < 12f || eraseRect.height() < 12f) return

        val analysis = analyzeBubbleBorderAndPolarity(
            bitmap = bitmap,
            rawRect = rawRect,
            eraseRect = eraseRect,
            shape = bubble.shape
        )
        val displayText = formatMangaDialogueText(bubble.text)

        // CASE 1: Floating narration / text directly over detailed artwork (no uniform bubble border)
        // Skip flood-fill completely and render a crisp opaque rounded pill card so zero kanji shows through!
        if (analysis.isFloatingOverArtwork) {
            drawFloatingNarrationCard(
                canvas = canvas,
                eraseRect = eraseRect,
                displayText = displayText,
                imgW = imgW,
                imgH = imgH
            )
            return
        }

        // CASE 2: Normal white or dark speech/narration bubble
        // Step A: Run strict anti-skin-leak flood-fill tightly clamped to box_2d (+ max 6% margin)
        val floodCleanedRect = runStrictAntiSkinFloodFill(
            bitmap = bitmap,
            box2dRect = rawRect,
            eraseRect = eraseRect,
            isDarkBubble = analysis.isDarkBubble,
            fillColor = analysis.fillColor,
            isRectShape = bubble.shape == "rect"
        )

        // Step B: ALWAYS paint a clean, opaque rounded fill across the entire eraseRect
        // so 100% of black, pink, red, or blue Japanese glyphs and right-side furigana are erased!
        val cornerRadius = if (bubble.shape == "rect") {
            (min(eraseRect.width(), eraseRect.height()) * 0.10f).coerceIn(4f, 12f)
        } else {
            (min(eraseRect.width(), eraseRect.height()) * 0.22f).coerceIn(8f, 24f)
        }
        val opaqueFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = analysis.fillColor
        }
        canvas.drawRoundRect(eraseRect, cornerRadius, cornerRadius, opaqueFillPaint)

        // Step C: Choose the optimal clean typesetting rect (preferring flood-cleaned inscribed area
        // when it is wider/larger than eraseRect while staying squarely centered over the bubble)
        val eraseInnerRect = RectF(
            eraseRect.left + (eraseRect.width() * 0.05f).coerceIn(3f, 10f),
            eraseRect.top + (eraseRect.height() * 0.05f).coerceIn(3f, 10f),
            eraseRect.right - (eraseRect.width() * 0.05f).coerceIn(3f, 10f),
            eraseRect.bottom - (eraseRect.height() * 0.05f).coerceIn(3f, 10f)
        )

        val textRect = if (floodCleanedRect != null &&
            floodCleanedRect.width() >= eraseInnerRect.width() * 0.85f &&
            floodCleanedRect.height() >= eraseInnerRect.height() * 0.80f
        ) {
            floodCleanedRect
        } else {
            eraseInnerRect
        }

        drawFittedDialogueText(
            canvas = canvas,
            textRect = textRect,
            displayText = displayText,
            textColor = analysis.textColor,
            imgW = imgW,
            imgH = imgH
        )
    }

    /**
     * Draws a crisp, clean rounded-rectangle narration card (solid #F8F8FA with a subtle 1.5px
     * #222222 border and subtle soft shadow) tightly covering [eraseRect], then centers bold
     * English text cleanly inside it so ZERO Japanese characters show through underneath.
     */
    private fun drawFloatingNarrationCard(
        canvas: Canvas,
        eraseRect: RectF,
        displayText: String,
        imgW: Float,
        imgH: Float
    ) {
        val cardRadius = (min(eraseRect.width(), eraseRect.height()) * 0.16f).coerceIn(8f, 20f)

        // Subtle soft shadow behind the pill card
        val shadowOffset = 2.5f
        val shadowRect = RectF(
            eraseRect.left + shadowOffset,
            eraseRect.top + shadowOffset,
            (eraseRect.right + shadowOffset).coerceAtMost(imgW),
            (eraseRect.bottom + shadowOffset).coerceAtMost(imgH)
        )
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(56, 17, 17, 24)
        }
        canvas.drawRoundRect(shadowRect, cardRadius, cardRadius, shadowPaint)

        // Solid opaque #F8F8FA card fill (100% covers any underlying Japanese kanji/art)
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#F8F8FA")
        }
        canvas.drawRoundRect(eraseRect, cardRadius, cardRadius, fillPaint)

        // Subtle crisp 1.5px #222222 border
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.parseColor("#222222")
            strokeWidth = 1.5f
        }
        val strokeInset = 0.75f
        val borderRect = RectF(
            eraseRect.left + strokeInset,
            eraseRect.top + strokeInset,
            eraseRect.right - strokeInset,
            eraseRect.bottom - strokeInset
        )
        canvas.drawRoundRect(borderRect, cardRadius, cardRadius, borderPaint)

        val padX = (eraseRect.width() * 0.08f).coerceIn(5f, 14f)
        val padY = (eraseRect.height() * 0.08f).coerceIn(4f, 12f)
        val textRect = RectF(
            eraseRect.left + padX,
            eraseRect.top + padY,
            eraseRect.right - padX,
            eraseRect.bottom - padY
        )

        drawFittedDialogueText(
            canvas = canvas,
            textRect = textRect,
            displayText = displayText,
            textColor = Color.parseColor("#111111"),
            imgW = imgW,
            imgH = imgH
        )
    }

    /**
     * Analyzes both the interior polarity (white vs dark bubble) and the perimeter border ring
     * around [rawRect]/[eraseRect] to distinguish a true uniform white/black speech bubble from
     * floating narration text over detailed artwork.
     */
    private fun analyzeBubbleBorderAndPolarity(
        bitmap: Bitmap,
        rawRect: RectF,
        eraseRect: RectF,
        shape: String
    ): BubbleAnalysis {
        val bw = bitmap.width
        val bh = bitmap.height
        val maxX = (bw - 1).coerceAtLeast(0)
        val maxY = (bh - 1).coerceAtLeast(0)

        // 1. Sample interior grid to determine light vs dark polarity using strict neutral-chroma pixels
        var interiorWhite = 0
        var interiorDark = 0
        val gridSteps = 8
        for (iy in 0..gridSteps) {
            val y = (rawRect.top + (rawRect.height() * iy) / gridSteps).roundToInt().coerceIn(0, maxY)
            for (ix in 0..gridSteps) {
                val x = (rawRect.left + (rawRect.width() * ix) / gridSteps).roundToInt().coerceIn(0, maxX)
                val p = bitmap.getPixel(x, y)
                if (isStrictWhiteBubblePixel(p)) {
                    interiorWhite++
                } else if (isStrictDarkBubblePixel(p)) {
                    interiorDark++
                }
            }
        }

        // 2. Sample perimeter ring around rawRect (just inside and just outside its edge)
        val l = rawRect.left.roundToInt().coerceIn(0, maxX)
        val t = rawRect.top.roundToInt().coerceIn(0, maxY)
        val r = rawRect.right.roundToInt().coerceIn(l, maxX)
        val b = rawRect.bottom.roundToInt().coerceIn(t, maxY)

        val borderLums = ArrayList<Double>(128)
        var borderWhite = 0
        var borderDark = 0
        var borderTotal = 0

        fun sampleBorderPixel(px: Int, py: Int) {
            val cx = px.coerceIn(0, maxX)
            val cy = py.coerceIn(0, maxY)
            val c = bitmap.getPixel(cx, cy)
            val cr = Color.red(c)
            val cg = Color.green(c)
            val cb = Color.blue(c)
            val lum = 0.299 * cr + 0.587 * cg + 0.114 * cb
            borderLums.add(lum)
            borderTotal++
            if (isStrictWhiteBubblePixel(c)) {
                borderWhite++
            } else if (isStrictDarkBubblePixel(c)) {
                borderDark++
            }
        }

        val edgeSamplesX = 16
        val edgeSamplesY = 16
        val ringOffsets = intArrayOf(2, 5)
        for (off in ringOffsets) {
            for (i in 0..edgeSamplesX) {
                val x = l + ((r - l) * i) / edgeSamplesX
                sampleBorderPixel(x, t - off)
                sampleBorderPixel(x, b + off)
            }
            for (i in 0..edgeSamplesY) {
                val y = t + ((b - t) * i) / edgeSamplesY
                sampleBorderPixel(l - off, y)
                sampleBorderPixel(r + off, y)
            }
        }

        val totalWhite = interiorWhite + borderWhite
        val totalDark = interiorDark + borderDark
        val isDarkBubble = totalDark > totalWhite && totalDark >= 12

        val uniformBorderCount = if (isDarkBubble) borderDark else borderWhite
        val uniformBorderRatio = if (borderTotal > 0) {
            uniformBorderCount.toFloat() / borderTotal.toFloat()
        } else {
            0f
        }

        val borderLumVariance = computeVariance(borderLums)

        // Floating narration over detailed artwork if:
        // - Explicitly marked shape == "none"
        // - OR < 55% of border pixels are uniform neutral white/black
        // - OR border luminance variance is high (indicating detailed artwork/shading behind text)
        val isFloating = shape == "none" ||
            uniformBorderRatio < BORDER_UNIFORM_THRESHOLD ||
            borderLumVariance > BORDER_MAX_LUM_VARIANCE

        val fillColor = if (isDarkBubble) Color.parseColor("#141414") else Color.WHITE
        val textColor = if (isDarkBubble) Color.WHITE else Color.parseColor("#111111")

        return BubbleAnalysis(
            isDarkBubble = isDarkBubble,
            isFloatingOverArtwork = isFloating,
            fillColor = fillColor,
            textColor = textColor
        )
    }

    /**
     * Strict Anti-Skin-Leak Flood-Fill for normal speech bubbles:
     * a) Strict neutral-chroma pixel check:
     *    - White bubble interior: r >= 242 && g >= 242 && b >= 242 && (max - min) <= 10
     *    - Dark bubble interior:  r <= 28  && g <= 28  && b <= 28  && (max - min) <= 10
     *    Pale human skin always has higher R-B chroma and immediately stops the flood-fill.
     * b) Hard bounding clamp: NEVER allows flood-fill outside [box2dRect] + max 6% margin.
     */
    private fun runStrictAntiSkinFloodFill(
        bitmap: Bitmap,
        box2dRect: RectF,
        eraseRect: RectF,
        isDarkBubble: Boolean,
        fillColor: Int,
        isRectShape: Boolean
    ): RectF? {
        val bw = bitmap.width
        val bh = bitmap.height

        // Hard bounding clamp: box_2d + max 6% margin
        val marginX = box2dRect.width() * FLOOD_FILL_MAX_MARGIN_RATIO
        val marginY = box2dRect.height() * FLOOD_FILL_MAX_MARGIN_RATIO

        val roiLeft = (box2dRect.left - marginX).roundToInt().coerceIn(0, bw - 1)
        val roiTop = (box2dRect.top - marginY).roundToInt().coerceIn(0, bh - 1)
        val roiRight = (box2dRect.right + marginX).roundToInt().coerceIn(roiLeft + 1, bw)
        val roiBottom = (box2dRect.bottom + marginY).roundToInt().coerceIn(roiTop + 1, bh)

        val roiW = roiRight - roiLeft
        val roiH = roiBottom - roiTop
        if (roiW < 12 || roiH < 12 || roiW.toLong() * roiH.toLong() > MAX_ROI_PIXELS) {
            return null
        }

        val pixels = IntArray(roiW * roiH)
        bitmap.getPixels(pixels, 0, roiW, roiLeft, roiTop, roiW, roiH)

        fun isStrictInterior(px: Int): Boolean {
            return if (isDarkBubble) isStrictDarkBubblePixel(px) else isStrictWhiteBubblePixel(px)
        }

        val visited = BooleanArray(roiW * roiH)
        val queue = IntArray(roiW * roiH)
        var head = 0
        var tail = 0

        val seedLeft = (box2dRect.left.roundToInt() - roiLeft).coerceIn(0, roiW - 1)
        val seedRight = (box2dRect.right.roundToInt() - roiLeft).coerceIn(seedLeft, roiW - 1)
        val seedTop = (box2dRect.top.roundToInt() - roiTop).coerceIn(0, roiH - 1)
        val seedBottom = (box2dRect.bottom.roundToInt() - roiTop).coerceIn(seedTop, roiH - 1)

        val stepX = max(1, (seedRight - seedLeft) / 16)
        val stepY = max(1, (seedBottom - seedTop) / 16)
        var sy = seedTop
        while (sy <= seedBottom) {
            var sx = seedLeft
            while (sx <= seedRight) {
                val idx = sy * roiW + sx
                if (!visited[idx] && isStrictInterior(pixels[idx])) {
                    visited[idx] = true
                    queue[tail++] = idx
                }
                sx += stepX
            }
            sy += stepY
        }

        if (tail < 20) return null

        val rowMinX = IntArray(roiH) { Int.MAX_VALUE }
        val rowMaxX = IntArray(roiH) { -1 }
        val colMinY = IntArray(roiW) { Int.MAX_VALUE }
        val colMaxY = IntArray(roiW) { -1 }

        while (head < tail) {
            val cur = queue[head++]
            val cx = cur % roiW
            val cy = cur / roiW

            if (cx < rowMinX[cy]) rowMinX[cy] = cx
            if (cx > rowMaxX[cy]) rowMaxX[cy] = cx
            if (cy < colMinY[cx]) colMinY[cx] = cy
            if (cy > colMaxY[cx]) colMaxY[cx] = cy

            if (cx > 0) {
                val n = cur - 1
                if (!visited[n] && isStrictInterior(pixels[n])) {
                    visited[n] = true
                    queue[tail++] = n
                }
            }
            if (cx + 1 < roiW) {
                val n = cur + 1
                if (!visited[n] && isStrictInterior(pixels[n])) {
                    visited[n] = true
                    queue[tail++] = n
                }
            }
            if (cy > 0) {
                val n = cur - roiW
                if (!visited[n] && isStrictInterior(pixels[n])) {
                    visited[n] = true
                    queue[tail++] = n
                }
            }
            if (cy + 1 < roiH) {
                val n = cur + roiW
                if (!visited[n] && isStrictInterior(pixels[n])) {
                    visited[n] = true
                    queue[tail++] = n
                }
            }
        }

        // Dual-axis interior wipe strictly inside the bounded neutral-chroma bubble region:
        // Erases all ink strokes (including colored Japanese text inside the speech bubble!)
        // enclosed on both axes by verified neutral white/dark bubble pixels.
        val cleanMask = BooleanArray(roiW * roiH)
        for (i in visited.indices) {
            if (visited[i]) cleanMask[i] = true
        }

        val borderProtect = if (isRectShape) 3 else 2
        var erasedCount = 0
        for (ry in 0 until roiH) {
            val minX = rowMinX[ry]
            val maxX = rowMaxX[ry]
            if (maxX - minX < borderProtect * 2 + 2) continue

            val startX = (minX + borderProtect).coerceIn(0, roiW - 1)
            val endX = (maxX - borderProtect).coerceIn(startX, roiW - 1)
            val rowOffset = ry * roiW
            for (rx in startX..endX) {
                if (ry < colMinY[rx] + borderProtect || ry > colMaxY[rx] - borderProtect) continue
                val idx = rowOffset + rx
                if (!visited[idx]) {
                    pixels[idx] = fillColor
                    erasedCount++
                }
                cleanMask[idx] = true
            }
        }

        if (erasedCount > 0) {
            bitmap.setPixels(pixels, 0, roiW, roiLeft, roiTop, roiW, roiH)
        }

        val anchorCx = ((eraseRect.centerX() - roiLeft).roundToInt()).coerceIn(0, roiW - 1)
        val anchorCy = ((eraseRect.centerY() - roiTop).roundToInt()).coerceIn(0, roiH - 1)

        return findAnchoredInscribedRect(
            cleanMask = cleanMask,
            roiW = roiW,
            roiH = roiH,
            roiLeft = roiLeft,
            roiTop = roiTop,
            anchorCx = anchorCx,
            anchorCy = anchorCy,
            isRectShape = isRectShape
        )
    }

    private fun isStrictWhiteBubblePixel(c: Int): Boolean {
        val r = Color.red(c)
        val g = Color.green(c)
        val b = Color.blue(c)
        if (r < 242 || g < 242 || b < 242) return false
        val maxC = maxOf(r, g, b)
        val minC = minOf(r, g, b)
        return (maxC - minC) <= 10
    }

    private fun isStrictDarkBubblePixel(c: Int): Boolean {
        val r = Color.red(c)
        val g = Color.green(c)
        val b = Color.blue(c)
        if (r > 28 || g > 28 || b > 28) return false
        val maxC = maxOf(r, g, b)
        val minC = minOf(r, g, b)
        return (maxC - minC) <= 10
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

    /**
     * Computes the largest inscribed clean rectangle strictly inside [cleanMask] anchored around
     * ([anchorCx], [anchorCy]) inside the bounded flood-fill ROI.
     */
    private fun findAnchoredInscribedRect(
        cleanMask: BooleanArray,
        roiW: Int,
        roiH: Int,
        roiLeft: Int,
        roiTop: Int,
        anchorCx: Int,
        anchorCy: Int,
        isRectShape: Boolean
    ): RectF? {
        val wallPad = if (isRectShape) 4 else 3
        val runL = IntArray(roiH) { -1 }
        val runR = IntArray(roiH) { -1 }

        for (ry in 0 until roiH) {
            val rowOffset = ry * roiW
            var seedX = anchorCx.coerceIn(0, roiW - 1)
            if (!cleanMask[rowOffset + seedX]) {
                var found = -1
                val maxSearch = max(seedX, roiW - 1 - seedX)
                for (delta in 1..maxSearch) {
                    val leftCandidate = seedX - delta
                    if (leftCandidate >= 0 && cleanMask[rowOffset + leftCandidate]) {
                        found = leftCandidate
                        break
                    }
                    val rightCandidate = seedX + delta
                    if (rightCandidate < roiW && cleanMask[rowOffset + rightCandidate]) {
                        found = rightCandidate
                        break
                    }
                }
                if (found == -1) continue
                seedX = found
            }

            var l = seedX
            while (l > 0 && cleanMask[rowOffset + l - 1]) l--
            var r = seedX
            while (r < roiW - 1 && cleanMask[rowOffset + r + 1]) r++

            val safeL = l + wallPad
            val safeR = r - wallPad
            if (safeR - safeL >= 16) {
                runL[ry] = safeL
                runR[ry] = safeR
            }
        }

        var centerRow = anchorCy.coerceIn(0, roiH - 1)
        if (runL[centerRow] < 0) {
            var foundRow = -1
            for (d in 1..max(roiH - 1 - centerRow, centerRow)) {
                if (centerRow - d >= 0 && runL[centerRow - d] >= 0) {
                    foundRow = centerRow - d
                    break
                }
                if (centerRow + d < roiH && runL[centerRow + d] >= 0) {
                    foundRow = centerRow + d
                    break
                }
            }
            if (foundRow == -1) return null
            centerRow = foundRow
        }

        var topLimit = centerRow
        while (topLimit > 0 && runL[topLimit - 1] >= 0) topLimit--
        var botLimit = centerRow
        while (botLimit < roiH - 1 && runL[botLimit + 1] >= 0) botLimit++

        val safeTopLimit = (topLimit + wallPad).coerceAtMost(centerRow)
        val safeBotLimit = (botLimit - wallPad).coerceAtLeast(centerRow)
        if (safeBotLimit - safeTopLimit < 14) return null

        val yStep = max(1, (safeBotLimit - safeTopLimit) / 48)
        val refDim = max(roiW, roiH).coerceAtLeast(32).toDouble()

        var bestScore = -1.0
        var bestL = 0
        var bestT = 0
        var bestR = 0
        var bestB = 0

        var t = centerRow
        var runningMaxLUp = runL[centerRow]
        var runningMinRUp = runR[centerRow]

        while (t >= safeTopLimit) {
            if (runL[t] > runningMaxLUp) runningMaxLUp = runL[t]
            if (runR[t] < runningMinRUp) runningMinRUp = runR[t]

            if (runningMinRUp - runningMaxLUp >= 18) {
                var curMaxL = runningMaxLUp
                var curMinR = runningMinRUp
                var b = centerRow
                while (b <= safeBotLimit) {
                    if (runL[b] > curMaxL) curMaxL = runL[b]
                    if (runR[b] < curMinR) curMinR = runR[b]
                    val w = curMinR - curMaxL
                    if (w < 18) break

                    val h = b - t
                    if (h >= 16) {
                        val area = w.toDouble() * h.toDouble()
                        val rectCx = (curMaxL + curMinR) * 0.5
                        val rectCy = (t + b) * 0.5
                        val distNorm = (abs(rectCx - anchorCx) + abs(rectCy - anchorCy)) / refDim
                        val centerWeight = 1.0 / (1.0 + distNorm * 0.55)
                        val widthFactor = if (w < 42) 0.72 else 1.0
                        val score = area * centerWeight * widthFactor
                        if (score > bestScore) {
                            bestScore = score
                            bestL = curMaxL
                            bestT = t
                            bestR = curMinR
                            bestB = b
                        }
                    }

                    if (b == safeBotLimit) break
                    val nextB = min(safeBotLimit, b + yStep)
                    for (midY in (b + 1) until nextB) {
                        if (runL[midY] > curMaxL) curMaxL = runL[midY]
                        if (runR[midY] < curMinR) curMinR = runR[midY]
                    }
                    b = nextB
                }
            }

            if (t == safeTopLimit) break
            val nextT = max(safeTopLimit, t - yStep)
            for (midY in (nextT + 1) until t) {
                if (runL[midY] > runningMaxLUp) runningMaxLUp = runL[midY]
                if (runR[midY] < runningMinRUp) runningMinRUp = runR[midY]
            }
            t = nextT
        }

        if (bestScore <= 0.0) return null

        val innerPadX = ((bestR - bestL) * 0.05f).coerceIn(3f, 12f)
        val innerPadY = ((bestB - bestT) * 0.04f).coerceIn(2f, 10f)

        val finalRect = RectF(
            roiLeft + bestL + innerPadX,
            roiTop + bestT + innerPadY,
            roiLeft + bestR - innerPadX,
            roiTop + bestB - innerPadY
        )
        return if (finalRect.width() >= 18f && finalRect.height() >= 14f) finalRect else null
    }

    private fun drawFittedDialogueText(
        canvas: Canvas,
        textRect: RectF,
        displayText: String,
        textColor: Int,
        imgW: Float,
        imgH: Float
    ) {
        val availW = textRect.width().roundToInt().coerceAtLeast(18)
        val availH = textRect.height().coerceAtLeast(16f)

        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textColor
            typeface = mangaTypeface
            letterSpacing = 0.02f
        }

        val imgMin = min(imgW, imgH)
        val minTextSize = (imgMin * 0.0115f).coerceIn(11f, 16f)
        val maxTextSize = (imgMin * 0.031f).coerceIn(18f, 44f)

        val layout = fitMangaTextLayout(
            text = displayText,
            paint = textPaint,
            maxWidth = availW,
            maxHeight = availH,
            minTextSize = minTextSize,
            maxTextSize = min(maxTextSize, availH * 0.44f).coerceAtLeast(minTextSize)
        )

        val drawX = textRect.left + ((textRect.width() - layout.width) / 2f)
        val drawY = textRect.top + ((availH - layout.height) / 2f).coerceAtLeast(0f)

        canvas.save()
        canvas.translate(drawX, drawY)
        layout.draw(canvas)
        canvas.restore()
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
        val availW = rect.width().roundToInt().coerceAtLeast(20)
        val availH = rect.height().coerceAtLeast(18f)
        val imgMin = min(imgW, imgH)

        val fillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = sfxTypeface
            style = Paint.Style.FILL
            letterSpacing = 0.05f
        }

        val minSize = (imgMin * 0.014f).coerceIn(12f, 18f)
        val maxSize = (imgMin * 0.036f).coerceIn(18f, 44f)

        val fittedLayout = fitMangaTextLayout(
            text = sfxText,
            paint = fillPaint,
            maxWidth = availW,
            maxHeight = availH,
            minTextSize = minSize,
            maxTextSize = min(maxSize, availH * 0.48f).coerceAtLeast(minSize)
        )

        val strokePaint = TextPaint(fillPaint).apply {
            color = Color.parseColor("#111111")
            style = Paint.Style.STROKE
            strokeWidth = (fillPaint.textSize * 0.24f).coerceIn(3.5f, 10f)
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
     * Binary-searches the largest legible font size that:
     * 1) Fits cleanly inside [maxHeight]
     * 2) NEVER splits any word mid-word (every individual word fits within maxWidth)
     */
    private fun fitMangaTextLayout(
        text: String,
        paint: TextPaint,
        maxWidth: Int,
        maxHeight: Float,
        minTextSize: Float,
        maxTextSize: Float
    ): StaticLayout {
        val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }

        var low = 7f
        var high = max(minTextSize, maxTextSize)
        var bestSize = low

        repeat(12) {
            val mid = (low + high) / 2f
            paint.textSize = mid

            var widestWord = 0f
            for (word in words) {
                val w = paint.measureText(word)
                if (w > widestWord) widestWord = w
            }

            if (widestWord > maxWidth * 0.98f) {
                high = mid
            } else {
                val candidate = buildBalancedLayout(text, paint, maxWidth)
                val fitsHeight = candidate.height <= maxHeight
                val fitsWidth = maxLineWidth(candidate) <= maxWidth + 1f
                if (fitsHeight && fitsWidth) {
                    bestSize = mid
                    low = mid
                } else {
                    high = mid
                }
            }
        }

        paint.textSize = bestSize.coerceAtLeast(7f)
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

    private fun bubbleToOcrRectF(bubble: TranslatedBubble, imgW: Float, imgH: Float): RectF? {
        val y1 = bubble.ocrYmin ?: return null
        val x1 = bubble.ocrXmin ?: return null
        val y2 = bubble.ocrYmax ?: return null
        val x2 = bubble.ocrXmax ?: return null
        val left = ((x1 / 1000f) * imgW).coerceIn(0f, imgW)
        val top = ((y1 / 1000f) * imgH).coerceIn(0f, imgH)
        val right = ((x2 / 1000f) * imgW).coerceIn(left, imgW)
        val bottom = ((y2 / 1000f) * imgH).coerceIn(top, imgH)
        return if (right - left >= 6f && bottom - top >= 6f) RectF(left, top, right, bottom) else null
    }
}
