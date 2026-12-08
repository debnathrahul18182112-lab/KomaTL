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
 * Professional manga bubble cleaner & English typesetter:
 * 1. Samples true interior bubble color (preserves pink, blue, cream, white, and dark bubbles).
 * 2. Runs a fast border-respecting BFS flood-fill with leak detection to discover the full
 *    speech bubble interior, erase Japanese text cleanly without touching bubble borders or hair,
 *    and recover full horizontal oval width for natural English typesetting.
 * 3. Renders crisp ALL-CAPS Comic Neue lettering with balanced line wrapping and a strict
 *    zero-mid-word-break guarantee.
 */
class MangaBubbleRenderer(private val context: Context) {

    companion object {
        private const val MAX_RENDER_DIM = 2600
        private const val OUTPUT_JPEG_QUALITY = 92
        private const val BG_COLOR_DIST_THRESHOLD = 46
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

    private data class BubbleColorProfile(
        val fillColor: Int,
        val textColor: Int,
        val isDarkBubble: Boolean
    )

    private data class CleanedBubbleArea(
        val textRect: RectF,
        val matchedClosedBubble: Boolean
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
        if (rawRect.width() < 12f || rawRect.height() < 12f) return

        val profile = sampleTrueBubbleColor(bitmap, rawRect)
        val displayText = formatMangaDialogueText(bubble.text)

        // If Gemini flagged borderless text over artwork, draw clean outlined lettering without giant box
        if (bubble.shape == "none") {
            drawBorderlessText(canvas, rawRect, displayText, profile, imgW, imgH)
            return
        }

        // Try border-respecting BFS flood-fill (handles both enclosed bubbles AND bubbles touching white gutters)
        val cleaned = cleanBubbleInteriorWithFloodFill(
            bitmap = bitmap,
            rawRect = rawRect,
            bgColor = profile.fillColor,
            isRectShape = bubble.shape == "rect"
        ) ?: cleanMarginTouchingBubbleInterior(
            bitmap = bitmap,
            rawRect = rawRect,
            bgColor = profile.fillColor,
            isRectShape = bubble.shape == "rect"
        )

        val textRect = if (cleaned != null) {
            cleaned.textRect
        } else {
            // Final fallback for open/gradient artwork bubbles
            val padX = (rawRect.width() * 0.08f).coerceIn(4f, 16f)
            val padY = (rawRect.height() * 0.06f).coerceIn(4f, 14f)
            val paddedRect = RectF(
                (rawRect.left - padX).coerceAtLeast(0f),
                (rawRect.top - padY).coerceAtLeast(0f),
                (rawRect.right + padX).coerceAtMost(imgW),
                (rawRect.bottom + padY).coerceAtMost(imgH)
            )
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = profile.fillColor
            }
            if (bubble.shape == "rect") {
                val radius = (min(paddedRect.width(), paddedRect.height()) * 0.14f).coerceIn(6f, 20f)
                canvas.drawRoundRect(paddedRect, radius, radius, fillPaint)
            } else {
                canvas.drawOval(paddedRect, fillPaint)
            }
            val insetX = paddedRect.width() * 0.09f
            val insetY = paddedRect.height() * 0.09f
            RectF(
                paddedRect.left + insetX,
                paddedRect.top + insetY,
                paddedRect.right - insetX,
                paddedRect.bottom - insetY
            )
        }

        val availW = textRect.width().roundToInt().coerceAtLeast(18)
        val availH = textRect.height().coerceAtLeast(16f)

        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = profile.textColor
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
            maxTextSize = min(maxTextSize, availH * 0.42f).coerceAtLeast(minTextSize)
        )

        val drawX = textRect.left + ((textRect.width() - layout.width) / 2f)
        val drawY = textRect.top + ((availH - layout.height) / 2f).coerceAtLeast(0f)

        canvas.save()
        canvas.translate(drawX, drawY)
        layout.draw(canvas)
        canvas.restore()
    }

    /**
     * Border-respecting local flood-fill cleaner for enclosed speech bubbles:
     * Finds the exact connected interior matching [bgColor], verifies it doesn't leak out of
     * the speech bubble, fills each scanline span inside the bubble with [bgColor] (erasing
     * ALL Japanese ink & furigana while preserving borders/hair), and returns the true inscribed text rect.
     */
    private fun cleanBubbleInteriorWithFloodFill(
        bitmap: Bitmap,
        rawRect: RectF,
        bgColor: Int,
        isRectShape: Boolean
    ): CleanedBubbleArea? {
        val bw = bitmap.width
        val bh = bitmap.height

        // Expand generously horizontally & moderately vertically so narrow or slightly shifted
        // Gemini boxes still discover the ENTIRE speech bubble interior!
        val expandX = max(rawRect.width() * 0.75f, rawRect.height() * 0.34f).coerceAtMost(bw * 0.22f)
        val expandY = max(rawRect.height() * 0.24f, 22f).coerceAtMost(bh * 0.11f)

        val roiLeft = (rawRect.left - expandX).roundToInt().coerceIn(0, bw - 1)
        val roiTop = (rawRect.top - expandY).roundToInt().coerceIn(0, bh - 1)
        val roiRight = (rawRect.right + expandX).roundToInt().coerceIn(roiLeft + 1, bw)
        val roiBottom = (rawRect.bottom + expandY).roundToInt().coerceIn(roiTop + 1, bh)

        val roiW = roiRight - roiLeft
        val roiH = roiBottom - roiTop
        if (roiW < 12 || roiH < 12) return null

        val pixels = IntArray(roiW * roiH)
        bitmap.getPixels(pixels, 0, roiW, roiLeft, roiTop, roiW, roiH)

        val bgR = Color.red(bgColor)
        val bgG = Color.green(bgColor)
        val bgB = Color.blue(bgColor)

        fun isBg(idx: Int): Boolean {
            val c = pixels[idx]
            val dr = abs(Color.red(c) - bgR)
            val dg = abs(Color.green(c) - bgG)
            val db = abs(Color.blue(c) - bgB)
            return dr + dg + db <= BG_COLOR_DIST_THRESHOLD * 3 &&
                maxOf(dr, dg, db) <= BG_COLOR_DIST_THRESHOLD + 12
        }

        val visited = BooleanArray(roiW * roiH)
        val queue = IntArray(roiW * roiH)
        var head = 0
        var tail = 0

        val seedLeft = (rawRect.left.roundToInt() - roiLeft).coerceIn(0, roiW - 1)
        val seedRight = (rawRect.right.roundToInt() - roiLeft).coerceIn(seedLeft, roiW - 1)
        val seedTop = (rawRect.top.roundToInt() - roiTop).coerceIn(0, roiH - 1)
        val seedBottom = (rawRect.bottom.roundToInt() - roiTop).coerceIn(seedTop, roiH - 1)

        val stepX = max(1, (seedRight - seedLeft) / 14)
        val stepY = max(1, (seedBottom - seedTop) / 14)
        var y = seedTop
        while (y <= seedBottom) {
            var x = seedLeft
            while (x <= seedRight) {
                val idx = y * roiW + x
                if (!visited[idx] && isBg(idx)) {
                    visited[idx] = true
                    queue[tail++] = idx
                }
                x += stepX
            }
            y += stepY
        }

        if (tail == 0) return null

        var roiEdgeHits = 0
        val rowMinX = IntArray(roiH) { Int.MAX_VALUE }
        val rowMaxX = IntArray(roiH) { -1 }

        while (head < tail) {
            val cur = queue[head++]
            val cx = cur % roiW
            val cy = cur / roiW

            if (cx < rowMinX[cy]) rowMinX[cy] = cx
            if (cx > rowMaxX[cy]) rowMaxX[cy] = cx

            if (cx == 0 || cx == roiW - 1 || cy == 0 || cy == roiH - 1) {
                roiEdgeHits++
            }

            if (cx > 0) {
                val n = cur - 1
                if (!visited[n] && isBg(n)) {
                    visited[n] = true
                    queue[tail++] = n
                }
            }
            if (cx + 1 < roiW) {
                val n = cur + 1
                if (!visited[n] && isBg(n)) {
                    visited[n] = true
                    queue[tail++] = n
                }
            }
            if (cy > 0) {
                val n = cur - roiW
                if (!visited[n] && isBg(n)) {
                    visited[n] = true
                    queue[tail++] = n
                }
            }
            if (cy + 1 < roiH) {
                val n = cur + roiW
                if (!visited[n] && isBg(n)) {
                    visited[n] = true
                    queue[tail++] = n
                }
            }
        }

        // Leak detector: if the flood-fill spilled onto the outer ROI perimeter (e.g., bubble touches white gutter),
        // hand off to cleanMarginTouchingBubbleInterior which handles gutter-touching bubbles cleanly!
        val roiPerimeter = 2 * (roiW + roiH)
        if (roiEdgeHits > roiPerimeter * 0.14f) {
            return null
        }

        var minY = roiH
        var maxY = -1
        for (ry in 0 until roiH) {
            if (rowMaxX[ry] - rowMinX[ry] >= 8) {
                if (ry < minY) minY = ry
                if (ry > maxY) maxY = ry
            }
        }
        if (maxY - minY < 14) return null

        val borderProtectPx = if (isRectShape) 3 else 2
        for (ry in (minY + 1) until maxY) {
            val leftSpan = rowMinX[ry]
            val rightSpan = rowMaxX[ry]
            if (rightSpan - leftSpan < borderProtectPx * 2 + 4) continue

            val fillStart = (leftSpan + borderProtectPx).coerceIn(0, roiW - 1)
            val fillEnd = (rightSpan - borderProtectPx).coerceIn(fillStart, roiW - 1)
            val rowOffset = ry * roiW
            for (rx in fillStart..fillEnd) {
                pixels[rowOffset + rx] = bgColor
            }
        }

        bitmap.setPixels(pixels, 0, roiW, roiLeft, roiTop, roiW, roiH)

        val bubbleH = maxY - minY
        val coreTop = minY + (bubbleH * (if (isRectShape) 0.08f else 0.13f)).roundToInt()
        val coreBottom = maxY - (bubbleH * (if (isRectShape) 0.08f else 0.13f)).roundToInt()
        if (coreBottom - coreTop < 12) return null

        val leftSamples = mutableListOf<Int>()
        val rightSamples = mutableListOf<Int>()
        for (ry in coreTop..coreBottom) {
            if (rowMaxX[ry] > rowMinX[ry]) {
                leftSamples.add(rowMinX[ry])
                rightSamples.add(rowMaxX[ry])
            }
        }
        if (leftSamples.isEmpty()) return null

        leftSamples.sort()
        rightSamples.sort()

        val pLeft = leftSamples[((leftSamples.size - 1) * (if (isRectShape) 0.50f else 0.72f)).roundToInt()]
        val pRight = rightSamples[((rightSamples.size - 1) * (if (isRectShape) 0.50f else 0.28f)).roundToInt()]

        val coreW = (pRight - pLeft).coerceAtLeast(16)
        val innerPadX = (coreW * 0.07f).coerceIn(5f, 18f)
        val innerPadY = ((coreBottom - coreTop) * 0.04f).coerceIn(3f, 12f)

        val finalRect = RectF(
            roiLeft + pLeft + innerPadX,
            roiTop + coreTop + innerPadY,
            roiLeft + pRight - innerPadX,
            roiTop + coreBottom - innerPadY
        )

        if (finalRect.width() < 18f || finalRect.height() < 14f) return null
        return CleanedBubbleArea(textRect = finalRect, matchedClosedBubble = true)
    }

    /**
     * Bounded Dual-Axis Interior Cleaner for speech bubbles that touch white page margins/gutters:
     * Constrains BFS strictly to a tight padded window around [rawRect] and erases any pixel
     * enclosed BOTH horizontally (between rowMinBg..rowMaxBg) AND vertically (between colMinBg..colMaxBg)
     * by the bubble's connected background. Erases 100% of Japanese kanji/furigana without touching
     * curved bubble outlines, faces, or panel artwork!
     */
    private fun cleanMarginTouchingBubbleInterior(
        bitmap: Bitmap,
        rawRect: RectF,
        bgColor: Int,
        isRectShape: Boolean
    ): CleanedBubbleArea? {
        val bw = bitmap.width
        val bh = bitmap.height

        val padX = max(rawRect.width() * 0.18f, 14f).coerceAtMost(bw * 0.10f)
        val padY = max(rawRect.height() * 0.14f, 12f).coerceAtMost(bh * 0.07f)

        val roiLeft = (rawRect.left - padX).roundToInt().coerceIn(0, bw - 1)
        val roiTop = (rawRect.top - padY).roundToInt().coerceIn(0, bh - 1)
        val roiRight = (rawRect.right + padX).roundToInt().coerceIn(roiLeft + 1, bw)
        val roiBottom = (rawRect.bottom + padY).roundToInt().coerceIn(roiTop + 1, bh)

        val roiW = roiRight - roiLeft
        val roiH = roiBottom - roiTop
        if (roiW < 14 || roiH < 14) return null

        val pixels = IntArray(roiW * roiH)
        bitmap.getPixels(pixels, 0, roiW, roiLeft, roiTop, roiW, roiH)

        val bgR = Color.red(bgColor)
        val bgG = Color.green(bgColor)
        val bgB = Color.blue(bgColor)

        fun isBg(idx: Int): Boolean {
            val c = pixels[idx]
            val dr = abs(Color.red(c) - bgR)
            val dg = abs(Color.green(c) - bgG)
            val db = abs(Color.blue(c) - bgB)
            return dr + dg + db <= BG_COLOR_DIST_THRESHOLD * 3 &&
                maxOf(dr, dg, db) <= BG_COLOR_DIST_THRESHOLD + 14
        }

        val visited = BooleanArray(roiW * roiH)
        val queue = IntArray(roiW * roiH)
        var head = 0
        var tail = 0

        val seedLeft = (rawRect.left.roundToInt() - roiLeft).coerceIn(0, roiW - 1)
        val seedRight = (rawRect.right.roundToInt() - roiLeft).coerceIn(seedLeft, roiW - 1)
        val seedTop = (rawRect.top.roundToInt() - roiTop).coerceIn(0, roiH - 1)
        val seedBottom = (rawRect.bottom.roundToInt() - roiTop).coerceIn(seedTop, roiH - 1)

        val stepX = max(1, (seedRight - seedLeft) / 14)
        val stepY = max(1, (seedBottom - seedTop) / 14)
        var sy = seedTop
        while (sy <= seedBottom) {
            var sx = seedLeft
            while (sx <= seedRight) {
                val idx = sy * roiW + sx
                if (!visited[idx] && isBg(idx)) {
                    visited[idx] = true
                    queue[tail++] = idx
                }
                sx += stepX
            }
            sy += stepY
        }

        if (tail == 0) return null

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
                if (!visited[n] && isBg(n)) {
                    visited[n] = true
                    queue[tail++] = n
                }
            }
            if (cx + 1 < roiW) {
                val n = cur + 1
                if (!visited[n] && isBg(n)) {
                    visited[n] = true
                    queue[tail++] = n
                }
            }
            if (cy > 0) {
                val n = cur - roiW
                if (!visited[n] && isBg(n)) {
                    visited[n] = true
                    queue[tail++] = n
                }
            }
            if (cy + 1 < roiH) {
                val n = cur + roiW
                if (!visited[n] && isBg(n)) {
                    visited[n] = true
                    queue[tail++] = n
                }
            }
        }

        // Verify enough of the ROI is actual bubble background
        if (tail < (roiW * roiH) * 0.18f) return null

        val protect = 2
        for (ry in 0 until roiH) {
            val minX = rowMinX[ry]
            val maxX = rowMaxX[ry]
            if (maxX - minX < protect * 2 + 2) continue
            val rowOffset = ry * roiW
            for (rx in (minX + protect)..(maxX - protect)) {
                // Erase ONLY if also bounded vertically by bubble background (preserves panel art & borders)
                if (ry >= colMinY[rx] + protect && ry <= colMaxY[rx] - protect) {
                    pixels[rowOffset + rx] = bgColor
                }
            }
        }

        bitmap.setPixels(pixels, 0, roiW, roiLeft, roiTop, roiW, roiH)

        // Place English text centered inside rawRect's clean core
        val insetX = rawRect.width() * (if (isRectShape) 0.06f else 0.09f)
        val insetY = rawRect.height() * (if (isRectShape) 0.06f else 0.10f)
        val finalRect = RectF(
            rawRect.left + insetX,
            rawRect.top + insetY,
            rawRect.right - insetX,
            rawRect.bottom - insetY
        )
        if (finalRect.width() < 18f || finalRect.height() < 14f) return null
        return CleanedBubbleArea(textRect = finalRect, matchedClosedBubble = false)
    }

    private fun drawBorderlessText(
        canvas: Canvas,
        rect: RectF,
        displayText: String,
        profile: BubbleColorProfile,
        imgW: Float,
        imgH: Float
    ) {
        val availW = rect.width().roundToInt().coerceAtLeast(24)
        val availH = rect.height().coerceAtLeast(20f)
        val imgMin = min(imgW, imgH)

        val fillColor = if (profile.isDarkBubble) Color.WHITE else Color.parseColor("#111111")
        val strokeColor = if (profile.isDarkBubble) Color.parseColor("#111111") else Color.WHITE

        val fillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fillColor
            typeface = mangaTypeface
            style = Paint.Style.FILL
        }

        val minSize = (imgMin * 0.012f).coerceIn(11f, 16f)
        val maxSize = (imgMin * 0.028f).coerceIn(16f, 38f)

        val fillLayout = fitMangaTextLayout(
            text = displayText,
            paint = fillPaint,
            maxWidth = availW,
            maxHeight = availH,
            minTextSize = minSize,
            maxTextSize = min(maxSize, availH * 0.45f).coerceAtLeast(minSize)
        )

        val strokePaint = TextPaint(fillPaint).apply {
            color = strokeColor
            style = Paint.Style.STROKE
            strokeWidth = (fillPaint.textSize * 0.24f).coerceIn(3f, 9f)
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        val strokeLayout = buildBalancedLayout(displayText, strokePaint, availW)

        val drawX = rect.left
        val drawY = rect.top + ((availH - fillLayout.height) / 2f).coerceAtLeast(0f)

        canvas.save()
        canvas.translate(drawX, drawY)
        strokeLayout.draw(canvas)
        fillLayout.draw(canvas)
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
     * 2) NEVER splits any word mid-word (strictly checks every word's width <= maxWidth!)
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

            // Strict zero-mid-word-break check!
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

    /**
     * Samples the true dominant background color of a bubble interior by computing the median
     * RGB of non-ink pixels (preserving pink, blue, cream, white, or dark speech bubbles).
     */
    private fun sampleTrueBubbleColor(bitmap: Bitmap, rect: RectF): BubbleColorProfile {
        val maxX = bitmap.width - 1
        val maxY = bitmap.height - 1
        if (maxX <= 0 || maxY <= 0) {
            return BubbleColorProfile(Color.WHITE, Color.parseColor("#111111"), false)
        }

        val insetX = (rect.width() * 0.10f).coerceIn(1f, 12f)
        val insetY = (rect.height() * 0.10f).coerceIn(1f, 12f)
        val xStart = (rect.left + insetX).roundToInt().coerceIn(0, maxX)
        val xEnd = (rect.right - insetX).roundToInt().coerceIn(xStart, maxX)
        val yStart = (rect.top + insetY).roundToInt().coerceIn(0, maxY)
        val yEnd = (rect.bottom - insetY).roundToInt().coerceIn(yStart, maxY)

        val lightR = mutableListOf<Int>()
        val lightG = mutableListOf<Int>()
        val lightB = mutableListOf<Int>()
        val darkR = mutableListOf<Int>()
        val darkG = mutableListOf<Int>()
        val darkB = mutableListOf<Int>()
        var totalSamples = 0

        val gridSteps = 10
        for (iy in 0..gridSteps) {
            val ty = iy.toFloat() / gridSteps.toFloat()
            val y = (yStart + (yEnd - yStart) * ty).roundToInt().coerceIn(0, maxY)
            for (ix in 0..gridSteps) {
                val tx = ix.toFloat() / gridSteps.toFloat()
                val x = (xStart + (xEnd - xStart) * tx).roundToInt().coerceIn(0, maxX)
                val p = bitmap.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                val lum = 0.299 * r + 0.587 * g + 0.114 * b
                totalSamples++
                if (lum >= 145.0) {
                    lightR.add(r)
                    lightG.add(g)
                    lightB.add(b)
                } else if (lum <= 75.0) {
                    darkR.add(r)
                    darkG.add(g)
                    darkB.add(b)
                }
            }
        }

        // Dark speech bubble if majority of sampled interior is dark
        if (totalSamples > 0 && darkR.size > totalSamples * 0.55 && darkR.size > lightR.size) {
            darkR.sort()
            darkG.sort()
            darkB.sort()
            val mid = darkR.size / 2
            val fill = Color.rgb(darkR[mid], darkG[mid], darkB[mid])
            return BubbleColorProfile(fillColor = fill, textColor = Color.WHITE, isDarkBubble = true)
        }

        // Light or pastel-colored speech bubble (white, pink, sky-blue, cream, yellow)
        if (lightR.isNotEmpty()) {
            lightR.sort()
            lightG.sort()
            lightB.sort()
            val mid = lightR.size / 2
            val r = lightR[mid]
            val g = lightG[mid]
            val b = lightB[mid]
            // Snap near-pure white to crisp #FFFFFF so compression artifacts disappear
            val fill = if (r >= 242 && g >= 242 && b >= 242) Color.WHITE else Color.rgb(r, g, b)
            return BubbleColorProfile(
                fillColor = fill,
                textColor = Color.parseColor("#111111"),
                isDarkBubble = false
            )
        }

        return BubbleColorProfile(Color.WHITE, Color.parseColor("#111111"), false)
    }
}
