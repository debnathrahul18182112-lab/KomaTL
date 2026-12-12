package com.example.translation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * On-device ML Kit Latin OCR block representing a single English speech bubble / caption box,
 * normalized to 0..1000 `[ymin, xmin, ymax, xmax]`.
 */
data class EnglishOcrBlock(
    val id: Int,
    val ymin: Int,
    val xmin: Int,
    val ymax: Int,
    val xmax: Int,
    val text: String
) {
    fun toBox2dList(): List<Int> = listOf(ymin, xmin, ymax, xmax)
}

/**
 * On-device ML Kit Latin OCR detector tailored for English manga pages.
 * Groups nearby horizontal English lines inside the same speech bubble (with pixel-verified
 * panel-border guards), repairs hyphenated line breaks, and filters stray bottom-margin page numbers.
 */
class EnglishOcrDetector {

    companion object {
        private const val MAX_OCR_DIM = 1800
        private val PAGE_NUMBER_REGEX = Regex("^[\\p{Punct}\\s]*\\d{1,4}[\\p{Punct}\\s]*$")
        private val WATERMARK_DOMAIN_REGEX = Regex(
            "(?i).*(mangadex|mangaplus|viz\\.com|scanlation|scans?\\.(com|net|org)|http|www\\.).*"
        )
    }

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    suspend fun detectBlocks(imageFile: File): List<EnglishOcrBlock> = withContext(Dispatchers.IO) {
        if (!imageFile.exists() || imageFile.length() == 0L) return@withContext emptyList()

        val bitmap = decodeForOcr(imageFile) ?: return@withContext emptyList()
        val imgW = bitmap.width.coerceAtLeast(1)
        val imgH = bitmap.height.coerceAtLeast(1)

        try {
            val inputImage = InputImage.fromBitmap(bitmap, 0)
            val result = awaitRecognize(inputImage) ?: return@withContext emptyList()
            buildEnglishBubbles(result, bitmap, imgW, imgH)
        } catch (_: Exception) {
            emptyList()
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    private suspend fun awaitRecognize(inputImage: InputImage): Text? =
        suspendCancellableCoroutine { cont ->
            recognizer.process(inputImage)
                .addOnSuccessListener { text ->
                    if (cont.isActive) cont.resume(text)
                }
                .addOnFailureListener {
                    if (cont.isActive) cont.resume(null)
                }
        }

    private data class RawLine(
        val rect: Rect,
        val text: String
    )

    private class LineCluster(first: RawLine) {
        val lines = mutableListOf(first)
        var left = first.rect.left
        var top = first.rect.top
        var right = first.rect.right
        var bottom = first.rect.bottom

        fun add(line: RawLine) {
            lines.add(line)
            left = min(left, line.rect.left)
            top = min(top, line.rect.top)
            right = max(right, line.rect.right)
            bottom = max(bottom, line.rect.bottom)
        }

        fun mergeFrom(other: LineCluster) {
            lines.addAll(other.lines)
            left = min(left, other.left)
            top = min(top, other.top)
            right = max(right, other.right)
            bottom = max(bottom, other.bottom)
        }

        fun avgLineHeight(): Float {
            if (lines.isEmpty()) return 16f
            var sum = 0
            for (l in lines) sum += l.rect.height().coerceAtLeast(1)
            return sum.toFloat() / lines.size.toFloat()
        }
    }

    private fun buildEnglishBubbles(
        result: Text,
        bitmap: Bitmap,
        imgW: Int,
        imgH: Int
    ): List<EnglishOcrBlock> {
        val rawLines = mutableListOf<RawLine>()
        for (block in result.textBlocks) {
            for (line in block.lines) {
                val rect = line.boundingBox ?: continue
                val cleaned = line.text.trim()
                if (cleaned.isEmpty()) continue
                if (rect.width() < 4 || rect.height() < 4) continue
                if (isStrayPageNumberOrNoise(cleaned, rect, imgW, imgH)) continue
                rawLines.add(RawLine(Rect(rect), cleaned))
            }
        }

        if (rawLines.isEmpty()) return emptyList()

        // Sort top-to-bottom so line clustering builds speech bubbles cleanly
        rawLines.sortWith(compareBy<RawLine> { it.rect.top }.thenBy { it.rect.left })

        val clusters = rawLines.map { LineCluster(it) }.toMutableList()
        var mergedAny = true
        while (mergedAny) {
            mergedAny = false
            outer@ for (i in 0 until clusters.size) {
                for (j in i + 1 until clusters.size) {
                    if (shouldMergeClusters(clusters[i], clusters[j], bitmap, imgW, imgH)) {
                        clusters[i].mergeFrom(clusters[j])
                        clusters.removeAt(j)
                        mergedAny = true
                        break@outer
                    }
                }
            }
        }

        val blocks = clusters.mapNotNull { cluster ->
            val joinedText = joinEnglishLines(cluster.lines)
            if (joinedText.isEmpty()) return@mapNotNull null

            val ymin = ((cluster.top.toFloat() / imgH) * 1000f).roundToInt().coerceIn(0, 1000)
            val xmin = ((cluster.left.toFloat() / imgW) * 1000f).roundToInt().coerceIn(0, 1000)
            val ymax = ((cluster.bottom.toFloat() / imgH) * 1000f).roundToInt().coerceIn(0, 1000)
            val xmax = ((cluster.right.toFloat() / imgW) * 1000f).roundToInt().coerceIn(0, 1000)

            if (ymax - ymin < 5 || xmax - xmin < 5) return@mapNotNull null
            if (ymin >= 910 && PAGE_NUMBER_REGEX.matches(joinedText)) return@mapNotNull null
            if (WATERMARK_DOMAIN_REGEX.matches(joinedText) && (ymin >= 880 || ymax <= 90)) {
                return@mapNotNull null
            }

            EnglishOcrBlock(
                id = 0,
                ymin = ymin,
                xmin = xmin,
                ymax = ymax,
                xmax = xmax,
                text = joinedText
            )
        }

        // Order top-to-bottom, right-to-left (manga panel reading order)
        val sorted = blocks.sortedWith(
            compareBy<EnglishOcrBlock> { it.ymin / 140 }.thenByDescending { it.xmax }
        )
        return sorted.mapIndexed { idx, b -> b.copy(id = idx + 1) }
    }

    private fun shouldMergeClusters(
        a: LineCluster,
        b: LineCluster,
        bitmap: Bitmap,
        imgW: Int,
        imgH: Int
    ): Boolean {
        val avgLineH = max(a.avgLineHeight(), b.avgLineHeight()).coerceAtLeast(10f)

        val vGap = max(0, max(a.top, b.top) - min(a.bottom, b.bottom))
        val hGap = max(0, max(a.left, b.left) - min(a.right, b.right))

        val maxAllowedVGap = max(avgLineH * 1.15f, imgH * 0.015f)
        val maxAllowedHGap = max(avgLineH * 0.90f, imgW * 0.014f)

        // Case 1: Stacked horizontal lines inside the same English speech bubble
        val horizOverlap = min(a.right, b.right) - max(a.left, b.left)
        val minWidth = min(a.right - a.left, b.right - b.left).coerceAtLeast(1)
        val centerDx = abs(((a.left + a.right) / 2f) - ((b.left + b.right) / 2f))
        val maxSpanW = max(a.right - a.left, b.right - b.left).coerceAtLeast(1)

        val isStacked = vGap <= maxAllowedVGap &&
            (horizOverlap >= -avgLineH * 0.35f) &&
            (horizOverlap >= minWidth * 0.25f || centerDx <= maxSpanW * 0.48f)

        // Case 2: Split words on the exact same horizontal line inside a bubble
        val vertOverlap = min(a.bottom, b.bottom) - max(a.top, b.top)
        val minHeight = min(a.bottom - a.top, b.bottom - b.top).coerceAtLeast(1)
        val isSameLine = hGap <= maxAllowedHGap && vertOverlap >= minHeight * 0.50f

        if (!isStacked && !isSameLine) return false

        // Safety cap against merging huge across-panel spans
        val candW = max(a.right, b.right) - min(a.left, b.left)
        val candH = max(a.bottom, b.bottom) - min(a.top, b.top)
        if (candW > imgW * 0.55f || candH > imgH * 0.45f) return false

        // Pixel-verified guard: ensure no dark panel frame or bubble border separates the two clusters
        return !hasDarkBarrierBetween(a, b, bitmap)
    }

    /**
     * Checks the pixel strip between two candidate clusters to verify no dark panel border or
     * speech-bubble outline sits between them.
     */
    private fun hasDarkBarrierBetween(
        a: LineCluster,
        b: LineCluster,
        bitmap: Bitmap
    ): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 4 || h < 4) return false

        val topCluster: LineCluster
        val bottomCluster: LineCluster
        if (a.bottom <= b.top) {
            topCluster = a
            bottomCluster = b
        } else if (b.bottom <= a.top) {
            topCluster = b
            bottomCluster = a
        } else {
            // Horizontally adjacent on same line
            val leftC = if (a.right <= b.left) a else b
            val rightC = if (a.right <= b.left) b else a
            val xStart = leftC.right.coerceIn(0, w - 1)
            val xEnd = rightC.left.coerceIn(0, w - 1)
            if (xEnd - xStart < 3) return false
            val yMin = max(leftC.top, rightC.top).coerceIn(0, h - 1)
            val yMax = min(leftC.bottom, rightC.bottom).coerceIn(yMin, h - 1)
            val sampleYs = listOf(
                yMin + (yMax - yMin) / 4,
                (yMin + yMax) / 2,
                yMin + ((yMax - yMin) * 3) / 4
            )
            var darkStripes = 0
            for (y in sampleYs) {
                var darkInRow = 0
                for (x in xStart..xEnd) {
                    if (isDarkPixel(bitmap.getPixel(x, y))) darkInRow++
                }
                if (darkInRow >= 2) darkStripes++
            }
            return darkStripes == sampleYs.size
        }

        val yStart = topCluster.bottom.coerceIn(0, h - 1)
        val yEnd = bottomCluster.top.coerceIn(0, h - 1)
        if (yEnd - yStart < 4) return false

        val overlapLeft = max(topCluster.left, bottomCluster.left).coerceIn(0, w - 1)
        val overlapRight = min(topCluster.right, bottomCluster.right).coerceIn(overlapLeft, w - 1)
        val spanW = overlapRight - overlapLeft
        if (spanW < 4) return false

        val sampleXs = listOf(
            overlapLeft + spanW / 4,
            overlapLeft + spanW / 2,
            overlapLeft + (spanW * 3) / 4
        )
        var darkColumns = 0
        for (x in sampleXs) {
            var hasDarkLine = false
            for (y in (yStart + 1) until yEnd) {
                if (isDarkPixel(bitmap.getPixel(x, y))) {
                    hasDarkLine = true
                    break
                }
            }
            if (hasDarkLine) darkColumns++
        }
        return darkColumns == sampleXs.size
    }

    private fun isDarkPixel(pixel: Int): Boolean {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        val lum = (r * 299 + g * 587 + b * 114) / 1000
        return lum < 88
    }

    /**
     * Joins lines inside a single English speech bubble top-to-bottom, left-to-right,
     * fixing hyphenated manga line breaks ("-\n" -> "", "\n" -> " ") and collapsing whitespace.
     */
    private fun joinEnglishLines(lines: List<RawLine>): String {
        if (lines.isEmpty()) return ""
        val avgH = lines.map { it.rect.height().coerceAtLeast(1) }.average().toFloat().coerceAtLeast(8f)

        // Group lines into visual rows (lines within half a line-height vertically belong on the same row)
        val sortedByTop = lines.sortedWith(compareBy<RawLine> { it.rect.top }.thenBy { it.rect.left })
        val rows = mutableListOf<MutableList<RawLine>>()
        for (line in sortedByTop) {
            val existingRow = rows.lastOrNull { row ->
                val ref = row.first()
                abs(ref.rect.centerY() - line.rect.centerY()) <= avgH * 0.55f
            }
            if (existingRow != null) {
                existingRow.add(line)
            } else {
                rows.add(mutableListOf(line))
            }
        }

        val rawJoined = rows.joinToString("\n") { row ->
            row.sortedBy { it.rect.left }.joinToString(" ") { it.text.trim() }
        }

        // Fix hyphenated manga line breaks ("SOME-\nTHING" -> "SOMETHING"), then turn "\n" into " "
        val dehyphenated = rawJoined
            .replace(Regex("(?<=\\p{L})-\\s*\\r?\\n\\s*(?=\\p{L})"), "")
            .replace(Regex("\\r?\\n+"), " ")
            .replace(Regex("\\s{2,}"), " ")
            .trim()

        return dehyphenated
    }

    private fun isStrayPageNumberOrNoise(
        text: String,
        rect: Rect,
        imgW: Int,
        imgH: Int
    ): Boolean {
        val normYmin = (rect.top.toFloat() / imgH.toFloat()) * 1000f
        val normYmax = (rect.bottom.toFloat() / imgH.toFloat()) * 1000f
        val normW = (rect.width().toFloat() / imgW.toFloat()) * 1000f
        val normH = (rect.height().toFloat() / imgH.toFloat()) * 1000f

        // Skip tiny stray page numbers near bottom or top page margins
        if ((normYmin >= 905f || normYmax <= 55f) &&
            PAGE_NUMBER_REGEX.matches(text) &&
            normW < 120f &&
            normH < 60f
        ) {
            return true
        }

        // Skip isolated single punctuation noise
        if (text.length == 1 && !text[0].isLetterOrDigit() && text != "!" && text != "?") {
            return true
        }

        return false
    }

    private fun decodeForOcr(file: File): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val rawW = bounds.outWidth
            val rawH = bounds.outHeight
            if (rawW <= 0 || rawH <= 0) return null

            var sampleSize = 1
            while (max(rawW / sampleSize, rawH / sampleSize) > MAX_OCR_DIM * 2) {
                sampleSize *= 2
            }

            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
            val maxSide = max(decoded.width, decoded.height)
            if (maxSide > MAX_OCR_DIM) {
                val scale = MAX_OCR_DIM.toFloat() / maxSide.toFloat()
                val targetW = (decoded.width * scale).roundToInt().coerceAtLeast(1)
                val targetH = (decoded.height * scale).roundToInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
                if (scaled !== decoded) decoded.recycle()
                scaled
            } else {
                decoded
            }
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        }
    }
}
