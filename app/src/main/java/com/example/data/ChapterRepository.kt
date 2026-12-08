package com.example.data

import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class LibraryIndexState(
    val chapters: List<MangaChapter> = emptyList(),
    val queuedChapterIds: List<String> = emptyList()
)

data class MangaPageItem(
    val pageIndex: Int,
    val originalFile: File,
    val translatedFile: File,
    val isTranslated: Boolean
)

/**
 * Lightweight JSON-backed local repository persisted in app-private filesDir/chapters_index.json.
 * Uses atomic temp-file swap to avoid index corruption.
 */
class ChapterRepository(private val context: Context) {

    private val indexFile: File
        get() = File(context.filesDir, "chapters_index.json")

    companion object {
        private val indexMutex = Mutex()

        fun originalDir(context: Context, chapterId: String): File =
            File(context.filesDir, "chapters/$chapterId/original")

        fun translatedDir(context: Context, chapterId: String): File =
            File(context.filesDir, "chapters/$chapterId/translated")

        fun translatedFileForOriginal(context: Context, chapterId: String, originalFile: File): File {
            val baseName = originalFile.nameWithoutExtension
            return File(translatedDir(context, chapterId), "$baseName.jpg")
        }
    }

    suspend fun loadIndex(): LibraryIndexState = indexMutex.withLock {
        withContext(Dispatchers.IO) {
            val loaded = readIndexUnsafe()
            var changed = false
            val synced = loaded.chapters.map { chapter ->
                val actualTranslated = countTranslatedPagesUnsafe(chapter.id)
                val actualTotal = listOriginalFilesUnsafe(chapter.id).size.let { if (it > 0) it else chapter.totalPages }
                if (actualTranslated != chapter.translatedPages || actualTotal != chapter.totalPages) {
                    changed = true
                    chapter.copy(
                        totalPages = actualTotal,
                        translatedPages = actualTranslated.coerceAtMost(actualTotal)
                    )
                } else {
                    chapter
                }
            }
            val finalState = loaded.copy(chapters = synced)
            if (changed) {
                writeIndexUnsafe(finalState)
            }
            finalState
        }
    }

    suspend fun getChapterPages(chapterId: String): List<MangaPageItem> = withContext(Dispatchers.IO) {
        val originals = listOriginalFilesUnsafe(chapterId)
        originals.mapIndexed { idx, original ->
            val translated = translatedFileForOriginal(context, chapterId, original)
            val exists = translated.exists() && translated.length() > 0L
            MangaPageItem(
                pageIndex = idx,
                originalFile = original,
                translatedFile = translated,
                isTranslated = exists
            )
        }
    }

    suspend fun addChapter(chapter: MangaChapter): LibraryIndexState = indexMutex.withLock {
        withContext(Dispatchers.IO) {
            val current = readIndexUnsafe()
            val updatedChapters = listOf(chapter) + current.chapters.filterNot { it.id == chapter.id }
            val next = current.copy(chapters = updatedChapters)
            writeIndexUnsafe(next)
            next
        }
    }

    suspend fun updateTranslatedCount(chapterId: String, translatedPages: Int): LibraryIndexState =
        indexMutex.withLock {
            withContext(Dispatchers.IO) {
                val current = readIndexUnsafe()
                val updatedChapters = current.chapters.map { ch ->
                    if (ch.id == chapterId) {
                        ch.copy(translatedPages = translatedPages.coerceIn(0, ch.totalPages))
                    } else {
                        ch
                    }
                }
                val next = current.copy(chapters = updatedChapters)
                writeIndexUnsafe(next)
                next
            }
        }

    suspend fun deleteChapter(chapterId: String): LibraryIndexState = indexMutex.withLock {
        withContext(Dispatchers.IO) {
            val current = readIndexUnsafe()
            val updatedChapters = current.chapters.filterNot { it.id == chapterId }
            val updatedQueue = current.queuedChapterIds.filterNot { it == chapterId }
            val next = LibraryIndexState(chapters = updatedChapters, queuedChapterIds = updatedQueue)
            writeIndexUnsafe(next)

            val chapterDir = File(context.filesDir, "chapters/$chapterId")
            if (chapterDir.exists()) {
                chapterDir.deleteRecursively()
            }
            next
        }
    }

    suspend fun enqueueChapter(chapterId: String): LibraryIndexState = indexMutex.withLock {
        withContext(Dispatchers.IO) {
            val current = readIndexUnsafe()
            val existsInLibrary = current.chapters.any { it.id == chapterId }
            if (!existsInLibrary || chapterId in current.queuedChapterIds) {
                return@withContext current
            }
            val next = current.copy(queuedChapterIds = current.queuedChapterIds + chapterId)
            writeIndexUnsafe(next)
            next
        }
    }

    suspend fun removeFromQueue(chapterId: String): LibraryIndexState = indexMutex.withLock {
        withContext(Dispatchers.IO) {
            val current = readIndexUnsafe()
            if (chapterId !in current.queuedChapterIds) return@withContext current
            val next = current.copy(queuedChapterIds = current.queuedChapterIds.filterNot { it == chapterId })
            writeIndexUnsafe(next)
            next
        }
    }

    suspend fun toggleQueueChapter(chapterId: String): LibraryIndexState = indexMutex.withLock {
        withContext(Dispatchers.IO) {
            val current = readIndexUnsafe()
            val existsInLibrary = current.chapters.any { it.id == chapterId }
            if (!existsInLibrary) return@withContext current

            val updatedQueue = if (chapterId in current.queuedChapterIds) {
                current.queuedChapterIds.filterNot { it == chapterId }
            } else {
                current.queuedChapterIds + chapterId
            }
            val next = current.copy(queuedChapterIds = updatedQueue)
            writeIndexUnsafe(next)
            next
        }
    }

    suspend fun moveQueuedChapter(chapterId: String, delta: Int): LibraryIndexState = indexMutex.withLock {
        withContext(Dispatchers.IO) {
            val current = readIndexUnsafe()
            val list = current.queuedChapterIds.toMutableList()
            val index = list.indexOf(chapterId)
            val target = index + delta
            if (index == -1 || target !in list.indices) return@withContext current

            val moved = list.removeAt(index)
            list.add(target, moved)
            val next = current.copy(queuedChapterIds = list)
            writeIndexUnsafe(next)
            next
        }
    }

    suspend fun clearQueue(): LibraryIndexState = indexMutex.withLock {
        withContext(Dispatchers.IO) {
            val current = readIndexUnsafe()
            val next = current.copy(queuedChapterIds = emptyList())
            writeIndexUnsafe(next)
            next
        }
    }

    private fun listOriginalFilesUnsafe(chapterId: String): List<File> {
        val dir = originalDir(context, chapterId)
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.filter { it.isFile && it.length() > 0L }
            ?.sortedWith { a, b -> NaturalSort.compare(a.name, b.name) }
            .orEmpty()
    }

    private fun countTranslatedPagesUnsafe(chapterId: String): Int {
        val originals = listOriginalFilesUnsafe(chapterId)
        if (originals.isEmpty()) return 0
        return originals.count { orig ->
            val tr = translatedFileForOriginal(context, chapterId, orig)
            tr.exists() && tr.length() > 0L
        }
    }

    private fun readIndexUnsafe(): LibraryIndexState {
        if (!indexFile.exists()) return LibraryIndexState()
        return try {
            val raw = indexFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) return LibraryIndexState()
            val root = JSONObject(raw)

            val chaptersArr = root.optJSONArray("chapters") ?: JSONArray()
            val chapters = buildList {
                for (i in 0 until chaptersArr.length()) {
                    val obj = chaptersArr.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    if (id.isBlank()) continue
                    add(
                        MangaChapter(
                            id = id,
                            title = obj.optString("title", "Untitled Chapter"),
                            sourceType = SourceType.fromStored(obj.optString("sourceType", "ZIP")),
                            totalPages = obj.optInt("totalPages", 0),
                            translatedPages = obj.optInt("translatedPages", 0),
                            createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                            coverPath = obj.optString("coverPath", "")
                        )
                    )
                }
            }

            val validIds = chapters.map { it.id }.toSet()
            val queueArr = root.optJSONArray("queuedChapterIds") ?: JSONArray()
            val queueIds = buildList {
                for (i in 0 until queueArr.length()) {
                    val id = queueArr.optString(i)
                    if (id in validIds && id !in this) {
                        add(id)
                    }
                }
            }

            LibraryIndexState(chapters = chapters, queuedChapterIds = queueIds)
        } catch (_: Exception) {
            LibraryIndexState()
        }
    }

    private fun writeIndexUnsafe(state: LibraryIndexState) {
        val chaptersArr = JSONArray()
        state.chapters.forEach { chapter ->
            chaptersArr.put(
                JSONObject().apply {
                    put("id", chapter.id)
                    put("title", chapter.title)
                    put("sourceType", chapter.sourceType.name)
                    put("totalPages", chapter.totalPages)
                    put("translatedPages", chapter.translatedPages)
                    put("createdAt", chapter.createdAt)
                    put("coverPath", chapter.coverPath)
                }
            )
        }

        val queueArr = JSONArray()
        state.queuedChapterIds.forEach { queueArr.put(it) }

        val root = JSONObject().apply {
            put("version", 1)
            put("chapters", chaptersArr)
            put("queuedChapterIds", queueArr)
        }

        val tempFile = File(context.filesDir, "chapters_index.json.tmp")
        tempFile.writeText(root.toString(2), Charsets.UTF_8)
        if (!tempFile.renameTo(indexFile)) {
            tempFile.copyTo(indexFile, overwrite = true)
            tempFile.delete()
        }
    }
}
