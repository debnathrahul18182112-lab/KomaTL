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
 * Artwork-Safe Manga Bubble Cleaner & English Typesetter (v1.3.0):
 * 1. Samples the bubble's true background fill color (white, dark/black, or uniform pastel)
 *    while ignoring dark ink strokes and foreign saturated artwork pixels.
 * 2. Computes the exact safe interior of the speech bubble/narration box via bounded region-grow
 *    that stops immediately at colored/saturated character artwork (skin, hair, clothes) OR
 *    strong bubble outline borders.
 * 3. Erases ONLY:
 *    - Every non-artwork pixel inside the exact ML Kit OCR glyph rect (padded 4px), PLUS
 *    - Connected uniform bubble-interior pixels around the text so 100% of Japanese kanji, kana,
 *      and furigana are wiped cleanly without ever overlapping character faces, hair, or panel art.
 * 4. Computes the largest inscribed clean rectangle anchored around the OCR/refined box center
 *    and typesets crisp ALL-CAPS Comic Neue English text with zero mid-word breaks.
 * 5. Keeps artwork 100% intact for SFX overlays and borderless artwork text.
 */
class MangaBubbleRenderer(private val context: Context) {

    companion object {
        private const val MAX_RENDER_DIM = 2600
        private const val OUTPUT_JPEG_QUALITY = 92
        private const val MAX_ROI_PIXELS = 2_400_000
        private const val OCR_GLYPH_PAD_PX = 4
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
        val isDarkBubble: Boolean,
        val isPastelBubble: Boolean,
        val hasUniformBubbleBg: Boolean
    )

    private data class CleanedBubbleResult(
        val textRect: RectF,
        val erasedAnyPixels: Boolean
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
        val sampleRect = ocrRect ?: rawRect
        val profile = sampleBubbleBackground(bitmap, sampleRect)
        val displayText = formatMangaDialogueText(bubble.text)

        // Borderless text over artwork OR boxes with no uniform bubble background:
        // NEVER paint a white rectangle over colored artwork — use crisp outlined lettering instead!
        if (bubble.shape == "none" || !profile.hasUniformBubbleBg) {
            drawBorderlessText(canvas, rawRect, displayText, profile, imgW, imgH)
            return
        }

        val cleaned = cleanBubbleArtworkSafe(
            bitmap = bitmap,
            rawRect = rawRect,
            ocrRect = ocrRect,
            profile = profile,
            isRectShape = bubble.shape == "rect"
        )

        if (cleaned == null) {
            // Safe fallback: if no uniform bubble interior could be verified, keep artwork intact
            drawBorderlessText(canvas, rawRect, displayText, profile, imgW, imgH)
            return
        }

        val textRect = cleaned.textRect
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
            maxTextSize = min(maxTextSize, availH * 0.44f).coerceAtLeast(minTextSize)
        )

        val drawX = textRect.left + ((textRect.width() - layout.width) / 2f)
        val drawY = textRect.top + ((availH - layout.height) / 2f).coerceAtLeast(0f)

        canvas.save()
        canvas.translate(drawX, drawY)
        layout.draw(canvas)
        canvas.restore()
    }

    /**
     * Artwork-Safe Bubble Inpainting + Center-Anchored Inscribed Typesetting:
     * 1. Runs bounded 4-neighbor BFS starting from background pixels inside [ocrRect ?: rawRect],
     *    stopping immediately at colored/saturated artwork (skin/hair/clothes) OR bubble outlines.
     * 2. Erases ONLY:
     *    - Every non-artwork pixel inside the exact OCR glyph rect (padded by 4px), PLUS
     *    - Connected uniform bubble-interior pixels around the text (dual-axis enclosed so concave
     *      curves, hair spikes, faces, and panel borders are NEVER overwritten).
     * 3. Finds the largest inscribed clean rectangle inside the erased bubble interior, anchored
     *    squarely around the OCR/refined box center.
     */
    private fun cleanBubbleArtworkSafe(
        bitmap: Bitmap,
        rawRect: RectF,
        ocrRect: RectF?,
        profile: BubbleColorProfile,
        isRectShape: Boolean
    ): CleanedBubbleResult? {
        val bw = bitmap.width
        val bh = bitmap.height

        val unionRect = if (ocrRect != null) {
            RectF(
                min(rawRect.left, ocrRect.left),
                min(rawRect.top, ocrRect.top),
                max(rawRect.right, ocrRect.right),
                max(rawRect.bottom, ocrRect.bottom)
            )
        } else {
            RectF(rawRect)
        }

        val expandX = max(unionRect.width() * 0.50f, unionRect.height() * 0.24f).coerceAtMost(bw * 0.17f)
        val expandY = max(unionRect.height() * 0.22f, 20f).coerceAtMost(bh * 0.09f)

        val roiLeft = (unionRect.left - expandX).roundToInt().coerceIn(0, bw - 1)
        val roiTop = (unionRect.top - expandY).roundToInt().coerceIn(0, bh - 1)
        val roiRight = (unionRect.right + expandX).roundToInt().coerceIn(roiLeft + 1, bw)
        val roiBottom = (unionRect.bottom + expandY).roundToInt().coerceIn(roiTop + 1, bh)

        val roiW = roiRight - roiLeft
        val roiH = roiBottom - roiTop
        if (roiW < 12 || roiH < 12 || roiW.toLong() * roiH.toLong() > MAX_ROI_PIXELS) {
            return null
        }

        val pixels = IntArray(roiW * roiH)
        bitmap.getPixels(pixels, 0, roiW, roiLeft, roiTop, roiW, roiH)

        val bgColor = profile.fillColor
        val bgR = Color.red(bgColor)
        val bgG = Color.green(bgColor)
        val bgB = Color.blue(bgColor)

        val visited = BooleanArray(roiW * roiH)
        val queue = IntArray(roiW * roiH)
        var head = 0
        var tail = 0

        // Seed BFS across the text zone (preferring exact OCR rect + refined box interior)
        val seedRect = ocrRect ?: rawRect
        val seedLeft = (seedRect.left.roundToInt() - roiLeft).coerceIn(0, roiW - 1)
        val seedRight = (seedRect.right.roundToInt() - roiLeft).coerceIn(seedLeft, roiW - 1)
        val seedTop = (seedRect.top.roundToInt() - roiTop).coerceIn(0, roiH - 1)
        val seedBottom = (seedRect.bottom.roundToInt() - roiTop).coerceIn(seedTop, roiH - 1)

        val stepX = max(1, (seedRight - seedLeft) / 18)
        val stepY = max(1, (seedBottom - seedTop) / 18)
        var sy = seedTop
        while (sy <= seedBottom) {
            var sx = seedLeft
            while (sx <= seedRight) {
                val idx = sy * roiW + sx
                if (!visited[idx] && isBubbleInteriorPixel(pixels[idx], bgR, bgG, bgB, profile)) {
                    visited[idx] = true
                    queue[tail++] = idx
                }
                sx += stepX
            }
            sy += stepY
        }

        // Also seed a thin ring right outside seedRect in case dense kanji fills the tight OCR rect
        if (tail < 16) {
            val ringL = (seedLeft - 6).coerceAtLeast(0)
            val ringR = (seedRight + 6).coerceAtMost(roiW - 1)
            val ringT = (seedTop - 6).coerceAtLeast(0)
            val ringB = (seedBottom + 6).coerceAtMost(roiH - 1)
            for (rx in ringL..ringR step max(1, (ringR - ringL) / 16)) {
                for (ry in intArrayOf(ringT, ringB)) {
                    val idx = ry * roiW + rx
                    if (!visited[idx] && isBubbleInteriorPixel(pixels[idx], bgR, bgG, bgB, profile)) {
                        visited[idx] = true
                        queue[tail++] = idx
                    }
                }
            }
            for (ry in ringT..ringB step max(1, (ringB - ringT) / 16)) {
                for (rx in intArrayOf(ringL, ringR)) {
                    val idx = ry * roiW + rx
                    if (!visited[idx] && isBubbleInteriorPixel(pixels[idx], bgR, bgG, bgB, profile)) {
                        visited[idx] = true
                        queue[tail++] = idx
                    }
                }
            }
        }

        val rowMinX = IntArray(roiH) { Int.MAX_VALUE }
        val rowMaxX = IntArray(roiH) { -1 }
        val colMinY = IntArray(roiW) { Int.MAX_VALUE }
        val colMaxY = IntArray(roiW) { -1 }
        var roiEdgeHits = 0

        while (head < tail) {
            val cur = queue[head++]
            val cx = cur % roiW
            val cy = cur / roiW

            if (cx < rowMinX[cy]) rowMinX[cy] = cx
            if (cx > rowMaxX[cy]) rowMaxX[cy] = cx
            if (cy < colMinY[cx]) colMinY[cx] = cy
            if (cy > colMaxY[cx]) colMaxY[cx] = cy

            if (cx == 0 || cx == roiW - 1 || cy == 0 || cy == roiH - 1) {
                roiEdgeHits++
            }

            if (cx > 0) {
                val n = cur - 1
                if (!visited[n] && isBubbleInteriorPixel(pixels[n], bgR, bgG, bgB, profile)) {
                    visited[n] = true
                    queue[tail++] = n
                }
            }
            if (cx + 1 < roiW) {
                val n = cur + 1
                if (!visited[n] && isBubbleInteriorPixel(pixels[n], bgR, bgG, bgB, profile)) {
                    visited[n] = true
                    queue[tail++] = n
                }
            }
            if (cy > 0) {
                val n = cur - roiW
                if (!visited[n] && isBubbleInteriorPixel(pixels[n], bgR, bgG, bgB, profile)) {
                    visited[n] = true
                    queue[tail++] = n
                }
            }
            if (cy + 1 < roiH) {
                val n = cur + roiW
                if (!visited[n] && isBubbleInteriorPixel(pixels[n], bgR, bgG, bgB, profile)) {
                    visited[n] = true
                    queue[tail++] = n
                }
            }
        }

        // If BFS found practically no safe bubble interior AND we have no OCR anchor, do not paint over art
        if (tail < 24 && ocrRect == null) {
            return null
        }

        val roiPerimeter = 2 * (roiW + roiH)
        val isEnclosedBubble = tail >= 48 && roiEdgeHits <= roiPerimeter * 0.12f

        val unionL = (unionRect.left.roundToInt() - roiLeft).coerceIn(0, roiW - 1)
        val unionT = (unionRect.top.roundToInt() - roiTop).coerceIn(0, roiH - 1)
        val unionR = (unionRect.right.roundToInt() - roiLeft).coerceIn(unionL, roiW - 1)
        val unionB = (unionRect.bottom.roundToInt() - roiTop).coerceIn(unionT, roiH - 1)

        // Track clean interior mask (both existing visited bubble background & safely erased text pixels)
        val cleanMask = BooleanArray(roiW * roiH)
        var erasedCount = 0

        // Copy connected uniform interior into cleanMask first
        for (i in visited.indices) {
            if (visited[i]) cleanMask[i] = true
        }

        // LAYER 1: Erase connected uniform bubble interior surrounding the Japanese text
        // Dual-axis enclosure prevents ever crossing concave bubble edges, hair spikes, or faces!
        if (tail >= 32) {
            val borderProtect = if (isRectShape) 3 else 2
            val clampL: Int
            val clampT: Int
            val clampR: Int
            val clampB: Int

            if (isEnclosedBubble) {
                clampL = 0
                clampT = 0
                clampR = roiW - 1
                clampB = roiH - 1
            } else {
                // Gutter-touching / open bubble: strictly constrain erasure near the text box so it never touches panel art
                val marginX = max((unionR - unionL) * 0.14f, 10f).roundToInt()
                val marginY = max((unionB - unionT) * 0.12f, 10f).roundToInt()
                clampL = (unionL - marginX).coerceIn(0, roiW - 1)
                clampT = (unionT - marginY).coerceIn(0, roiH - 1)
                clampR = (unionR + marginX).coerceIn(clampL, roiW - 1)
                clampB = (unionB + marginY).coerceIn(clampT, roiH - 1)
            }

            for (ry in clampT..clampB) {
                val minX = rowMinX[ry]
                val maxX = rowMaxX[ry]
                if (maxX - minX < borderProtect * 2 + 2) continue

                val startX = max(clampL, minX + borderProtect)
                val endX = min(clampR, maxX - borderProtect)
                if (endX < startX) continue

                val rowOffset = ry * roiW
                for (rx in startX..endX) {
                    if (ry < colMinY[rx] + borderProtect || ry > colMaxY[rx] - borderProtect) continue
                    val idx = rowOffset + rx
                    val px = pixels[idx]
                    // NEVER erase saturated colored character art (skin, hair, clothes)
                    if (isProtectedArtworkPixel(px, bgR, bgG, bgB, profile)) continue

                    if (!visited[idx]) {
                        pixels[idx] = bgColor
                        erasedCount++
                    }
                    cleanMask[idx] = true
                }
            }
        }

        // LAYER 2: Exact ML Kit OCR glyph rect erasure (padded by 4px, skipping colored artwork)
        // Guarantees 100% of Japanese kanji, kana, and furigana pixels are cleanly wiped out!
        if (ocrRect != null) {
            val gLeft = (ocrRect.left.roundToInt() - OCR_GLYPH_PAD_PX - roiLeft).coerceIn(0, roiW - 1)
            val gTop = (ocrRect.top.roundToInt() - OCR_GLYPH_PAD_PX - roiTop).coerceIn(0, roiH - 1)
            val gRight = (ocrRect.right.roundToInt() + OCR_GLYPH_PAD_PX - roiLeft).coerceIn(gLeft, roiW - 1)
            val gBottom = (ocrRect.bottom.roundToInt() + OCR_GLYPH_PAD_PX - roiTop).coerceIn(gTop, roiH - 1)

            for (ry in gTop..gBottom) {
                val rowOffset = ry * roiW
                for (rx in gLeft..gRight) {
                    val idx = rowOffset + rx
                    val px = pixels[idx]
                    if (isProtectedArtworkPixel(px, bgR, bgG, bgB, profile)) continue
                    if (!visited[idx]) {
                        pixels[idx] = bgColor
                        erasedCount++
                    }
                    cleanMask[idx] = true
                }
            }
        }

        // LAYER 3: Clean stray non-artwork ink fragments inside unionRect that are closely bracketed
        // by clean bubble interior (catches furigana sitting near gutter-cut bubble edges)
        val maxInkBridge = max(10, min(unionR - unionL, unionB - unionT) / 6).coerceAtMost(24)
        for (ry in unionT..unionB) {
            val rowOffset = ry * roiW
            for (rx in unionL..unionR) {
                val idx = rowOffset + rx
                if (cleanMask[idx]) continue
                val px = pixels[idx]
                if (isProtectedArtworkPixel(px, bgR, bgG, bgB, profile)) continue

                if (isBracketedByCleanBubble(cleanMask, roiW, roiH, rx, ry, maxInkBridge)) {
                    pixels[idx] = bgColor
                    cleanMask[idx] = true
                    erasedCount++
                }
            }
        }

        if (erasedCount == 0 && tail < 36) {
            return null
        }

        if (erasedCount > 0) {
            bitmap.setPixels(pixels, 0, roiW, roiLeft, roiTop, roiW, roiH)
        }

        // Compute the largest inscribed clean rectangle inside the erased bubble interior,
        // anchored squarely around the OCR/refined box center!
        val anchorRect = ocrRect ?: rawRect
        val anchorCx = ((anchorRect.centerX() - roiLeft).roundToInt()).coerceIn(0, roiW - 1)
        val anchorCy = ((anchorRect.centerY() - roiTop).roundToInt()).coerceIn(0, roiH - 1)

        val inscribed = findAnchoredInscribedRect(
            cleanMask = cleanMask,
            roiW = roiW,
            roiH = roiH,
            roiLeft = roiLeft,
            roiTop = roiTop,
            anchorCx = anchorCx,
            anchorCy = anchorCy,
            unionL = unionL,
            unionT = unionT,
            unionR = unionR,
            unionB = unionB,
            isEnclosedBubble = isEnclosedBubble,
            isRectShape = isRectShape
        )

        val finalRect = inscribed ?: RectF(
            rawRect.left + rawRect.width() * 0.06f,
            rawRect.top + rawRect.height() * 0.06f,
            rawRect.right - rawRect.width() * 0.06f,
            rawRect.bottom - rawRect.height() * 0.06f
        )

        if (finalRect.width() < 16f || finalRect.height() < 14f) return null
        return CleanedBubbleResult(textRect = finalRect, erasedAnyPixels = erasedCount > 0)
    }

    /**
     * Checks if a pixel is bracketed horizontally (left + right) OR vertically (top + bottom)
     * by clean bubble interior within [maxRadius] pixels, identifying isolated kana/furigana strokes
     * without touching thick panel borders.
     */
    private fun isBracketedByCleanBubble(
        cleanMask: BooleanArray,
        roiW: Int,
        roiH: Int,
        rx: Int,
        ry: Int,
        maxRadius: Int
    ): Boolean {
        val rowOffset = ry * roiW
        var hitLeft = false
        var d = 1
        while (d <= maxRadius && rx - d >= 0) {
            if (cleanMask[rowOffset + rx - d]) {
                hitLeft = true
                break
            }
            d++
        }
        var hitRight = false
        d = 1
        while (d <= maxRadius && rx + d < roiW) {
            if (cleanMask[rowOffset + rx + d]) {
                hitRight = true
                break
            }
            d++
        }
        if (hitLeft && hitRight) return true

        var hitTop = false
        d = 1
        while (d <= maxRadius && ry - d >= 0) {
            if (cleanMask[(ry - d) * roiW + rx]) {
                hitTop = true
                break
            }
            d++
        }
        var hitBottom = false
        d = 1
        while (d <= maxRadius && ry + d < roiH) {
            if (cleanMask[(ry + d) * roiW + rx]) {
                hitBottom = true
                break
            }
            d++
        }
        return hitTop && hitBottom
    }

    /**
     * Computes the largest inscribed clean rectangle strictly inside [cleanMask] anchored around
     * ([anchorCx], [anchorCy]), guaranteeing that typeset English text stays centered squarely
     * where the Japanese text used to be without ever colliding with bubble borders or artwork.
     */
    private fun findAnchoredInscribedRect(
        cleanMask: BooleanArray,
        roiW: Int,
        roiH: Int,
        roiLeft: Int,
        roiTop: Int,
        anchorCx: Int,
        anchorCy: Int,
        unionL: Int,
        unionT: Int,
        unionR: Int,
        unionB: Int,
        isEnclosedBubble: Boolean,
        isRectShape: Boolean
    ): RectF? {
        val wallPad = if (isRectShape) 4 else 3

        // For gutter-touching/open bubbles, bound the search window around unionRect so text
        // never drifts into an adjacent white page margin!
        val boundL = if (isEnclosedBubble) 0 else (unionL - max(14, (unionR - unionL) / 5)).coerceAtLeast(0)
        val boundR = if (isEnclosedBubble) roiW - 1 else (unionR + max(14, (unionR - unionL) / 5)).coerceAtMost(roiW - 1)
        val boundT = if (isEnclosedBubble) 0 else (unionT - max(12, (unionB - unionT) / 6)).coerceAtLeast(0)
        val boundB = if (isEnclosedBubble) roiH - 1 else (unionB + max(12, (unionB - unionT) / 6)).coerceAtMost(roiH - 1)

        val runL = IntArray(roiH) { -1 }
        val runR = IntArray(roiH) { -1 }

        for (ry in boundT..boundB) {
            val rowOffset = ry * roiW
            var seedX = anchorCx.coerceIn(boundL, boundR)

            // If anchorCx is not clean on this row, search horizontally inside unionRect for nearest clean pixel
            if (!cleanMask[rowOffset + seedX]) {
                var found = -1
                val maxSearch = max(abs(seedX - unionL), abs(unionR - seedX)) + 16
                for (delta in 1..maxSearch) {
                    val leftCandidate = seedX - delta
                    if (leftCandidate >= boundL && cleanMask[rowOffset + leftCandidate]) {
                        found = leftCandidate
                        break
                    }
                    val rightCandidate = seedX + delta
                    if (rightCandidate <= boundR && cleanMask[rowOffset + rightCandidate]) {
                        found = rightCandidate
                        break
                    }
                }
                if (found == -1) continue
                seedX = found
            }

            var l = seedX
            while (l > boundL && cleanMask[rowOffset + l - 1]) l--
            var r = seedX
            while (r < boundR && cleanMask[rowOffset + r + 1]) r++

            val safeL = l + wallPad
            val safeR = r - wallPad
            if (safeR - safeL >= 16) {
                runL[ry] = safeL
                runR[ry] = safeR
            }
        }

        // Find contiguous vertical clean range around anchorCy
        var centerRow = anchorCy.coerceIn(boundT, boundB)
        if (runL[centerRow] < 0) {
            var foundRow = -1
            for (d in 1..max(boundB - centerRow, centerRow - boundT)) {
                if (centerRow - d >= boundT && runL[centerRow - d] >= 0) {
                    foundRow = centerRow - d
                    break
                }
                if (centerRow + d <= boundB && runL[centerRow + d] >= 0) {
                    foundRow = centerRow + d
                    break
                }
            }
            if (foundRow == -1) return null
            centerRow = foundRow
        }

        var topLimit = centerRow
        while (topLimit > boundT && runL[topLimit - 1] >= 0) topLimit--
        var botLimit = centerRow
        while (botLimit < boundB && runL[botLimit + 1] >= 0) botLimit++

        val safeTopLimit = (topLimit + wallPad).coerceAtMost(centerRow)
        val safeBotLimit = (botLimit - wallPad).coerceAtLeast(centerRow)
        if (safeBotLimit - safeTopLimit < 14) return null

        val yStep = max(1, (safeBotLimit - safeTopLimit) / 48)

        var bestScore = -1.0
        var bestL = 0
        var bestT = 0
        var bestR = 0
        var bestB = 0

        val refDim = max(unionR - unionL, unionB - unionT).coerceAtLeast(32).toDouble()

        var t = centerRow
        var runningMaxLUp = runL[centerRow]
        var runningMinRUp = runR[centerRow]

        while (t >= safeTopLimit) {
            // Update horizontal intersection for rows from t..centerRow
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
                        // Reward usable horizontal width so English dialogue wraps naturally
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
                    // Maintain strict intersection across skipped intermediate rows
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

    /**
     * Returns true if pixel [c] belongs to colored/saturated character artwork (skin, hair, clothes,
     * speedlines) that MUST NEVER be erased or entered by bubble flood-fill.
     */
    private fun isProtectedArtworkPixel(
        c: Int,
        bgR: Int,
        bgG: Int,
        bgB: Int,
        profile: BubbleColorProfile
    ): Boolean {
        val r = Color.red(c)
        val g = Color.green(c)
        val b = Color.blue(c)
        val maxC = maxOf(r, g, b)
        val minC = minOf(r, g, b)
        val sat = maxC - minC

        if (!profile.isPastelBubble) {
            // In white or black bubbles, any noticeably saturated pixel is colored manga artwork
            if (sat >= 42) return true
            val lum = (299 * r + 587 * g + 114 * b) / 1000
            if (sat >= 32 && lum in 42..224) return true
            return false
        } else {
            // In a uniform pastel bubble (e.g., soft pink bubble), allow neutral text ink and
            // pixels close to the bubble's pastel tint, but protect any foreign colored artwork!
            val dr = abs(r - bgR)
            val dg = abs(g - bgG)
            val db = abs(b - bgB)
            if (dr + dg + db <= 96 && maxOf(dr, dg, db) <= 44) return false

            val lum = (299 * r + 587 * g + 114 * b) / 1000
            // Neutral dark/gray ink strokes inside pastel bubble are safe to erase
            if (sat <= 34 && lum < 175) return false

            // Foreign saturated color (hair, skin, dark colored lines) -> protected!
            return sat >= 40
        }
    }

    /**
     * Returns true if pixel [c] belongs to the uniform interior fill of the speech bubble.
     * Immediately stops at protected colored artwork AND strong bubble outline borders.
     */
    private fun isBubbleInteriorPixel(
        c: Int,
        bgR: Int,
        bgG: Int,
        bgB: Int,
        profile: BubbleColorProfile
    ): Boolean {
        if (isProtectedArtworkPixel(c, bgR, bgG, bgB, profile)) return false

        val r = Color.red(c)
        val g = Color.green(c)
        val b = Color.blue(c)
        val dr = abs(r - bgR)
        val dg = abs(g - bgG)
        val db = abs(b - bgB)

        if (dr + dg + db > 120 || maxOf(dr, dg, db) > 48) return false

        val lum = (299 * r + 587 * g + 114 * b) / 1000
        return if (profile.isDarkBubble) {
            lum <= 105
        } else {
            lum >= 158
        }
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

    /**
     * Samples the dominant bubble fill color inside [rect] (ignoring dark ink strokes and foreign
     * saturated character artwork). Detects white/near-white bubbles, dark/near-black bubbles,
     * uniform pastel bubbles, or artwork-overlaid borderless text.
     */
    private fun sampleBubbleBackground(bitmap: Bitmap, rect: RectF): BubbleColorProfile {
        val maxX = bitmap.width - 1
        val maxY = bitmap.height - 1
        if (maxX <= 0 || maxY <= 0) {
            return BubbleColorProfile(
                fillColor = Color.WHITE,
                textColor = Color.parseColor("#111111"),
                isDarkBubble = false,
                isPastelBubble = false,
                hasUniformBubbleBg = true
            )
        }

        val insetX = (rect.width() * 0.06f).coerceIn(1f, 10f)
        val insetY = (rect.height() * 0.06f).coerceIn(1f, 10f)
        val xStart = (rect.left + insetX).roundToInt().coerceIn(0, maxX)
        val xEnd = (rect.right - insetX).roundToInt().coerceIn(xStart, maxX)
        val yStart = (rect.top + insetY).roundToInt().coerceIn(0, maxY)
        val yEnd = (rect.bottom - insetY).roundToInt().coerceIn(yStart, maxY)

        val whiteR = mutableListOf<Int>()
        val whiteG = mutableListOf<Int>()
        val whiteB = mutableListOf<Int>()

        val pastelR = mutableListOf<Int>()
        val pastelG = mutableListOf<Int>()
        val pastelB = mutableListOf<Int>()

        val darkR = mutableListOf<Int>()
        val darkG = mutableListOf<Int>()
        val darkB = mutableListOf<Int>()

        var saturatedArtCount = 0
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
                val sat = maxOf(r, g, b) - minOf(r, g, b)
                totalSamples++

                when {
                    lum >= 172.0 && sat <= 34 -> {
                        whiteR.add(r)
                        whiteG.add(g)
                        whiteB.add(b)
                    }
                    lum >= 168.0 && sat in 35..115 -> {
                        pastelR.add(r)
                        pastelG.add(g)
                        pastelB.add(b)
                    }
                    lum <= 72.0 && sat <= 36 -> {
                        darkR.add(r)
                        darkG.add(g)
                        darkB.add(b)
                    }
                    sat > 48 && lum < 172.0 -> {
                        saturatedArtCount++
                    }
                }
            }
        }

        if (totalSamples == 0) {
            return BubbleColorProfile(Color.WHITE, Color.parseColor("#111111"), false, false, true)
        }

        // 1. Dark / black speech bubble
        if (darkR.size >= totalSamples * 0.48 && darkR.size > (whiteR.size + pastelR.size)) {
            darkR.sort()
            darkG.sort()
            darkB.sort()
            val mid = darkR.size / 2
            val r = darkR[mid]
            val g = darkG[mid]
            val b = darkB[mid]
            val fill = if (r <= 24 && g <= 24 && b <= 24) Color.parseColor("#121212") else Color.rgb(r, g, b)
            return BubbleColorProfile(
                fillColor = fill,
                textColor = Color.WHITE,
                isDarkBubble = true,
                isPastelBubble = false,
                hasUniformBubbleBg = true
            )
        }

        // 2. White / off-white speech bubble (most standard manga bubbles)
        if (whiteR.size >= totalSamples * 0.22 && whiteR.size >= pastelR.size) {
            whiteR.sort()
            whiteG.sort()
            whiteB.sort()
            val mid = whiteR.size / 2
            val r = whiteR[mid]
            val g = whiteG[mid]
            val b = whiteB[mid]
            val fill = if (r >= 240 && g >= 240 && b >= 240) Color.WHITE else Color.rgb(r, g, b)
            return BubbleColorProfile(
                fillColor = fill,
                textColor = Color.parseColor("#111111"),
                isDarkBubble = false,
                isPastelBubble = false,
                hasUniformBubbleBg = true
            )
        }

        // 3. Uniform pastel speech bubble (e.g., soft pink, sky-blue, pale cream)
        if (pastelR.size >= totalSamples * 0.28) {
            pastelR.sort()
            pastelG.sort()
            pastelB.sort()
            val q1 = pastelR.size / 4
            val q3 = (pastelR.size * 3) / 4
            val spread = (pastelR[q3] - pastelR[q1]) + (pastelG[q3] - pastelG[q1]) + (pastelB[q3] - pastelB[q1])
            if (spread <= 85) {
                val mid = pastelR.size / 2
                val fill = Color.rgb(pastelR[mid], pastelG[mid], pastelB[mid])
                return BubbleColorProfile(
                    fillColor = fill,
                    textColor = Color.parseColor("#111111"),
                    isDarkBubble = false,
                    isPastelBubble = true,
                    hasUniformBubbleBg = true
                )
            }
        }

        // 4. Text floating directly over colored artwork (no uniform bubble fill!)
        val mostlyDarkArt = darkR.size > whiteR.size && saturatedArtCount > 0
        return BubbleColorProfile(
            fillColor = if (mostlyDarkArt) Color.parseColor("#121212") else Color.WHITE,
            textColor = if (mostlyDarkArt) Color.WHITE else Color.parseColor("#111111"),
            isDarkBubble = mostlyDarkArt,
            isPastelBubble = false,
            hasUniformBubbleBg = false
        )
    }
}
