package com.example.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.github.junrar.Archive
import com.github.junrar.exception.RarException
import com.github.junrar.exception.UnsupportedRarV5Exception
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Multi-format manga importer supporting CBZ, ZIP, CBR, RAR (RAR4), PDF, and unlimited gallery images.
 * Pages are extracted to filesDir/chapters/<chapterId>/original/ in natural numeric filename order.
 */
class MangaImporter(private val context: Context) {

    companion object {
        private const val MAX_PDF_DIMENSION = 1600
        private const val MIN_PDF_TARGET_DIMENSION = 1200
        private const val RAR5_ERROR_MESSAGE =
            "RAR5 archives aren't supported directly — please repack as .cbz or .zip"
        private val SUPPORTED_IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp")
        private val RAR5_MAGIC = byteArrayOf(
            0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00
        )
        private val RAR4_MAGIC = byteArrayOf(
            0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00
        )
        private val PDF_MAGIC = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0x2D) // %PDF-
        private val ZIP_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04) // PK..
    }

    suspend fun importDocument(
        uri: Uri,
        titleOverride: String? = null,
        onProgress: (ImportProgress) -> Unit = {}
    ): ImportResult = withContext(Dispatchers.IO) {
        val displayName = resolveDisplayName(uri) ?: titleOverride?.trim().takeIf { !it.isNullOrBlank() } ?: "Imported Manga"
        val cleanTitle = titleOverride?.trim()?.takeIf { it.isNotBlank() }
            ?: stripExtension(displayName).ifBlank { "Imported Manga" }
        val mimeType = context.contentResolver.getType(uri)?.lowercase(Locale.US).orEmpty()
        val extension = displayName.substringAfterLast('.', "").lowercase(Locale.US)

        val chapterId = UUID.randomUUID().toString()
        val chapterRoot = File(context.filesDir, "chapters/$chapterId")
        val originalDir = File(chapterRoot, "original")
        val stagingDir = File(chapterRoot, "_staging")
        val tempFile = File(context.cacheDir, "import_$chapterId.tmp")

        try {
            onProgress(ImportProgress(status = "Inspecting $displayName…"))

            // Copy stream once to a seekable local temp file so cloud SAF providers,
            // PdfRenderer, magic-byte inspection, and junrar all work reliably.
            copyUriToFile(uri, tempFile)

            val detectedType = detectSourceType(extension, mimeType, tempFile)
                ?: return@withContext ImportResult.Error(
                    "Unsupported file format. Please choose .cbz, .zip, .cbr, .rar, or .pdf."
                )

            originalDir.mkdirs()

            val extractedFiles: List<File> = when (detectedType) {
                SourceType.CBZ, SourceType.ZIP -> {
                    stagingDir.mkdirs()
                    extractZipArchive(tempFile, stagingDir, originalDir, onProgress)
                }

                SourceType.PDF -> {
                    renderPdfPages(tempFile, originalDir, onProgress)
                }

                SourceType.CBR, SourceType.RAR -> {
                    if (hasMagicHeader(tempFile, RAR5_MAGIC)) {
                        return@withContext ImportResult.Error(RAR5_ERROR_MESSAGE)
                    }
                    stagingDir.mkdirs()
                    extractRarArchive(tempFile, stagingDir, originalDir, onProgress)
                }

                SourceType.GALLERY -> {
                    return@withContext ImportResult.Error(
                        "Use the Gallery Picker option to import individual image files."
                    )
                }
            }

            if (extractedFiles.isEmpty()) {
                chapterRoot.deleteRecursively()
                return@withContext ImportResult.Error(
                    "No supported image pages were found in \"$displayName\"."
                )
            }

            val chapter = MangaChapter(
                id = chapterId,
                title = cleanTitle,
                sourceType = detectedType,
                totalPages = extractedFiles.size,
                translatedPages = 0,
                createdAt = System.currentTimeMillis(),
                coverPath = extractedFiles.first().absolutePath
            )
            ImportResult.Success(chapter)
        } catch (e: UnsupportedRar5ImportException) {
            chapterRoot.deleteRecursively()
            ImportResult.Error(RAR5_ERROR_MESSAGE)
        } catch (e: SecurityException) {
            chapterRoot.deleteRecursively()
            ImportResult.Error("Permission denied while reading \"$displayName\".")
        } catch (e: OutOfMemoryError) {
            chapterRoot.deleteRecursively()
            ImportResult.Error("Ran out of memory while processing \"$displayName\".")
        } catch (e: Exception) {
            chapterRoot.deleteRecursively()
            val detail = e.localizedMessage?.takeIf { it.isNotBlank() } ?: "Unexpected error"
            ImportResult.Error("Could not import \"$displayName\": $detail")
        } finally {
            stagingDir.deleteRecursively()
            tempFile.delete()
        }
    }

    suspend fun importGalleryImages(
        uris: List<Uri>,
        onProgress: (ImportProgress) -> Unit = {}
    ): ImportResult = withContext(Dispatchers.IO) {
        if (uris.isEmpty()) {
            return@withContext ImportResult.Error("No images selected.")
        }

        val chapterId = UUID.randomUUID().toString()
        val chapterRoot = File(context.filesDir, "chapters/$chapterId")
        val originalDir = File(chapterRoot, "original")

        try {
            originalDir.mkdirs()

            data class IndexedImage(val uri: Uri, val displayName: String, val index: Int)

            val items = uris.mapIndexed { idx, uri ->
                val name = resolveDisplayName(uri) ?: "page_${idx + 1}.jpg"
                IndexedImage(uri, name, idx)
            }

            // Sort naturally by filename when names are distinct; otherwise preserve picker order.
            val uniqueNames = items.map { it.displayName }.toSet()
            val orderedItems = if (uniqueNames.size == items.size) {
                items.sortedWith { a, b -> NaturalSort.compare(a.displayName, b.displayName) }
            } else {
                items
            }

            val savedFiles = mutableListOf<File>()
            val total = orderedItems.size

            orderedItems.forEachIndexed { idx, item ->
                onProgress(
                    ImportProgress(
                        status = "Copying images…",
                        currentPage = idx + 1,
                        totalPages = total
                    )
                )
                val ext = resolveImageExtension(item.uri, item.displayName)
                val outFile = File(originalDir, formatPageFilename(idx + 1, ext))
                copyUriToFile(item.uri, outFile)
                if (outFile.length() > 0L) {
                    savedFiles.add(outFile)
                } else {
                    outFile.delete()
                }
            }

            if (savedFiles.isEmpty()) {
                chapterRoot.deleteRecursively()
                return@withContext ImportResult.Error("Selected images could not be read.")
            }

            val dateStamp = SimpleDateFormat("MMM d, HH:mm", Locale.US).format(Date())
            val title = deriveGalleryTitle(orderedItems.first().displayName, dateStamp)

            val chapter = MangaChapter(
                id = chapterId,
                title = title,
                sourceType = SourceType.GALLERY,
                totalPages = savedFiles.size,
                translatedPages = 0,
                createdAt = System.currentTimeMillis(),
                coverPath = savedFiles.first().absolutePath
            )
            ImportResult.Success(chapter)
        } catch (e: Exception) {
            chapterRoot.deleteRecursively()
            ImportResult.Error("Could not import gallery images: ${e.localizedMessage ?: "Unknown error"}")
        }
    }

    private fun extractZipArchive(
        archiveFile: File,
        stagingDir: File,
        originalDir: File,
        onProgress: (ImportProgress) -> Unit
    ): List<File> {
        val stagingCanonical = stagingDir.canonicalPath
        val extractedEntries = mutableListOf<Pair<String, File>>()
        var count = 0

        ZipInputStream(BufferedInputStream(FileInputStream(archiveFile))).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val entryName = entry.name
                if (!entry.isDirectory && isSupportedImageEntry(entryName)) {
                    // Zip Slip prevention: verify canonical target remains inside stagingDir
                    val targetFile = File(stagingDir, entryName)
                    val targetCanonical = targetFile.canonicalPath
                    if (!targetCanonical.startsWith(stagingCanonical + File.separator)) {
                        throw SecurityException("Blocked unsafe archive entry path: $entryName")
                    }

                    targetFile.parentFile?.mkdirs()
                    FileOutputStream(targetFile).use { fos ->
                        zis.copyTo(fos)
                    }
                    if (targetFile.length() > 0L) {
                        count++
                        extractedEntries.add(entryName to targetFile)
                        onProgress(
                            ImportProgress(
                                status = "Extracting archive pages…",
                                currentPage = count
                            )
                        )
                    } else {
                        targetFile.delete()
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        return finalizeNaturallySortedPages(extractedEntries, originalDir)
    }

    private fun extractRarArchive(
        archiveFile: File,
        stagingDir: File,
        originalDir: File,
        onProgress: (ImportProgress) -> Unit
    ): List<File> {
        val stagingCanonical = stagingDir.canonicalPath
        val extractedEntries = mutableListOf<Pair<String, File>>()
        var count = 0

        try {
            FileInputStream(archiveFile).use { fis ->
                Archive(fis).use { archive ->
                    if (archive.isEncrypted) {
                        throw UnsupportedRar5ImportException("Encrypted RAR archive")
                    }
                    var header = archive.nextFileHeader()
                    while (header != null) {
                        val rawName = header.fileName.orEmpty().replace('\\', '/')
                        if (!header.isDirectory && !header.isEncrypted && isSupportedImageEntry(rawName)) {
                            // Path traversal / Rar Slip guard
                            val targetFile = File(stagingDir, rawName)
                            val targetCanonical = targetFile.canonicalPath
                            if (!targetCanonical.startsWith(stagingCanonical + File.separator)) {
                                throw SecurityException("Blocked unsafe RAR entry path: $rawName")
                            }

                            targetFile.parentFile?.mkdirs()
                            FileOutputStream(targetFile).use { fos ->
                                archive.extractFile(header, fos)
                            }
                            if (targetFile.length() > 0L) {
                                count++
                                extractedEntries.add(rawName to targetFile)
                                onProgress(
                                    ImportProgress(
                                        status = "Extracting RAR pages…",
                                        currentPage = count
                                    )
                                )
                            } else {
                                targetFile.delete()
                            }
                        }
                        header = archive.nextFileHeader()
                    }
                }
            }
        } catch (e: UnsupportedRarV5Exception) {
            throw UnsupportedRar5ImportException(e.message ?: "RAR5 not supported")
        } catch (e: RarException) {
            throw UnsupportedRar5ImportException(e.message ?: "Unsupported or corrupted RAR archive")
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            // junrar may throw RuntimeException / IOException on RAR5 or unsupported compression methods
            throw UnsupportedRar5ImportException(e.message ?: "Unsupported RAR archive")
        }

        return finalizeNaturallySortedPages(extractedEntries, originalDir)
    }

    private fun renderPdfPages(
        pdfFile: File,
        originalDir: File,
        onProgress: (ImportProgress) -> Unit
    ): List<File> {
        val renderedFiles = mutableListOf<File>()

        ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                val totalPages = renderer.pageCount
                for (pageIndex in 0 until totalPages) {
                    onProgress(
                        ImportProgress(
                            status = "Rendering PDF pages…",
                            currentPage = pageIndex + 1,
                            totalPages = totalPages
                        )
                    )
                    renderer.openPage(pageIndex).use { page ->
                        val srcW = page.width.coerceAtLeast(1)
                        val srcH = page.height.coerceAtLeast(1)
                        val maxSrc = max(srcW, srcH)

                        val scale = when {
                            maxSrc > MAX_PDF_DIMENSION -> MAX_PDF_DIMENSION.toFloat() / maxSrc.toFloat()
                            maxSrc < MIN_PDF_TARGET_DIMENSION ->
                                (MAX_PDF_DIMENSION.toFloat() / maxSrc.toFloat()).coerceAtMost(2.0f)
                            else -> 1.0f
                        }

                        val targetW = (srcW * scale).roundToInt().coerceIn(1, MAX_PDF_DIMENSION)
                        val targetH = (srcH * scale).roundToInt().coerceIn(1, MAX_PDF_DIMENSION)

                        val bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                        try {
                            val canvas = Canvas(bitmap)
                            canvas.drawColor(Color.WHITE)
                            page.render(
                                bitmap,
                                null,
                                null,
                                PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY
                            )

                            val outFile = File(originalDir, formatPageFilename(pageIndex + 1, "png"))
                            FileOutputStream(outFile).use { fos ->
                                bitmap.compress(Bitmap.CompressFormat.PNG, 95, fos)
                            }
                            renderedFiles.add(outFile)
                        } finally {
                            bitmap.recycle()
                        }
                    }
                }
            }
        }

        return renderedFiles
    }

    private fun finalizeNaturallySortedPages(
        entries: List<Pair<String, File>>,
        originalDir: File
    ): List<File> {
        val sorted = entries.sortedWith { a, b -> NaturalSort.compare(a.first, b.first) }
        val finalFiles = mutableListOf<File>()
        sorted.forEachIndexed { index, (relativeName, stagedFile) ->
            val ext = relativeName.substringAfterLast('.', "jpg").lowercase(Locale.US)
                .takeIf { it in SUPPORTED_IMAGE_EXTENSIONS } ?: "jpg"
            val destFile = File(originalDir, formatPageFilename(index + 1, ext))
            if (!stagedFile.renameTo(destFile)) {
                stagedFile.copyTo(destFile, overwrite = true)
                stagedFile.delete()
            }
            finalFiles.add(destFile)
        }
        return finalFiles
    }

    private fun isSupportedImageEntry(rawPath: String): Boolean {
        val normalized = rawPath.replace('\\', '/')
        val segments = normalized.split('/')
        if (segments.any { it.startsWith(".") || it.equals("__MACOSX", ignoreCase = true) }) {
            return false
        }
        val ext = normalized.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in SUPPORTED_IMAGE_EXTENSIONS
    }

    private fun detectSourceType(
        extension: String,
        mimeType: String,
        file: File
    ): SourceType? {
        return when (extension) {
            "cbz" -> SourceType.CBZ
            "zip" -> SourceType.ZIP
            "cbr" -> SourceType.CBR
            "rar" -> SourceType.RAR
            "pdf" -> SourceType.PDF
            else -> when {
                mimeType.contains("pdf") || hasMagicHeader(file, PDF_MAGIC) -> SourceType.PDF
                mimeType.contains("cbr") || mimeType.contains("rar") ||
                    hasMagicHeader(file, RAR5_MAGIC) || hasMagicHeader(file, RAR4_MAGIC) -> SourceType.RAR
                mimeType.contains("cbz") || mimeType.contains("zip") ||
                    hasMagicHeader(file, ZIP_MAGIC) -> SourceType.ZIP
                else -> null
            }
        }
    }

    private fun hasMagicHeader(file: File, expected: ByteArray): Boolean {
        if (!file.exists() || file.length() < expected.size) return false
        val buffer = ByteArray(expected.size)
        FileInputStream(file).use { fis ->
            val read = fis.read(buffer)
            if (read < expected.size) return false
        }
        return buffer.contentEquals(expected)
    }

    private fun copyUriToFile(uri: Uri, target: File) {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Unable to open selected file stream.")
        input.use { stream ->
            FileOutputStream(target).use { fos ->
                stream.copyTo(fos, bufferSize = 16 * 1024)
            }
        }
    }

    private fun resolveDisplayName(uri: Uri): String? {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    return cursor.getString(idx)
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun resolveImageExtension(uri: Uri, displayName: String): String {
        val fromName = displayName.substringAfterLast('.', "").lowercase(Locale.US)
        if (fromName in SUPPORTED_IMAGE_EXTENSIONS) return fromName

        val mime = context.contentResolver.getType(uri)
        val fromMime = mime?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
            ?.lowercase(Locale.US)
        if (fromMime in SUPPORTED_IMAGE_EXTENSIONS) return fromMime!!

        return "jpg"
    }

    private fun stripExtension(name: String): String {
        val dotIndex = name.lastIndexOf('.')
        return if (dotIndex > 0) name.substring(0, dotIndex) else name
    }

    private fun deriveGalleryTitle(firstFileName: String, dateStamp: String): String {
        val base = stripExtension(firstFileName)
            .replace(Regex("[_\\-\\s]*\\d+$"), "")
            .replace('_', ' ')
            .trim()
        return if (base.length >= 3 && !base.equals("IMG", ignoreCase = true) &&
            !base.equals("PXL", ignoreCase = true) && !base.equals("Screenshot", ignoreCase = true)
        ) {
            base
        } else {
            "Gallery Import • $dateStamp"
        }
    }

    private fun formatPageFilename(pageNumber: Int, extension: String): String =
        String.format(Locale.US, "page_%04d.%s", pageNumber, extension)

    private class UnsupportedRar5ImportException(message: String) : Exception(message)
}
