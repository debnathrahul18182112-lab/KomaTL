package com.example.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

enum class ExportFormat(
    val displayTitle: String,
    val description: String,
    val badge: String,
    val extension: String,
    val mimeType: String,
    val savesToGallery: Boolean
) {
    PDF(
        displayTitle = "PDF Document (.pdf)",
        description = "Multi-page PDF ready to share or read in any PDF viewer",
        badge = "PDF",
        extension = "pdf",
        mimeType = "application/pdf",
        savesToGallery = false
    ),
    CBZ(
        displayTitle = "Comic Archive (.cbz)",
        description = "Standard manga archive for Mihon, Tachiyomi & comic readers",
        badge = "CBZ",
        extension = "cbz",
        mimeType = "application/zip",
        savesToGallery = false
    ),
    ZIP(
        displayTitle = "ZIP Archive (.zip)",
        description = "Universal compressed archive containing all pages in order",
        badge = "ZIP",
        extension = "zip",
        mimeType = "application/zip",
        savesToGallery = false
    ),
    GALLERY_JPG(
        displayTitle = "JPG Images (Gallery)",
        description = "Save every page as crisp .jpg files to Pictures/KomaTL",
        badge = "JPG",
        extension = "jpg",
        mimeType = "image/jpeg",
        savesToGallery = true
    ),
    GALLERY_PNG(
        displayTitle = "PNG Images (Gallery)",
        description = "Save every page as lossless .png files to Pictures/KomaTL",
        badge = "PNG",
        extension = "png",
        mimeType = "image/png",
        savesToGallery = true
    ),
    GALLERY_WEBP(
        displayTitle = "WebP Images (Gallery)",
        description = "Save every page as compact .webp files to Pictures/KomaTL",
        badge = "WEBP",
        extension = "webp",
        mimeType = "image/webp",
        savesToGallery = true
    )
}

data class ExportProgress(
    val status: String,
    val currentPage: Int = 0,
    val totalPages: Int = 0
)

sealed interface ExportResult {
    data class Success(
        val format: ExportFormat,
        val totalPackaged: Int,
        val translatedPackaged: Int,
        val destinationHint: String
    ) : ExportResult

    data class Error(val message: String) : ExportResult
}

data class PackagedCbzStats(
    val totalPages: Int,
    val translatedPages: Int
)

/**
 * Multi-format chapter exporter using standard Android APIs (ZipOutputStream, PdfDocument, MediaStore):
 * Supports .pdf, .cbz, .zip, and individual .jpg / .png / .webp gallery exports.
 */
class ChapterExporter(private val context: Context) {

    companion object {
        private const val MAX_PDF_PAGE_DIM = 1600

        fun buildDefaultFilename(chapterTitle: String, format: ExportFormat): String {
            val sanitized = sanitizeFolderOrFileName(chapterTitle)
            return "$sanitized-EN.${format.extension}"
        }

        fun buildDefaultCbzFilename(chapterTitle: String): String {
            return buildDefaultFilename(chapterTitle, ExportFormat.CBZ)
        }

        private fun sanitizeFolderOrFileName(raw: String): String {
            return raw
                .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(64)
                .ifBlank { "KomaTL_Chapter" }
        }
    }

    suspend fun exportToDocumentUri(
        chapter: MangaChapter,
        format: ExportFormat,
        outputUri: Uri,
        onProgress: (ExportProgress) -> Unit = {}
    ): ExportResult = withContext(Dispatchers.IO) {
        when (format) {
            ExportFormat.CBZ -> exportChapterToCbz(chapter, outputUri, onProgress)
            ExportFormat.ZIP -> exportToArchive(chapter, format, outputUri, onProgress)
            ExportFormat.PDF -> exportToPdf(chapter, outputUri, onProgress)
            ExportFormat.GALLERY_JPG, ExportFormat.GALLERY_PNG, ExportFormat.GALLERY_WEBP ->
                exportToGallery(chapter, format, onProgress)
        }
    }

    /**
     * Exports a chapter directly to a user-selected .cbz document URI in exact NaturalSort reader
     * order with 5-digit zero-padded zip entries (`00001.jpg`, `00002.jpg`, ...).
     */
    suspend fun exportChapterToCbz(
        chapter: MangaChapter,
        outputUri: Uri,
        onProgress: (ExportProgress) -> Unit = {}
    ): ExportResult = exportToArchive(chapter, ExportFormat.CBZ, outputUri, onProgress)

    /**
     * Packages a chapter into a local `.cbz` file (used by "Read in KomaVault" shared handoff)
     * fetching pages strictly through `ChapterRepository.getChapterPages(chapter.id)` (NaturalSort)
     * and writing sequential 5-digit zero-padded entries (`00001.jpg`, `00002.jpg`, ...).
     */
    suspend fun exportChapterToCbz(
        chapter: MangaChapter,
        targetFile: File,
        statusPrefix: String = "Packaging page",
        onProgress: (ExportProgress) -> Unit = {}
    ): Result<PackagedCbzStats> = withContext(Dispatchers.IO) {
        val tempFile = File(targetFile.parentFile, "${targetFile.name}.part")
        try {
            val repo = ChapterRepository(context)
            val pages = repo.getChapterPages(chapter.id)
            if (pages.isEmpty()) {
                return@withContext Result.failure(
                    IOException("No pages found for \"${chapter.title}\".")
                )
            }

            targetFile.parentFile?.mkdirs()
            var translatedCount = 0
            ZipOutputStream(BufferedOutputStream(FileOutputStream(tempFile))).use { zos ->
                pages.forEachIndexed { idx, page ->
                    ensureActive()
                    onProgress(
                        ExportProgress(
                            status = "$statusPrefix ${idx + 1} of ${pages.size}…",
                            currentPage = idx + 1,
                            totalPages = pages.size
                        )
                    )
                    val sourceFile = if (page.isTranslated) {
                        translatedCount++
                        page.translatedFile
                    } else {
                        page.originalFile
                    }
                    val ext = sourceFile.extension.lowercase(Locale.US).ifBlank { "jpg" }
                    val entryName = String.format(Locale.US, "%05d.%s", idx + 1, ext)

                    zos.putNextEntry(ZipEntry(entryName))
                    FileInputStream(sourceFile).use { fis ->
                        fis.copyTo(zos, bufferSize = 16 * 1024)
                    }
                    zos.closeEntry()
                }
                zos.finish()
            }

            if (targetFile.exists()) targetFile.delete()
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }

            Result.success(
                PackagedCbzStats(
                    totalPages = pages.size,
                    translatedPages = translatedCount
                )
            )
        } catch (e: CancellationException) {
            runCatching { tempFile.delete() }
            throw e
        } catch (e: Exception) {
            runCatching { tempFile.delete() }
            Result.failure(e)
        }
    }

    suspend fun exportToGallery(
        chapter: MangaChapter,
        format: ExportFormat,
        onProgress: (ExportProgress) -> Unit = {}
    ): ExportResult = withContext(Dispatchers.IO) {
        try {
            val repo = ChapterRepository(context)
            val pages = repo.getChapterPages(chapter.id)
            if (pages.isEmpty()) {
                return@withContext ExportResult.Error("No pages found to export for \"${chapter.title}\".")
            }

            val folderName = sanitizeFolderOrFileName(chapter.title)
            val relativePath = "${Environment.DIRECTORY_PICTURES}/KomaTL/$folderName"
            val resolver = context.contentResolver
            var translatedCount = 0

            val compressFormat = when (format) {
                ExportFormat.GALLERY_PNG -> Bitmap.CompressFormat.PNG
                ExportFormat.GALLERY_WEBP -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        Bitmap.CompressFormat.WEBP_LOSSY
                    } else {
                        @Suppress("DEPRECATION")
                        Bitmap.CompressFormat.WEBP
                    }
                }

                else -> Bitmap.CompressFormat.JPEG
            }
            val quality = when (format) {
                ExportFormat.GALLERY_PNG -> 100
                ExportFormat.GALLERY_WEBP -> 90
                else -> 92
            }

            pages.forEachIndexed { idx, page ->
                ensureActive()
                onProgress(
                    ExportProgress(
                        status = "Saving ${format.badge} page ${idx + 1} of ${pages.size} to Gallery…",
                        currentPage = idx + 1,
                        totalPages = pages.size
                    )
                )

                val sourceFile = if (page.isTranslated) {
                    translatedCount++
                    page.translatedFile
                } else {
                    page.originalFile
                }

                val displayName = String.format(Locale.US, "%s_%05d.%s", folderName, idx + 1, format.extension)
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                    put(MediaStore.Images.Media.MIME_TYPE, format.mimeType)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                }

                val itemUri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("Could not create gallery entry for page ${idx + 1}.")

                try {
                    resolver.openOutputStream(itemUri)?.use { out ->
                        val sourceExt = sourceFile.extension.lowercase(Locale.US)
                        val directCopyOk = (format == ExportFormat.GALLERY_JPG && (sourceExt == "jpg" || sourceExt == "jpeg")) ||
                            (format == ExportFormat.GALLERY_PNG && sourceExt == "png") ||
                            (format == ExportFormat.GALLERY_WEBP && sourceExt == "webp")

                        if (directCopyOk) {
                            FileInputStream(sourceFile).use { fis ->
                                fis.copyTo(out, bufferSize = 16 * 1024)
                            }
                        } else {
                            val bmp = BitmapFactory.decodeFile(sourceFile.absolutePath)
                                ?: throw IOException("Could not decode page ${idx + 1}")
                            try {
                                bmp.compress(compressFormat, quality, out)
                            } finally {
                                bmp.recycle()
                            }
                        }
                        out.flush()
                    } ?: throw IOException("Could not open gallery output stream for page ${idx + 1}.")

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val doneValues = ContentValues().apply {
                            put(MediaStore.Images.Media.IS_PENDING, 0)
                        }
                        resolver.update(itemUri, doneValues, null, null)
                    }
                } catch (e: Exception) {
                    resolver.delete(itemUri, null, null)
                    throw e
                }
            }

            ExportResult.Success(
                format = format,
                totalPackaged = pages.size,
                translatedPackaged = translatedCount,
                destinationHint = "Saved to Pictures/KomaTL/$folderName"
            )
        } catch (e: Exception) {
            ExportResult.Error(
                "Could not save ${format.badge} images: ${e.localizedMessage ?: "Unexpected write error"}"
            )
        }
    }

    private suspend fun exportToArchive(
        chapter: MangaChapter,
        format: ExportFormat,
        outputUri: Uri,
        onProgress: (ExportProgress) -> Unit
    ): ExportResult = withContext(Dispatchers.IO) {
        try {
            val repo = ChapterRepository(context)
            val pages = repo.getChapterPages(chapter.id)
            if (pages.isEmpty()) {
                return@withContext ExportResult.Error("No pages found to export for \"${chapter.title}\".")
            }

            val outputStream = context.contentResolver.openOutputStream(outputUri)
                ?: throw IOException("Could not open destination file for writing.")

            var translatedCount = 0
            ZipOutputStream(BufferedOutputStream(outputStream)).use { zos ->
                pages.forEachIndexed { idx, page ->
                    ensureActive()
                    onProgress(
                        ExportProgress(
                            status = "Packaging .${format.extension} page ${idx + 1} of ${pages.size}…",
                            currentPage = idx + 1,
                            totalPages = pages.size
                        )
                    )

                    val sourceFile = if (page.isTranslated) {
                        translatedCount++
                        page.translatedFile
                    } else {
                        page.originalFile
                    }
                    val ext = sourceFile.extension.lowercase(Locale.US).ifBlank { "jpg" }
                    val entryName = String.format(Locale.US, "%05d.%s", idx + 1, ext)

                    zos.putNextEntry(ZipEntry(entryName))
                    FileInputStream(sourceFile).use { fis ->
                        fis.copyTo(zos, bufferSize = 16 * 1024)
                    }
                    zos.closeEntry()
                }
                zos.finish()
            }

            ExportResult.Success(
                format = format,
                totalPackaged = pages.size,
                translatedPackaged = translatedCount,
                destinationHint = "Exported .${format.extension}"
            )
        } catch (e: Exception) {
            ExportResult.Error(
                "Could not export .${format.extension}: ${e.localizedMessage ?: "Unexpected write error"}"
            )
        }
    }

    private suspend fun exportToPdf(
        chapter: MangaChapter,
        outputUri: Uri,
        onProgress: (ExportProgress) -> Unit
    ): ExportResult = withContext(Dispatchers.IO) {
        val pdfDocument = PdfDocument()
        try {
            val repo = ChapterRepository(context)
            val pages = repo.getChapterPages(chapter.id)
            if (pages.isEmpty()) {
                return@withContext ExportResult.Error("No pages found to export for \"${chapter.title}\".")
            }

            var translatedCount = 0
            pages.forEachIndexed { idx, page ->
                ensureActive()
                onProgress(
                    ExportProgress(
                        status = "Building PDF page ${idx + 1} of ${pages.size}…",
                        currentPage = idx + 1,
                        totalPages = pages.size
                    )
                )

                val sourceFile = if (page.isTranslated) {
                    translatedCount++
                    page.translatedFile
                } else {
                    page.originalFile
                }

                val bitmap = decodeCappedBitmapForPdf(sourceFile)
                    ?: throw IOException("Could not decode page ${idx + 1} for PDF.")
                try {
                    val pageInfo = PdfDocument.PageInfo.Builder(
                        bitmap.width.coerceAtLeast(1),
                        bitmap.height.coerceAtLeast(1),
                        idx + 1
                    ).create()
                    val pdfPage = pdfDocument.startPage(pageInfo)
                    pdfPage.canvas.drawColor(Color.WHITE)
                    pdfPage.canvas.drawBitmap(
                        bitmap,
                        null,
                        Rect(0, 0, bitmap.width, bitmap.height),
                        null
                    )
                    pdfDocument.finishPage(pdfPage)
                } finally {
                    bitmap.recycle()
                }
            }

            onProgress(
                ExportProgress(
                    status = "Writing PDF document to storage…",
                    currentPage = pages.size,
                    totalPages = pages.size
                )
            )

            val outputStream = context.contentResolver.openOutputStream(outputUri)
                ?: throw IOException("Could not open destination PDF file.")
            BufferedOutputStream(outputStream).use { out ->
                pdfDocument.writeTo(out)
                out.flush()
            }

            ExportResult.Success(
                format = ExportFormat.PDF,
                totalPackaged = pages.size,
                translatedPackaged = translatedCount,
                destinationHint = "Exported .pdf"
            )
        } catch (e: OutOfMemoryError) {
            ExportResult.Error("Chapter is too large for a single PDF — try .cbz, .zip, or Gallery Images.")
        } catch (e: Exception) {
            ExportResult.Error(
                "Could not export .pdf: ${e.localizedMessage ?: "Unexpected write error"}"
            )
        } finally {
            pdfDocument.close()
        }
    }

    private fun decodeCappedBitmapForPdf(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val rawW = bounds.outWidth.coerceAtLeast(1)
        val rawH = bounds.outHeight.coerceAtLeast(1)

        var sampleSize = 1
        while (max(rawW / sampleSize, rawH / sampleSize) > MAX_PDF_PAGE_DIM * 2) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null
        val maxSide = max(decoded.width, decoded.height)
        return if (maxSide > MAX_PDF_PAGE_DIM) {
            val scale = MAX_PDF_PAGE_DIM.toFloat() / maxSide.toFloat()
            val targetW = (decoded.width * scale).roundToInt().coerceAtLeast(1)
            val targetH = (decoded.height * scale).roundToInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
            if (scaled !== decoded) decoded.recycle()
            scaled
        } else {
            decoded
        }
    }
}
