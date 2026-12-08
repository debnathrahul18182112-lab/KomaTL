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
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Renders translated English dialogue and SFX cleanly onto manga pages using Canvas & StaticLayout.
 * Auto-detects light vs dark speech bubbles by border luminance sampling and binary-searches
 * the optimal font size so text never clips or overflows.
 */
class MangaBubbleRenderer(private val context: Context) {

    companion object {
        private const val MAX_RENDER_DIM = 2600
        private const val OUTPUT_JPEG_QUALITY = 92
        private const val LIGHT_BUBBLE_LUMINANCE_THRESHOLD = 135.0
    }

    private val mangaTypeface: Typeface by lazy {
        try {
            ResourcesCompat.getFont(context, R.font.plus_jakarta_sans)
                ?.let { Typeface.create(it, Typeface.BOLD) }
                ?: Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        } catch (_: Exception) {
            Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
    }

    private val sfxTypeface: Typeface by lazy {
        try {
            ResourcesCompat.getFont(context, R.font.space_grotesk)
                ?.let { Typeface.create(it, Typeface.BOLD) }
                ?: Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD_ITALIC)
        } catch (_: Exception) {
            Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD_ITALIC)
        }
    }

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

                // Draw dialogue bubbles first, then SFX on top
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
        val rect = bubbleToRectF(bubble, imgW, imgH)
        if (rect.width() < 12f || rect.height() < 12f) return

        val isLightBubble = sampleBorderLuminance(bitmap, rect) >= LIGHT_BUBBLE_LUMINANCE_THRESHOLD
        val fillColor = if (isLightBubble) Color.WHITE else Color.parseColor("#141414")
        val textColor = if (isLightBubble) Color.parseColor("#111111") else Color.WHITE

        // Soft rounded fill covering original lettering cleanly
        val cornerRadius = (min(rect.width(), rect.height()) * 0.24f).coerceIn(8f, 36f)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = fillColor
        }
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, bgPaint)

        // Compute inner text padding
        val padX = (rect.width() * 0.09f).coerceIn(6f, 24f)
        val padY = (rect.height() * 0.08f).coerceIn(5f, 20f)
        val availW = (rect.width() - padX * 2f).roundToInt().coerceAtLeast(12)
        val availH = (rect.height() - padY * 2f).coerceAtLeast(12f)

        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textColor
            typeface = mangaTypeface
        }

        val layout = fitTextStaticLayout(
            text = bubble.text,
            paint = textPaint,
            maxWidth = availW,
            maxHeight = availH,
            minTextSize = (min(imgW, imgH) * 0.011f).coerceIn(10f, 16f),
            maxTextSize = (min(rect.height() * 0.42f, min(imgW, imgH) * 0.048f)).coerceAtLeast(14f)
        )

        val drawX = rect.left + padX
        val drawY = rect.top + padY + ((availH - layout.height) / 2f).coerceAtLeast(0f)

        canvas.save()
        canvas.clipRect(rect)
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

        val availW = rect.width().roundToInt().coerceAtLeast(16)
        val availH = rect.height().coerceAtLeast(16f)

        val fillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = sfxTypeface
            style = Paint.Style.FILL
        }

        val fittedLayout = fitTextStaticLayout(
            text = sfx.text.uppercase(),
            paint = fillPaint,
            maxWidth = availW,
            maxHeight = availH,
            minTextSize = (min(imgW, imgH) * 0.014f).coerceIn(12f, 20f),
            maxTextSize = (min(rect.height() * 0.52f, min(imgW, imgH) * 0.065f)).coerceAtLeast(16f)
        )

        val strokePaint = TextPaint(fillPaint).apply {
            color = Color.parseColor("#111111")
            style = Paint.Style.STROKE
            strokeWidth = (fillPaint.textSize * 0.22f).coerceIn(3f, 10f)
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }

        val strokeLayout = buildStaticLayout(
            text = sfx.text.uppercase(),
            paint = strokePaint,
            width = availW
        )

        val drawX = rect.left
        val drawY = rect.top + ((availH - fittedLayout.height) / 2f).coerceAtLeast(0f)

        canvas.save()
        canvas.translate(drawX, drawY)
        strokeLayout.draw(canvas)
        fittedLayout.draw(canvas)
        canvas.restore()
    }

    private fun fitTextStaticLayout(
        text: String,
        paint: TextPaint,
        maxWidth: Int,
        maxHeight: Float,
        minTextSize: Float,
        maxTextSize: Float
    ): StaticLayout {
        var low = minTextSize
        var high = max(minTextSize, maxTextSize)
        var bestSize = low

        // Binary search for largest legible text size that fits cleanly inside the bubble
        repeat(10) {
            val mid = (low + high) / 2f
            paint.textSize = mid
            val candidate = buildStaticLayout(text, paint, maxWidth)
            val fitsHeight = candidate.height <= maxHeight
            val fitsWidth = maxLineWidth(candidate) <= maxWidth + 1f
            if (fitsHeight && fitsWidth) {
                bestSize = mid
                low = mid
            } else {
                high = mid
            }
        }

        paint.textSize = bestSize
        return buildStaticLayout(text, paint, maxWidth)
    }

    private fun buildStaticLayout(text: String, paint: TextPaint, width: Int): StaticLayout {
        return StaticLayout.Builder
            .obtain(text, 0, text.length, paint, width.coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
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
     * Samples luminance around the perimeter of the bubble rect to distinguish light vs dark bubbles.
     */
    private fun sampleBorderLuminance(bitmap: Bitmap, rect: RectF): Double {
        val maxX = bitmap.width - 1
        val maxY = bitmap.height - 1
        if (maxX <= 0 || maxY <= 0) return 255.0

        val insetX = (rect.width() * 0.06f).coerceIn(1f, 8f)
        val insetY = (rect.height() * 0.06f).coerceIn(1f, 8f)

        val xStart = (rect.left + insetX).roundToInt().coerceIn(0, maxX)
        val xEnd = (rect.right - insetX).roundToInt().coerceIn(0, maxX)
        val yStart = (rect.top + insetY).roundToInt().coerceIn(0, maxY)
        val yEnd = (rect.bottom - insetY).roundToInt().coerceIn(0, maxY)

        var lumSum = 0.0
        var count = 0
        val steps = 6

        fun sample(x: Int, y: Int) {
            val pixel = bitmap.getPixel(x.coerceIn(0, maxX), y.coerceIn(0, maxY))
            val r = Color.red(pixel)
            val g = Color.green(pixel)
            val b = Color.blue(pixel)
            lumSum += 0.299 * r + 0.587 * g + 0.114 * b
            count++
        }

        for (i in 0..steps) {
            val t = i.toFloat() / steps.toFloat()
            val x = (xStart + (xEnd - xStart) * t).roundToInt()
            val y = (yStart + (yEnd - yStart) * t).roundToInt()
            sample(x, yStart)
            sample(x, yEnd)
            sample(xStart, y)
            sample(xEnd, y)
        }

        return if (count == 0) 255.0 else lumSum / count
    }
}
