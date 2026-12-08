package com.example.data

import android.content.Context
import android.net.Uri
import java.io.BufferedOutputStream
import java.io.FileInputStream
import java.io.IOException
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface ExportResult {
    data class Success(val totalPackaged: Int, val translatedPackaged: Int) : ExportResult
    data class Error(val message: String) : ExportResult
}

/**
 * Packages a chapter's translated pages (falling back to original pages if untranslated)
 * in natural page order into a standard .cbz archive using ZipOutputStream.
 */
class ChapterExporter(private val context: Context) {

    suspend fun exportChapterToCbz(
        chapter: MangaChapter,
        outputUri: Uri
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
                    val sourceFile = if (page.isTranslated) {
                        translatedCount++
                        page.translatedFile
                    } else {
                        page.originalFile
                    }
                    val ext = sourceFile.extension.lowercase(Locale.US).ifBlank { "jpg" }
                    val entryName = String.format(Locale.US, "%04d.%s", idx + 1, ext)

                    zos.putNextEntry(ZipEntry(entryName))
                    FileInputStream(sourceFile).use { fis ->
                        fis.copyTo(zos, bufferSize = 16 * 1024)
                    }
                    zos.closeEntry()
                }
                zos.finish()
            }

            ExportResult.Success(
                totalPackaged = pages.size,
                translatedPackaged = translatedCount
            )
        } catch (e: Exception) {
            ExportResult.Error(
                "Could not export .cbz: ${e.localizedMessage ?: "Unexpected write error"}"
            )
        }
    }

    companion object {
        fun buildDefaultCbzFilename(chapterTitle: String): String {
            val sanitized = chapterTitle
                .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                .trim()
                .ifBlank { "KomaTL_Chapter" }
            return "$sanitized-EN.cbz"
        }
    }
}
