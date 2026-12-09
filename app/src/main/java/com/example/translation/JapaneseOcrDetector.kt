package com.example.translation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Grouped Japanese text block detected on-device by ML Kit, normalized to a 0..1000 coordinate scale.
 */
data class OcrBlock(
    val id: Int,
    val ymin: Int,
    val xmin: Int,
    val ymax: Int,
    val xmax: Int,
    val rawText: String
) {
    fun toBox2dList(): List<Int> = listOf(ymin, xmin, ymax, xmax)
}

/**
 * On-device ML Kit Japanese OCR detector tailored for manga pages:
 * 1. Runs ML Kit Japanese TextRecognizer to obtain exact pixel boxes for every text line/column/furigana.
 * 2. Merges nearby vertical Japanese columns that belong to the SAME speech bubble or narration box
 *    only when the gap between them is uniform bubble interior (never across black panel borders
 *    or saturated colored artwork).
 * 3. Returns cleanly grouped, reading-order-sorted OcrBlock entries normalized to 0..1000.
 */
class JapaneseOcrDetector {

    companion object {
        private const val MAX_OCR_DIM = 2000
    }

    private val recognizer: TextRecognizer by lazy {
        TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    }

    private data class RawLineBox(
        val rect: Rect,
        val text: String,
        val isDarkInterior: Boolean
    )

    suspend fun detectBlocks(imageFile: File): List<OcrBlock> = withContext(Dispatchers.IO) {
        if (!imageFile.exists() || imageFile.length() == 0L) return@withContext emptyList()

        val bitmap = try {
            decodeOcrBitmap(imageFile)
        } catch (_: OutOfMemoryError) {
            return@withContext emptyList()
        } catch (_: Exception) {
            return@withContext emptyList()
        } ?: return@withContext emptyList()

        try {
            val ocrResult = runMlKitRecognition(bitmap)
            val imgW = bitmap.width
            val imgH = bitmap.height
            if (imgW <= 0 || imgH <= 0) return@withContext emptyList()

            val rawLines = extractRawLineBoxes(ocrResult, bitmap, imgW, imgH)
            if (rawLines.isEmpty()) return@withContext emptyList()

            val grouped = mergeSameBubbleLines(rawLines, bitmap, imgW, imgH)
            normalizeAndSortBlocks(grouped, imgW, imgH)
        } catch (_: Exception) {
            // Gracefully degrade to pure Gemini Vision if OCR encounters an unexpected runtime error
            emptyList()
        } finally {
            bitmap.recycle()
        }
    }

    private suspend fun runMlKitRecognition(bitmap: Bitmap): Text =
        suspendCancellableCoroutine { cont ->
            val inputImage = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(inputImage)
                .addOnSuccessListener { result ->
                    if (cont.isActive) cont.resume(result)
                }
                .addOnFailureListener { error ->
                    if (cont.isActive) cont.resumeWithException(error)
                }
        }

    private fun extractRawLineBoxes(
        result: Text,
        bitmap: Bitmap,
        imgW: Int,
        imgH: Int
    ): List<RawLineBox> {
        val out = mutableListOf<RawLineBox>()
        for (block in result.textBlocks) {
            val lines = block.lines
            if (lines.isNotEmpty()) {
                for (line in lines) {
                    val clean = line.text.trim()
                    val box = line.boundingBox ?: continue
                    if (clean.isEmpty()) continue
                    val clamped = clampRect(box, imgW, imgH)
                    if (clamped.width() < 3 || clamped.height() < 3) continue
                    if (clamped.width() < 7 && clamped.height() < 7) continue
                    out.add(
                        RawLineBox(
                            rect = clamped,
                            text = clean,
                            isDarkInterior = isRegionDarkBubble(bitmap, clamped)
                        )
                    )
                }
            } else {
                val clean = block.text.trim()
                val box = block.boundingBox ?: continue
                if (clean.isEmpty()) continue
                val clamped = clampRect(box, imgW, imgH)
                if (clamped.width() < 6 || clamped.height() < 6) continue
                out.add(
                    RawLineBox(
                        rect = clamped,
                        text = clean,
                        isDarkInterior = isRegionDarkBubble(bitmap, clamped)
                    )
                )
            }
        }
        return out
    }

    /**
     * Groups vertical Japanese text columns and furigana inside the same speech bubble or narration box
     * using proximity + pixel verification across the gap between boxes.
     */
    private fun mergeSameBubbleLines(
        lines: List<RawLineBox>,
        bitmap: Bitmap,
        imgW: Int,
        imgH: Int
    ): List<Pair<Rect, String>> {
        val n = lines.size
        val parent = IntArray(n) { it }

        fun find(x: Int): Int {
            var cur = x
            while (parent[cur] != cur) {
                parent[cur] = parent[parent[cur]]
                cur = parent[cur]
            }
            return cur
        }

        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[rb] = ra
        }

        val minImgDim = min(imgW, imgH)
        val maxGroupW = (imgW * 0.46f).roundToInt().coerceAtLeast(180)
        val maxGroupH = (imgH * 0.42f).roundToInt().coerceAtLeast(220)

        for (i in 0 until n) {
            val a = lines[i]
            for (j in (i + 1) until n) {
                val b = lines[j]
                if (find(i) == find(j)) continue
                // Never merge a dark bubble with a light bubble
                if (a.isDarkInterior != b.isDarkInterior) continue

                if (!areLinesCloseEnough(a.rect, b.rect, minImgDim)) continue

                // Guard against runaway cross-panel union boxes
                val unionLeft = min(a.rect.left, b.rect.left)
                val unionTop = min(a.rect.top, b.rect.top)
                val unionRight = max(a.rect.right, b.rect.right)
                val unionBottom = max(a.rect.bottom, b.rect.bottom)
                if ((unionRight - unionLeft) > maxGroupW && (unionBottom - unionTop) > maxGroupH) {
                    continue
                }

                if (isGapUniformBubbleInterior(bitmap, a.rect, b.rect, a.isDarkInterior)) {
                    union(i, j)
                }
            }
        }

        val clusters = linkedMapOf<Int, MutableList<RawLineBox>>()
        for (i in 0 until n) {
            clusters.getOrPut(find(i)) { mutableListOf() }.add(lines[i])
        }

        return clusters.values.map { members ->
            // Order vertical manga columns right-to-left (and top-to-bottom within similar X)
            val ordered = members.sortedWith(
                compareByDescending<RawLineBox> { it.rect.centerX() / 24 }
                    .thenBy { it.rect.top }
            )
            var minL = Int.MAX_VALUE
            var minT = Int.MAX_VALUE
            var maxR = Int.MIN_VALUE
            var maxB = Int.MIN_VALUE
            for (m in ordered) {
                if (m.rect.left < minL) minL = m.rect.left
                if (m.rect.top < minT) minT = m.rect.top
                if (m.rect.right > maxR) maxR = m.rect.right
                if (m.rect.bottom > maxB) maxB = m.rect.bottom
            }
            val mergedText = ordered.joinToString(separator = " ") { it.text }
                .replace(Regex("\\s+"), " ")
                .trim()
            Rect(minL, minT, maxR, maxB) to mergedText
        }
    }

    private fun areLinesCloseEnough(a: Rect, b: Rect, minImgDim: Int): Boolean {
        val dx = max(0, max(a.left, b.left) - min(a.right, b.right))
        val dy = max(0, max(a.top, b.top) - min(a.bottom, b.bottom))

        val charThicknessA = min(a.width(), a.height())
        val charThicknessB = min(b.width(), b.height())
        val baseChar = maxOf(
            charThicknessA,
            charThicknessB,
            (minImgDim * 0.015f).roundToInt()
        ).coerceIn(12, 68)

        val overlapY = min(a.bottom, b.bottom) - max(a.top, b.top)
        val overlapX = min(a.right, b.right) - max(a.left, b.left)

        // Adjacent vertical columns (Japanese manga dialogue + furigana)
        val adjacentColumns = (overlapY > -baseChar * 0.7f) && (dx <= (baseChar * 1.95f).roundToInt())
        // Stacked lines in the same bubble / caption box
        val stackedLines = (overlapX > -baseChar * 0.6f) && (dy <= (baseChar * 1.35f).roundToInt())

        return adjacentColumns || stackedLines
    }

    /**
     * Checks pixel strips across the gap between [a] and [b] to confirm the space is uniform
     * speech-bubble interior (white/pastel or dark) and does NOT cross a black panel border,
     * bubble outline wall, or saturated colored artwork.
     */
    private fun isGapUniformBubbleInterior(
        bitmap: Bitmap,
        a: Rect,
        b: Rect,
        isDarkBubble: Boolean
    ): Boolean {
        val bw = bitmap.width
        val bh = bitmap.height

        val dx = max(0, max(a.left, b.left) - min(a.right, b.right))
        val dy = max(0, max(a.top, b.top) - min(a.bottom, b.bottom))

        // Overlapping or directly touching boxes inside the same bubble
        if (dx <= 2 && dy <= 2) return true

        val horizontalBridge = dx >= dy
        if (horizontalBridge) {
            val x1 = min(a.right, b.right).coerceIn(0, bw - 1)
            val x2 = max(a.left, b.left).coerceIn(x1, bw - 1)
            if (x2 - x1 <= 2) return true

            val sharedTop = max(a.top, b.top)
            val sharedBottom = min(a.bottom, b.bottom)
            val yMin = if (sharedBottom > sharedTop) sharedTop else min(a.centerY(), b.centerY())
            val yMax = if (sharedBottom > sharedTop) sharedBottom else max(a.centerY(), b.centerY())

            val ys = intArrayOf(
                ((yMin * 3 + yMax) / 4).coerceIn(0, bh - 1),
                ((yMin + yMax) / 2).coerceIn(0, bh - 1),
                ((yMin + yMax * 3) / 4).coerceIn(0, bh - 1)
            )

            // At least 2 of 3 scanlines must traverse clean uniform bubble interior without hitting a border/art
            var cleanLines = 0
            for (y in ys) {
                if (isHorizontalSpanCleanBubble(bitmap, x1, x2, y, isDarkBubble)) {
                    cleanLines++
                }
            }
            return cleanLines >= 2
        } else {
            val y1 = min(a.bottom, b.bottom).coerceIn(0, bh - 1)
            val y2 = max(a.top, b.top).coerceIn(y1, bh - 1)
            if (y2 - y1 <= 2) return true

            val sharedLeft = max(a.left, b.left)
            val sharedRight = min(a.right, b.right)
            val xMin = if (sharedRight > sharedLeft) sharedLeft else min(a.centerX(), b.centerX())
            val xMax = if (sharedRight > sharedLeft) sharedRight else max(a.centerX(), b.centerX())

            val xs = intArrayOf(
                ((xMin * 3 + xMax) / 4).coerceIn(0, bw - 1),
                ((xMin + xMax) / 2).coerceIn(0, bw - 1),
                ((xMin + xMax * 3) / 4).coerceIn(0, bw - 1)
            )

            var cleanLines = 0
            for (x in xs) {
                if (isVerticalSpanCleanBubble(bitmap, x, y1, y2, isDarkBubble)) {
                    cleanLines++
                }
            }
            return cleanLines >= 2
        }
    }

    private fun isHorizontalSpanCleanBubble(
        bitmap: Bitmap,
        x1: Int,
        x2: Int,
        y: Int,
        isDarkBubble: Boolean
    ): Boolean {
        var total = 0
        var interior = 0
        var saturatedArt = 0
        var wallRun = 0
        var maxWallRun = 0

        val step = max(1, (x2 - x1) / 28)
        var x = x1
        while (x <= x2) {
            val p = bitmap.getPixel(x, y)
            val r = Color.red(p)
            val g = Color.green(p)
            val b = Color.blue(p)
            val lum = 0.299 * r + 0.587 * g + 0.114 * b
            val sat = maxOf(r, g, b) - minOf(r, g, b)

            total++
            // Strict neutral-chroma check: pale skin tones always have higher chroma or lower channels
            val isInteriorPx = if (isDarkBubble) {
                r <= 28 && g <= 28 && b <= 28 && sat <= 10
            } else {
                r >= 242 && g >= 242 && b >= 242 && sat <= 10
            }
            val isArt = !isInteriorPx && sat > 14 && lum in 40.0..248.0
            val isWallPx = if (isDarkBubble) lum >= 165.0 else lum <= 95.0

            if (isArt) saturatedArt++
            if (isInteriorPx) interior++
            if (isWallPx) {
                wallRun++
                if (wallRun > maxWallRun) maxWallRun = wallRun
            } else {
                wallRun = 0
            }
            x += step
        }

        if (total == 0) return true
        // Reject if we crossed a solid border wall, pale skin, or colored artwork strip
        if (saturatedArt > total * 0.18f) return false
        if (maxWallRun >= 3 && interior < total * 0.78f) return false
        return interior >= total * 0.68f
    }

    private fun isVerticalSpanCleanBubble(
        bitmap: Bitmap,
        x: Int,
        y1: Int,
        y2: Int,
        isDarkBubble: Boolean
    ): Boolean {
        var total = 0
        var interior = 0
        var saturatedArt = 0
        var wallRun = 0
        var maxWallRun = 0

        val step = max(1, (y2 - y1) / 28)
        var y = y1
        while (y <= y2) {
            val p = bitmap.getPixel(x, y)
            val r = Color.red(p)
            val g = Color.green(p)
            val b = Color.blue(p)
            val lum = 0.299 * r + 0.587 * g + 0.114 * b
            val sat = maxOf(r, g, b) - minOf(r, g, b)

            total++
            val isInteriorPx = if (isDarkBubble) {
                r <= 28 && g <= 28 && b <= 28 && sat <= 10
            } else {
                r >= 242 && g >= 242 && b >= 242 && sat <= 10
            }
            val isArt = !isInteriorPx && sat > 14 && lum in 40.0..248.0
            val isWallPx = if (isDarkBubble) lum >= 165.0 else lum <= 95.0

            if (isArt) saturatedArt++
            if (isInteriorPx) interior++
            if (isWallPx) {
                wallRun++
                if (wallRun > maxWallRun) maxWallRun = wallRun
            } else {
                wallRun = 0
            }
            y += step
        }

        if (total == 0) return true
        if (saturatedArt > total * 0.18f) return false
        if (maxWallRun >= 3 && interior < total * 0.78f) return false
        return interior >= total * 0.68f
    }

    private fun isRegionDarkBubble(bitmap: Bitmap, rect: Rect): Boolean {
        val bw = bitmap.width - 1
        val bh = bitmap.height - 1
        if (bw <= 0 || bh <= 0) return false

        var light = 0
        var dark = 0
        val steps = 6
        for (iy in 0..steps) {
            val y = (rect.top + (rect.height() * iy) / steps).coerceIn(0, bh)
            for (ix in 0..steps) {
                val x = (rect.left + (rect.width() * ix) / steps).coerceIn(0, bw)
                val p = bitmap.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                val sat = maxOf(r, g, b) - minOf(r, g, b)
                if (r >= 230 && g >= 230 && b >= 230 && sat <= 14) {
                    light++
                } else if (r <= 34 && g <= 34 && b <= 34 && sat <= 14) {
                    dark++
                }
            }
        }
        return dark > light && dark >= (steps + 1) * (steps + 1) * 0.45
    }

    private fun normalizeAndSortBlocks(
        grouped: List<Pair<Rect, String>>,
        imgW: Int,
        imgH: Int
    ): List<OcrBlock> {
        val sorted = grouped.sortedWith(
            compareBy<Pair<Rect, String>> { (it.first.top * 8) / imgH.coerceAtLeast(1) }
                .thenByDescending { it.first.centerX() }
        )

        return sorted.mapIndexed { idx, (rect, text) ->
            val ymin = ((rect.top.toFloat() / imgH) * 1000f).roundToInt().coerceIn(0, 1000)
            val xmin = ((rect.left.toFloat() / imgW) * 1000f).roundToInt().coerceIn(0, 1000)
            val ymax = ((rect.bottom.toFloat() / imgH) * 1000f).roundToInt().coerceIn(0, 1000)
            val xmax = ((rect.right.toFloat() / imgW) * 1000f).roundToInt().coerceIn(0, 1000)

            OcrBlock(
                id = idx + 1,
                ymin = min(ymin, ymax),
                xmin = min(xmin, xmax),
                ymax = max(ymin, ymax),
                xmax = max(xmin, xmax),
                rawText = text
            )
        }.filter { it.ymax - it.ymin >= 5 && it.xmax - it.xmin >= 5 }
    }

    private fun clampRect(rect: Rect, imgW: Int, imgH: Int): Rect {
        val l = rect.left.coerceIn(0, (imgW - 1).coerceAtLeast(0))
        val t = rect.top.coerceIn(0, (imgH - 1).coerceAtLeast(0))
        val r = rect.right.coerceIn(l, imgW)
        val b = rect.bottom.coerceIn(t, imgH)
        return Rect(l, t, r, b)
    }

    private fun decodeOcrBitmap(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val rawW = bounds.outWidth.coerceAtLeast(1)
        val rawH = bounds.outHeight.coerceAtLeast(1)

        var sampleSize = 1
        while (max(rawW / sampleSize, rawH / sampleSize) > MAX_OCR_DIM * 2) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null
        val maxSide = max(decoded.width, decoded.height)
        return if (maxSide > MAX_OCR_DIM) {
            try {
                val scale = MAX_OCR_DIM.toFloat() / maxSide.toFloat()
                val targetW = (decoded.width * scale).roundToInt().coerceAtLeast(1)
                val targetH = (decoded.height * scale).roundToInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
                if (scaled !== decoded) decoded.recycle()
                scaled
            } catch (t: Throwable) {
                if (!decoded.isRecycled) decoded.recycle()
                throw t
            }
        } else {
            decoded
        }
    }
}
