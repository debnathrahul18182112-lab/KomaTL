package com.example.translation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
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
 * 2-PASS HD Manga Bubble Cleaner & English Typesetter (v1.9.0):
 * - HD Canvas Upscaling: Smoothly upscales pages with width < 1600px up to >= 1600px (max side 3200px)
 *   before any erasing or typesetting, and saves at JPEG quality 96 with subpixel anti-aliased text.
 * - PASS 1 (Pixel-Exact Whole-Bubble Interior Masking for ALL Dialogue/Narration Bubbles FIRST):
 *   1) Samples the dominant bubble interior color inside `box_2d` (average of brightest 35% pixels for
 *      white/tinted bubbles like lavender #EAE6F3, cream, pale blue, or grey; darkest 35% for dark bubbles).
 *   2) Builds a fast downscaled working grid (max side 500px) with Euclidean RGB distance <= 38 from the
 *      sampled interior color while excluding warm skin tones and strongly saturated character artwork.
 *   3) Runs BFS flood-fill from interior seeds inside `box_2d` clamped strictly to a 2.4x window and
 *      max 18% of page area, then applies 1-pass morphological closing (dilate radius 3, erode radius 2)
 *      plus interior hole filling to bridge all Japanese kanji, kana, colored ink, and furigana strokes
 *      into ONE solid bubble interior mask without crossing the outer black bubble border.
 *   4) If valid (>= 60% coverage of `box_2d` and no margin blowout), paints the exact whole-bubble mask
 *      onto the HD canvas in the sampled interior color with a subtle ~2px feather and computes the full
 *      usable interior rect so English text uses the full bubble width.
 *   5) For floating narration over detailed/dark artwork (invalid mask, < 60% coverage, margin cap hit,
 *      or `shape == "none"`), paints a crisp solid opaque rounded pill (#F8F8FA with 2px #1A1A1A border)
 *      covering 100% of the padded `eraseRect` + overlapping OCR boxes.
 * - PASS 2 (Crisp HD English Typesetting):
 *   Draws bold, centered HD English text across the full usable width of every wiped bubble interior,
 *   followed by bold outlined `isSfx == true` sound effects last.
 */
class MangaBubbleRenderer(private val context: Context) {

    companion object {
        private const val MIN_HD_WIDTH = 1600
        private const val MAX_RENDER_DIM = 3200
        private const val WORKING_GRID_MAX_DIM = 500
        private const val OUTPUT_JPEG_QUALITY = 96
        private const val TEXT_PAINT_FLAGS =
            Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG

        private const val PAD_RATIO_STANDARD = 0.04f
        private const val PAD_RATIO_RIGHT_FURIGANA = 0.10f
        private const val PAD_MIN_STANDARD_PX = 8f
        private const val PAD_MIN_RIGHT_PX = 16f

        private const val MAX_RGB_DIST = 38
        private const val MAX_RGB_DIST_SQ = MAX_RGB_DIST * MAX_RGB_DIST
        private const val MAX_MASK_PAGE_AREA_RATIO = 0.18f
        private const val MIN_BOX_COVERAGE_RATIO = 0.60f
        private const val DARK_BUBBLE_LUM_THRESHOLD = 45.0
        private const val DILATE_RADIUS = 3
        private const val ERODE_RADIUS = 2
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

    private class WorkingPageGrid(
        val width: Int,
        val height: Int,
        val pixels: IntArray,
        val scaleX: Float,
        val scaleY: Float,
        val invScaleX: Float,
        val invScaleY: Float
    )

    private data class SampledBubbleColor(
        val fillColor: Int,
        val r: Int,
        val g: Int,
        val b: Int,
        val isDarkBubble: Boolean,
        val saturation: Int,
        val isWarmTinted: Boolean,
        val textColor: Int
    )

    private data class WholeBubbleMaskResult(
        val mask: BooleanArray,
        val winL: Int,
        val winT: Int,
        val winW: Int,
        val winH: Int,
        val usableInteriorHd: RectF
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

                // Snapshot a single fast working grid (max side 500px) BEFORE erasing any bubble
                // so color sampling & flood-filling for every bubble read pristine page pixels.
                val workingGrid = if (dialogueBubbles.isNotEmpty()) {
                    buildWorkingGrid(mutableBitmap)
                } else {
                    null
                }

                // =========================================================================
                // PASS 1: WHOLE-BUBBLE INTERIOR MASKING & WIPE-OUT FOR ALL DIALOGUE BUBBLES
                // Runs completely BEFORE any English text is drawn on the canvas.
                // =========================================================================
                val preparedForPass2 = ArrayList<PreparedDialogueDraw>(dialogueBubbles.size)
                if (workingGrid != null) {
                    for (bubble in dialogueBubbles) {
                        val prepared = executePass1WholeBubbleWipe(
                            canvas = canvas,
                            grid = workingGrid,
                            bubble = bubble,
                            imgW = imgW,
                            imgH = imgH
                        )
                        if (prepared != null) {
                            preparedForPass2.add(prepared)
                        }
                    }
                }

                // =========================================================================
                // PASS 2: DRAW LARGE, CRISP HD ENGLISH TEXT ON TOP (AFTER PASS 1 FINISHES)
                // =========================================================================
                for (item in preparedForPass2) {
                    executePass2DrawEnglish(
                        canvas = canvas,
                        item = item,
                        imgW = imgW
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

        val sized = try {
            when {
                curW < MIN_HD_WIDTH -> {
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
        } catch (t: Throwable) {
            if (!decoded.isRecycled) decoded.recycle()
            throw t
        }

        return if (sized.isMutable && sized.config == Bitmap.Config.ARGB_8888) {
            sized
        } else {
            try {
                sized.copy(Bitmap.Config.ARGB_8888, true)
            } finally {
                if (!sized.isRecycled) sized.recycle()
            }
        }
    }

    private fun buildWorkingGrid(hdBitmap: Bitmap): WorkingPageGrid {
        val hdW = hdBitmap.width.coerceAtLeast(1)
        val hdH = hdBitmap.height.coerceAtLeast(1)
        val maxSide = max(hdW, hdH)
        val scale = if (maxSide > WORKING_GRID_MAX_DIM) {
            WORKING_GRID_MAX_DIM.toFloat() / maxSide.toFloat()
        } else {
            1f
        }
        val gridW = (hdW * scale).roundToInt().coerceAtLeast(1)
        val gridH = (hdH * scale).roundToInt().coerceAtLeast(1)

        val workBitmap = if (gridW == hdW && gridH == hdH) {
            hdBitmap
        } else {
            Bitmap.createScaledBitmap(hdBitmap, gridW, gridH, true)
        }

        val pixels = IntArray(gridW * gridH)
        try {
            workBitmap.getPixels(pixels, 0, gridW, 0, 0, gridW, gridH)
        } finally {
            if (workBitmap !== hdBitmap && !workBitmap.isRecycled) {
                workBitmap.recycle()
            }
        }

        return WorkingPageGrid(
            width = gridW,
            height = gridH,
            pixels = pixels,
            scaleX = gridW.toFloat() / hdW.toFloat(),
            scaleY = gridH.toFloat() / hdH.toFloat(),
            invScaleX = hdW.toFloat() / gridW.toFloat(),
            invScaleY = hdH.toFloat() / gridH.toFloat()
        )
    }

    /**
     * PASS 1: Erases 100% of Japanese text inside a dialogue/narration bubble via whole-bubble
     * interior masking (or draws a crisp solid rounded pill for floating narration over artwork).
     */
    private fun executePass1WholeBubbleWipe(
        canvas: Canvas,
        grid: WorkingPageGrid,
        bubble: TranslatedBubble,
        imgW: Float,
        imgH: Float
    ): PreparedDialogueDraw? {
        val boxRect = bubbleToRectF(bubble, imgW, imgH)
        val eraseBase = bubbleToEraseRectF(bubble, imgW, imgH)
        if (eraseBase.width() < 12f || eraseBase.height() < 12f) return null

        // Safety padding: +4% L/T/B, +10% right side for vertical furigana columns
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

        val displayText = formatMangaDialogueText(bubble.text)

        // Borderless text floating directly over artwork -> clean opaque pill fallback
        if (bubble.shape == "none") {
            return drawFloatingNarrationPill(canvas, paddedEraseRect, displayText, imgW, imgH)
        }

        val sampled = sampleBubbleInteriorColor(grid, boxRect, eraseBase)
        val maskResult = computeWholeBubbleMask(
            grid = grid,
            boxRect = boxRect,
            eraseBase = eraseBase,
            paddedEraseRect = paddedEraseRect,
            sampled = sampled,
            imgW = imgW,
            imgH = imgH
        )

        if (maskResult != null) {
            paintFeatheredBubbleMask(
                canvas = canvas,
                grid = grid,
                maskResult = maskResult,
                sampled = sampled,
                imgW = imgW,
                imgH = imgH
            )
            return PreparedDialogueDraw(
                displayText = displayText,
                textRect = maskResult.usableInteriorHd,
                textColor = sampled.textColor
            )
        }

        // Fallback when mask is invalid (< 60% coverage or hit margin cap):
        // Draw crisp solid opaque rounded pill (#F8F8FA with 2px #1A1A1A border)
        return drawFloatingNarrationPill(canvas, paddedEraseRect, displayText, imgW, imgH)
    }

    /**
     * Samples the dominant interior background color inside `box_2d`:
     * - Dark bubbles (dominant interior luminance < 45): average RGB of the darkest 35% of pixels.
     * - Light / tinted bubbles (white #FFFFFF, lavender #EAE6F3, cream, pale blue, grey):
     *   average RGB of the brightest 35% of pixels.
     */
    private fun sampleBubbleInteriorColor(
        grid: WorkingPageGrid,
        boxRect: RectF,
        eraseBase: RectF
    ): SampledBubbleColor {
        val sampleRect = if (boxRect.width() >= 10f && boxRect.height() >= 10f) boxRect else eraseBase
        val gL = (sampleRect.left * grid.scaleX).toInt().coerceIn(0, grid.width - 1)
        val gT = (sampleRect.top * grid.scaleY).toInt().coerceIn(0, grid.height - 1)
        val gR = (sampleRect.right * grid.scaleX).roundToInt().coerceIn(gL, grid.width - 1)
        val gB = (sampleRect.bottom * grid.scaleY).roundToInt().coerceIn(gT, grid.height - 1)

        val count = (gR - gL + 1) * (gB - gT + 1)
        // Pack (lumByte << 24) | (rgb & 0x00FFFFFF) into IntArray so sorting by luminance is allocation-free
        val packed = IntArray(count)
        var idx = 0
        var darkPixelCount = 0

        for (y in gT..gB) {
            val rowOffset = y * grid.width
            for (x in gL..gR) {
                val c = grid.pixels[rowOffset + x]
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                val lum = (0.299 * r + 0.587 * g + 0.114 * b).roundToInt().coerceIn(0, 255)
                if (lum < 52) darkPixelCount++
                // Signed-safe sort key: lum in 0..255 placed in high bits of unsigned-like order via (lum shl 24)
                // Use Long or store lum in bits 24..30 (0..127) -> even cleaner: lum/2 or LongArray!
                packed[idx++] = ((lum shr 1) shl 24) or (c and 0x00FFFFFF)
            }
        }

        if (idx == 0) {
            return SampledBubbleColor(
                fillColor = Color.WHITE,
                r = 255,
                g = 255,
                b = 255,
                isDarkBubble = false,
                saturation = 0,
                isWarmTinted = false,
                textColor = Color.parseColor("#111111")
            )
        }

        packed.sort(0, idx)
        val sliceCount = max(1, (idx * 0.35f).roundToInt())

        // Average darkest 35% to detect genuine dark speech/thought bubbles
        var darkLumSum = 0.0
        var darkR = 0L
        var darkG = 0L
        var darkB = 0L
        for (i in 0 until sliceCount) {
            val rgb = packed[i]
            val r = (rgb shr 16) and 0xFF
            val g = (rgb shr 8) and 0xFF
            val b = rgb and 0xFF
            darkR += r
            darkG += g
            darkB += b
            darkLumSum += 0.299 * r + 0.587 * g + 0.114 * b
        }
        val avgDarkLum = darkLumSum / sliceCount
        val darkRatio = darkPixelCount.toFloat() / idx.toFloat()
        val isDarkBubble = avgDarkLum < DARK_BUBBLE_LUM_THRESHOLD && darkRatio >= 0.52f

        val finalR: Int
        val finalG: Int
        val finalB: Int
        if (isDarkBubble) {
            finalR = (darkR / sliceCount).toInt().coerceIn(0, 255)
            finalG = (darkG / sliceCount).toInt().coerceIn(0, 255)
            finalB = (darkB / sliceCount).toInt().coerceIn(0, 255)
        } else {
            var brightR = 0L
            var brightG = 0L
            var brightB = 0L
            val start = (idx - sliceCount).coerceAtLeast(0)
            for (i in start until idx) {
                val rgb = packed[i]
                brightR += (rgb shr 16) and 0xFF
                brightG += (rgb shr 8) and 0xFF
                brightB += rgb and 0xFF
            }
            val actualCount = (idx - start).coerceAtLeast(1)
            finalR = (brightR / actualCount).toInt().coerceIn(0, 255)
            finalG = (brightG / actualCount).toInt().coerceIn(0, 255)
            finalB = (brightB / actualCount).toInt().coerceIn(0, 255)
        }

        val sat = maxOf(finalR, finalG, finalB) - minOf(finalR, finalG, finalB)
        val lum = 0.299 * finalR + 0.587 * finalG + 0.114 * finalB
        val isWarmTinted = finalR > finalG + 10 && finalG > finalB + 4
        val textColor = if (isDarkBubble || lum < 120.0) Color.WHITE else Color.parseColor("#111111")

        return SampledBubbleColor(
            fillColor = Color.rgb(finalR, finalG, finalB),
            r = finalR,
            g = finalG,
            b = finalB,
            isDarkBubble = isDarkBubble,
            saturation = sat,
            isWarmTinted = isWarmTinted,
            textColor = textColor
        )
    }

    /**
     * Computes the pixel-exact whole-bubble interior mask on the downscaled working grid:
     * 1) Clamps strictly to a 2.4x `box_2d` window and max 18% of total page area.
     * 2) Marks `isBubbleBg` within Euclidean RGB distance <= 38 from sampled interior color,
     *    rejecting warm skin tones and strongly saturated character artwork.
     * 3) Runs BFS flood-fill from interior seeds inside `box_2d` (stopping cleanly at bubble borders).
     * 4) Bridges all Japanese kanji, kana, colored text, and furigana strokes inside the bubble via
     *    1-pass morphological closing (dilate radius 3, erode radius 2) + interior hole filling,
     *    while keeping outer dark bubble outlines untouched.
     * 5) Validates >= 60% coverage of `box_2d` and extracts the full usable interior rect for PASS 2.
     */
    private fun computeWholeBubbleMask(
        grid: WorkingPageGrid,
        boxRect: RectF,
        eraseBase: RectF,
        paddedEraseRect: RectF,
        sampled: SampledBubbleColor,
        imgW: Float,
        imgH: Float
    ): WholeBubbleMaskResult? {
        val gW = grid.width
        val gH = grid.height

        val boxL = (boxRect.left * grid.scaleX).toInt().coerceIn(0, gW - 1)
        val boxT = (boxRect.top * grid.scaleY).toInt().coerceIn(0, gH - 1)
        val boxR = (boxRect.right * grid.scaleX).roundToInt().coerceIn(boxL, gW - 1)
        val boxB = (boxRect.bottom * grid.scaleY).roundToInt().coerceIn(boxT, gH - 1)

        val eraseL = (eraseBase.left * grid.scaleX).toInt().coerceIn(0, gW - 1)
        val eraseT = (eraseBase.top * grid.scaleY).toInt().coerceIn(0, gH - 1)
        val eraseR = (eraseBase.right * grid.scaleX).roundToInt().coerceIn(eraseL, gW - 1)
        val eraseB = (eraseBase.bottom * grid.scaleY).roundToInt().coerceIn(eraseT, gH - 1)

        val padEraseL = (paddedEraseRect.left * grid.scaleX).toInt().coerceIn(0, gW - 1)
        val padEraseT = (paddedEraseRect.top * grid.scaleY).toInt().coerceIn(0, gH - 1)
        val padEraseR = (paddedEraseRect.right * grid.scaleX).roundToInt().coerceIn(padEraseL, gW - 1)
        val padEraseB = (paddedEraseRect.bottom * grid.scaleY).roundToInt().coerceIn(padEraseT, gH - 1)

        // Clamp strictly to a 2.4x box_2d bounding window (0.70x expansion on each side)
        val boxGridW = (boxR - boxL + 1).coerceAtLeast(4)
        val boxGridH = (boxB - boxT + 1).coerceAtLeast(4)
        val expX = (boxGridW * 0.70f).roundToInt().coerceAtLeast(10)
        val expY = (boxGridH * 0.70f).roundToInt().coerceAtLeast(10)

        val winL = min(boxL - expX, padEraseL - 4).coerceIn(0, gW - 1)
        val winT = min(boxT - expY, padEraseT - 4).coerceIn(0, gH - 1)
        val winR = max(boxR + expX, padEraseR + 4).coerceIn(winL, gW - 1)
        val winB = max(boxB + expY, padEraseB + 4).coerceIn(winT, gH - 1)

        val winW = winR - winL + 1
        val winH = winB - winT + 1
        val totalWinPixels = winW * winH
        if (totalWinPixels <= 0) return null

        // Build isBubbleBg[lx, ly] using Euclidean RGB distance <= 38 with skin/art protection
        val isBubbleBg = BooleanArray(totalWinPixels)
        val sr = sampled.r
        val sg = sampled.g
        val sb = sampled.b
        val allowNeutralSkinGuard = !sampled.isDarkBubble && !sampled.isWarmTinted
        val maxAllowedSat = if (sampled.saturation <= 24) 42 else sampled.saturation + 26

        for (ly in 0 until winH) {
            val gy = winT + ly
            val gRow = gy * gW
            val lRow = ly * winW
            for (lx in 0 until winW) {
                val c = grid.pixels[gRow + winL + lx]
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)

                val dr = r - sr
                val dg = g - sg
                val db = b - sb
                if (dr * dr + dg * dg + db * db > MAX_RGB_DIST_SQ) continue

                val pixSat = maxOf(r, g, b) - minOf(r, g, b)
                if (pixSat > maxAllowedSat) continue

                // Reject pale warm skin tones when sampling white/grey/lavender/blue bubbles
                if (allowNeutralSkinGuard && r > g + 14 && g > b + 6 && (r - b) > 22) continue

                isBubbleBg[lRow + lx] = true
            }
        }

        // BFS flood-fill from interior isBubbleBg seeds inside box_2d / eraseBase.
        // Because BFS operates on raw isBubbleBg BEFORE morphological closing, it flows freely
        // around every Japanese character inside the bubble and stops dead at thin 1-2px black
        // bubble outlines without ever crossing into outer margins or character artwork!
        val maxAllowedMaskPixels = max(120, (gW * gH * MAX_MASK_PAGE_AREA_RATIO).roundToInt())
        val floodMask = BooleanArray(totalWinPixels)
        val queue = IntArray(totalWinPixels)
        var qHead = 0
        var qTail = 0

        val seedL = (min(boxL, eraseL) - winL).coerceIn(0, winW - 1)
        val seedT = (min(boxT, eraseT) - winT).coerceIn(0, winH - 1)
        val seedR = (max(boxR, eraseR) - winL).coerceIn(seedL, winW - 1)
        val seedB = (max(boxB, eraseB) - winT).coerceIn(seedT, winH - 1)

        // Avoid seeding directly on the outermost 1px edge if seed box is big enough
        val insetSeedX = if (seedR - seedL >= 6) 1 else 0
        val insetSeedY = if (seedB - seedT >= 6) 1 else 0
        for (ly in (seedT + insetSeedY)..(seedB - insetSeedY)) {
            val lRow = ly * winW
            for (lx in (seedL + insetSeedX)..(seedR - insetSeedX)) {
                val idx = lRow + lx
                if (isBubbleBg[idx] && !floodMask[idx]) {
                    floodMask[idx] = true
                    queue[qTail++] = idx
                }
            }
        }

        if (qTail == 0) return null

        var visitedCount = qTail
        var hitMarginCap = false

        while (qHead < qTail) {
            val cur = queue[qHead++]
            val cx = cur % winW
            val cy = cur / winW

            if (cx > 0) {
                val n = cur - 1
                if (isBubbleBg[n] && !floodMask[n]) {
                    floodMask[n] = true
                    queue[qTail++] = n
                    visitedCount++
                }
            }
            if (cx + 1 < winW) {
                val n = cur + 1
                if (isBubbleBg[n] && !floodMask[n]) {
                    floodMask[n] = true
                    queue[qTail++] = n
                    visitedCount++
                }
            }
            if (cy > 0) {
                val n = cur - winW
                if (isBubbleBg[n] && !floodMask[n]) {
                    floodMask[n] = true
                    queue[qTail++] = n
                    visitedCount++
                }
            }
            if (cy + 1 < winH) {
                val n = cur + winW
                if (isBubbleBg[n] && !floodMask[n]) {
                    floodMask[n] = true
                    queue[qTail++] = n
                    visitedCount++
                }
            }

            if (visitedCount > maxAllowedMaskPixels) {
                hitMarginCap = true
                break
            }
        }

        if (hitMarginCap) return null

        // 1-pass morphological closing (dilate radius 3, erode radius 2) on the flood-filled
        // interior mask bridges ALL Japanese kanji, kana, colored ink, and furigana strokes
        // inside the bubble into ONE solid connected region without crossing outside borders.
        val dilated = morphDilateDisk(floodMask, winW, winH, DILATE_RADIUS)
        val closed = morphErodeDisk(dilated, winW, winH, ERODE_RADIUS)

        // Fill any remaining interior glyph holes (e.g., hollow centers of thick kanji like 口/日)
        fillInteriorHoles(closed, winW, winH)

        // Preserve dark outer bubble outline pixels outside the erase area so the +1px net dilation
        // never chews into the crisp black bubble border line
        val localPadL = (padEraseL - winL).coerceIn(0, winW - 1)
        val localPadT = (padEraseT - winT).coerceIn(0, winH - 1)
        val localPadR = (padEraseR - winL).coerceIn(localPadL, winW - 1)
        val localPadB = (padEraseB - winT).coerceIn(localPadT, winH - 1)

        if (!sampled.isDarkBubble) {
            for (ly in 0 until winH) {
                val gRow = (winT + ly) * gW
                val lRow = ly * winW
                val inEraseY = ly in localPadT..localPadB
                for (lx in 0 until winW) {
                    val idx = lRow + lx
                    if (!closed[idx] || floodMask[idx]) continue
                    if (inEraseY && lx in localPadL..localPadR) continue
                    // Outside the text erase area and added only by +1px dilation: keep dark bubble borders intact
                    val c = grid.pixels[gRow + winL + lx]
                    val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
                    if (lum < 115.0) {
                        closed[idx] = false
                    }
                }
            }
        }

        // Validate mask coverage inside box_2d (>= 60%) and total mask area (<= 18% of page)
        val localBoxL = (boxL - winL).coerceIn(0, winW - 1)
        val localBoxT = (boxT - winT).coerceIn(0, winH - 1)
        val localBoxR = (boxR - winL).coerceIn(localBoxL, winW - 1)
        val localBoxB = (boxB - winT).coerceIn(localBoxT, winH - 1)

        var boxTotal = 0
        var boxCovered = 0
        for (ly in localBoxT..localBoxB) {
            val lRow = ly * winW
            for (lx in localBoxL..localBoxR) {
                boxTotal++
                if (closed[lRow + lx]) boxCovered++
            }
        }

        var totalClosedPixels = 0
        for (i in 0 until totalWinPixels) {
            if (closed[i]) totalClosedPixels++
        }

        val boxCoverage = if (boxTotal > 0) boxCovered.toFloat() / boxTotal.toFloat() else 0f
        if (boxCoverage < MIN_BOX_COVERAGE_RATIO || totalClosedPixels > maxAllowedMaskPixels) {
            return null
        }

        // Compute the full usable interior text bounding rect from the wiped bubble mask
        val usableInteriorHd = computeUsableInteriorRectHd(
            mask = closed,
            winL = winL,
            winT = winT,
            winW = winW,
            winH = winH,
            grid = grid,
            fallbackRect = boxRect,
            imgW = imgW,
            imgH = imgH
        )

        return WholeBubbleMaskResult(
            mask = closed,
            winL = winL,
            winT = winT,
            winW = winW,
            winH = winH,
            usableInteriorHd = usableInteriorHd
        )
    }

    private fun morphDilateDisk(src: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray {
        val dst = BooleanArray(w * h)
        val rSq = radius * radius
        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                if (!src[rowOff + x]) continue
                val yMin = (y - radius).coerceAtLeast(0)
                val yMax = (y + radius).coerceAtMost(h - 1)
                val xMin = (x - radius).coerceAtLeast(0)
                val xMax = (x + radius).coerceAtMost(w - 1)
                for (ny in yMin..yMax) {
                    val dy = ny - y
                    val dySq = dy * dy
                    val nRow = ny * w
                    for (nx in xMin..xMax) {
                        val dx = nx - x
                        if (dx * dx + dySq <= rSq) {
                            dst[nRow + nx] = true
                        }
                    }
                }
            }
        }
        return dst
    }

    private fun morphErodeDisk(src: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray {
        val dst = BooleanArray(w * h)
        val rSq = radius * radius
        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                if (!src[rowOff + x]) continue
                var allTrue = true
                val yMin = (y - radius).coerceAtLeast(0)
                val yMax = (y + radius).coerceAtMost(h - 1)
                val xMin = (x - radius).coerceAtLeast(0)
                val xMax = (x + radius).coerceAtMost(w - 1)
                outer@ for (ny in yMin..yMax) {
                    val dy = ny - y
                    val dySq = dy * dy
                    val nRow = ny * w
                    for (nx in xMin..xMax) {
                        val dx = nx - x
                        if (dx * dx + dySq <= rSq && !src[nRow + nx]) {
                            allTrue = false
                            break@outer
                        }
                    }
                }
                if (allTrue) {
                    dst[rowOff + x] = true
                }
            }
        }
        return dst
    }

    /**
     * Fills any enclosed `false` islands completely surrounded by `true` pixels in [mask]
     * so thick kanji counters or enclosed punctuation are 100% wiped solid.
     */
    private fun fillInteriorHoles(mask: BooleanArray, w: Int, h: Int) {
        val total = w * h
        val exterior = BooleanArray(total)
        val queue = IntArray(total)
        var qHead = 0
        var qTail = 0

        fun tryEnqueue(x: Int, y: Int) {
            val idx = y * w + x
            if (!mask[idx] && !exterior[idx]) {
                exterior[idx] = true
                queue[qTail++] = idx
            }
        }

        for (x in 0 until w) {
            tryEnqueue(x, 0)
            tryEnqueue(x, h - 1)
        }
        for (y in 0 until h) {
            tryEnqueue(0, y)
            tryEnqueue(w - 1, y)
        }

        while (qHead < qTail) {
            val cur = queue[qHead++]
            val cx = cur % w
            val cy = cur / w
            if (cx > 0) {
                val n = cur - 1
                if (!mask[n] && !exterior[n]) {
                    exterior[n] = true
                    queue[qTail++] = n
                }
            }
            if (cx + 1 < w) {
                val n = cur + 1
                if (!mask[n] && !exterior[n]) {
                    exterior[n] = true
                    queue[qTail++] = n
                }
            }
            if (cy > 0) {
                val n = cur - w
                if (!mask[n] && !exterior[n]) {
                    exterior[n] = true
                    queue[qTail++] = n
                }
            }
            if (cy + 1 < h) {
                val n = cur + w
                if (!mask[n] && !exterior[n]) {
                    exterior[n] = true
                    queue[qTail++] = n
                }
            }
        }

        for (i in 0 until total) {
            if (!exterior[i]) {
                mask[i] = true
            }
        }
    }

    /**
     * Paints the exact whole-bubble mask onto the HD bitmap in the exact sampled interior color
     * with a subtle ~2px anti-aliased edge feather.
     */
    private fun paintFeatheredBubbleMask(
        canvas: Canvas,
        grid: WorkingPageGrid,
        maskResult: WholeBubbleMaskResult,
        sampled: SampledBubbleColor,
        imgW: Float,
        imgH: Float
    ) {
        val w = maskResult.winW
        val h = maskResult.winH
        val mask = maskResult.mask
        val maskPixels = IntArray(w * h)
        val opaqueColor = Color.argb(255, sampled.r, sampled.g, sampled.b)
        val featherColor = Color.argb(115, sampled.r, sampled.g, sampled.b)

        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                val idx = rowOff + x
                if (mask[idx]) {
                    maskPixels[idx] = opaqueColor
                } else {
                    val touchesMask =
                        (x > 0 && mask[idx - 1]) ||
                            (x + 1 < w && mask[idx + 1]) ||
                            (y > 0 && mask[idx - w]) ||
                            (y + 1 < h && mask[idx + w])
                    maskPixels[idx] = if (touchesMask) featherColor else Color.TRANSPARENT
                }
            }
        }

        val maskBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            maskBitmap.setPixels(maskPixels, 0, w, 0, 0, w, h)
            val srcRect = Rect(0, 0, w, h)
            val dstRect = RectF(
                (maskResult.winL * grid.invScaleX).coerceIn(0f, imgW),
                (maskResult.winT * grid.invScaleY).coerceIn(0f, imgH),
                ((maskResult.winL + w) * grid.invScaleX).coerceIn(0f, imgW),
                ((maskResult.winT + h) * grid.invScaleY).coerceIn(0f, imgH)
            )
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(maskBitmap, srcRect, dstRect, paint)
        } finally {
            maskBitmap.recycle()
        }
    }

    /**
     * Extracts the full usable interior text rectangle from the wiped bubble mask so PASS 2
     * draws English across the full safe width of the speech bubble instead of squeezing into
     * a narrow vertical Japanese column strip.
     */
    private fun computeUsableInteriorRectHd(
        mask: BooleanArray,
        winL: Int,
        winT: Int,
        winW: Int,
        winH: Int,
        grid: WorkingPageGrid,
        fallbackRect: RectF,
        imgW: Float,
        imgH: Float
    ): RectF {
        val rowLeft = IntArray(winH) { -1 }
        val rowRight = IntArray(winH) { -1 }
        val rowSpan = IntArray(winH)
        var maxSpan = 0

        // Find the longest contiguous horizontal mask span on every row
        for (y in 0 until winH) {
            val rowOff = y * winW
            var bestL = -1
            var bestR = -1
            var bestLen = 0
            var curL = -1
            for (x in 0 until winW) {
                if (mask[rowOff + x]) {
                    if (curL == -1) curL = x
                } else if (curL != -1) {
                    val len = x - curL
                    if (len > bestLen) {
                        bestLen = len
                        bestL = curL
                        bestR = x - 1
                    }
                    curL = -1
                }
            }
            if (curL != -1) {
                val len = winW - curL
                if (len > bestLen) {
                    bestLen = len
                    bestL = curL
                    bestR = winW - 1
                }
            }
            rowLeft[y] = bestL
            rowRight[y] = bestR
            rowSpan[y] = bestLen
            if (bestLen > maxSpan) maxSpan = bestLen
        }

        if (maxSpan < 4) return fallbackRect

        // Exclude narrow bubble tail tips by keeping rows with at least 42% of max bubble width
        val minMeaningfulSpan = max(4, (maxSpan * 0.42f).roundToInt())
        var bodyTop = -1
        var bodyBot = -1
        for (y in 0 until winH) {
            if (rowSpan[y] >= minMeaningfulSpan) {
                if (bodyTop == -1) bodyTop = y
                bodyBot = y
            }
        }
        if (bodyTop == -1 || bodyBot <= bodyTop) return fallbackRect

        val bodyH = bodyBot - bodyTop + 1
        // Inspect the central 64% vertical core to find the widest clean safe horizontal band
        val coreTop = (bodyTop + (bodyH * 0.18f).roundToInt()).coerceIn(bodyTop, bodyBot)
        val coreBot = (bodyBot - (bodyH * 0.18f).roundToInt()).coerceIn(coreTop, bodyBot)

        val coreLefts = ArrayList<Int>(coreBot - coreTop + 1)
        val coreRights = ArrayList<Int>(coreBot - coreTop + 1)
        for (y in coreTop..coreBot) {
            if (rowLeft[y] >= 0 && rowRight[y] >= rowLeft[y]) {
                coreLefts.add(rowLeft[y])
                coreRights.add(rowRight[y])
            }
        }
        if (coreLefts.isEmpty()) return fallbackRect

        coreLefts.sort()
        coreRights.sort()
        // Use conservative inner quartiles (70th percentile of lefts, 30th percentile of rights)
        // so English fits cleanly inside curved oval/cloud sides while using full bubble width
        val safeLeftIdx = ((coreLefts.size - 1) * 0.68f).roundToInt().coerceIn(0, coreLefts.lastIndex)
        val safeRightIdx = ((coreRights.size - 1) * 0.32f).roundToInt().coerceIn(0, coreRights.lastIndex)

        val rawHdL = (winL + coreLefts[safeLeftIdx]) * grid.invScaleX
        val rawHdR = (winL + coreRights[safeRightIdx] + 1) * grid.invScaleX
        val rawHdT = (winT + bodyTop) * grid.invScaleY
        val rawHdB = (winT + bodyBot + 1) * grid.invScaleY

        val hdW = (rawHdR - rawHdL).coerceAtLeast(16f)
        val hdH = (rawHdB - rawHdT).coerceAtLeast(16f)

        val insetX = (hdW * 0.06f).coerceIn(6f, 22f)
        val insetY = (hdH * 0.08f).coerceIn(6f, 24f)

        val finalL = (rawHdL + insetX).coerceIn(0f, imgW - 16f)
        val finalR = (rawHdR - insetX).coerceIn(finalL + 16f, imgW)
        val finalT = (rawHdT + insetY).coerceIn(0f, imgH - 16f)
        val finalB = (rawHdB - insetY).coerceIn(finalT + 16f, imgH)

        return RectF(finalL, finalT, finalR, finalB)
    }

    /**
     * Fallback for floating narration / dialogue over detailed or dark artwork:
     * Draws a crisp solid opaque rounded pill (#F8F8FA fill with 2px #1A1A1A border)
     * covering 100% of the padded `eraseRect` + overlapping OCR boxes.
     */
    private fun drawFloatingNarrationPill(
        canvas: Canvas,
        paddedEraseRect: RectF,
        displayText: String,
        imgW: Float,
        imgH: Float
    ): PreparedDialogueDraw {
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
            color = Color.argb(56, 17, 17, 24)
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
            color = Color.parseColor("#1A1A1A")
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

    /**
     * PASS 2: Draws crisp, large, bold HD English text centered cleanly inside the wiped bubble.
     */
    private fun executePass2DrawEnglish(
        canvas: Canvas,
        item: PreparedDialogueDraw,
        imgW: Float
    ) {
        val textRect = item.textRect
        val availW = textRect.width().roundToInt().coerceAtLeast(24)
        val availH = textRect.height().coerceAtLeast(24f)

        val textPaint = TextPaint(TEXT_PAINT_FLAGS).apply {
            color = item.textColor
            typeface = mangaTypeface
            letterSpacing = 0.02f
        }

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
