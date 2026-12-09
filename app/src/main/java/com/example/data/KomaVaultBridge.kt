package com.example.data

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.BuildConfig
import com.example.update.ApkDownloadProgress
import com.example.update.ApkDownloadResult
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

sealed interface KomaVaultOpenResult {
    data class OpenedInKomaVault(
        val chapterTitle: String,
        val translatedPages: Int,
        val totalPages: Int
    ) : KomaVaultOpenResult

    data class OpenedChooserFallback(
        val chapterTitle: String,
        val translatedPages: Int,
        val totalPages: Int
    ) : KomaVaultOpenResult

    data class NotInstalled(val chapter: MangaChapter) : KomaVaultOpenResult

    data class Error(val message: String) : KomaVaultOpenResult
}

/**
 * Outgoing 2-way companion bridge connecting KomaTL to KomaVault (com.rahuldebnath.komavault).
 *
 * - Packages a chapter's translated pages (falling back to originals for untranslated pages) into
 *   `<filesDir>/shared/<ChapterTitle>-EN.cbz`.
 * - Resolves a `content://` URI via `FileProvider.getUriForFile` (`${applicationId}.fileprovider`).
 * - Launches `com.rahuldebnath.komavault` directly via `ACTION_VIEW` / `ACTION_SEND` with
 *   `FLAG_GRANT_READ_URI_PERMISSION` and `application/zip`, falling back to `Intent.createChooser`
 *   when KomaVault is not installed.
 * - Also provides in-app KomaVault APK download & installation utilities.
 */
object KomaVaultBridge {

    const val KOMAVAULT_PACKAGE = "com.rahuldebnath.komavault"
    private const val KOMAVAULT_REPO_SLUG = "debnathrahul18182112-lab/KomaVault"
    const val KOMAVAULT_DIRECT_APK_URL =
        "https://github.com/$KOMAVAULT_REPO_SLUG/releases/latest/download/KomaVault-latest.apk"
    const val KOMAVAULT_RELEASES_URL =
        "https://github.com/$KOMAVAULT_REPO_SLUG/releases/latest"
    private const val KOMAVAULT_REMOTE_JSON_URL =
        "https://raw.githubusercontent.com/$KOMAVAULT_REPO_SLUG/main/remote.json"
    private const val KOMAVAULT_GITHUB_API_URL =
        "https://api.github.com/repos/$KOMAVAULT_REPO_SLUG/releases/latest"

    private const val SHARED_FILES_SUBDIR = "shared"
    private const val UPDATES_CACHE_SUBDIR = "updates"
    private const val TIMEOUT_MS = 20_000
    private const val DOWNLOAD_READ_TIMEOUT_MS = 45_000
    private const val MAX_REDIRECTS = 8
    private const val MAX_SHARED_ARCHIVE_FILES = 3

    fun isKomaVaultInstalled(context: Context): Boolean {
        val pm = context.packageManager
        val foundByPackageInfo = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(KOMAVAULT_PACKAGE, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(KOMAVAULT_PACKAGE, 0)
            }
            true
        } catch (_: Exception) {
            false
        }
        if (foundByPackageInfo) return true
        return try {
            pm.getLaunchIntentForPackage(KOMAVAULT_PACKAGE) != null
        } catch (_: Exception) {
            false
        }
    }

    suspend fun openChapterInKomaVault(
        context: Context,
        chapter: MangaChapter,
        onProgress: (ExportProgress) -> Unit = {}
    ): KomaVaultOpenResult = withContext(Dispatchers.IO) {
        try {
            val repo = ChapterRepository(context)
            val pages = repo.getChapterPages(chapter.id)
            if (pages.isEmpty()) {
                return@withContext KomaVaultOpenResult.Error(
                    "No pages found for \"${chapter.title}\"."
                )
            }

            // Package into <filesDir>/shared/<ChapterTitle>-EN.cbz
            val sharedDir = File(context.filesDir, SHARED_FILES_SUBDIR).apply { mkdirs() }
            pruneOldSharedArchives(sharedDir)

            val safeName = sanitizeTitle(chapter.title)
            val targetCbz = File(sharedDir, "$safeName-EN.cbz")
            val tempCbz = File(sharedDir, "$safeName-EN.cbz.part")

            var translatedCount = 0
            ZipOutputStream(BufferedOutputStream(FileOutputStream(tempCbz))).use { zos ->
                pages.forEachIndexed { idx, page ->
                    ensureActive()
                    onProgress(
                        ExportProgress(
                            status = "Packaging page ${idx + 1} of ${pages.size} for KomaVault…",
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
                    val entryName = String.format(Locale.US, "%04d.%s", idx + 1, ext)

                    zos.putNextEntry(ZipEntry(entryName))
                    FileInputStream(sourceFile).use { fis ->
                        fis.copyTo(zos, bufferSize = 16 * 1024)
                    }
                    zos.closeEntry()
                }
                zos.finish()
            }

            if (targetCbz.exists()) targetCbz.delete()
            if (!tempCbz.renameTo(targetCbz)) {
                tempCbz.copyTo(targetCbz, overwrite = true)
                tempCbz.delete()
            }

            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                targetCbz
            )

            val komaVaultInstalled = isKomaVaultInstalled(context)
            if (komaVaultInstalled) {
                context.grantUriPermission(
                    KOMAVAULT_PACKAGE,
                    contentUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )

                val launchedDirectly = withContext(Dispatchers.Main) {
                    launchKomaVaultViewIntent(context, contentUri, "application/zip", chapter.title) ||
                        launchKomaVaultViewIntent(context, contentUri, "application/x-cbz", chapter.title) ||
                        launchKomaVaultViewIntent(context, contentUri, "application/vnd.comicbook+zip", chapter.title) ||
                        launchKomaVaultSendIntent(context, contentUri, "application/zip", chapter.title)
                }

                if (launchedDirectly) {
                    return@withContext KomaVaultOpenResult.OpenedInKomaVault(
                        chapterTitle = chapter.title,
                        translatedPages = translatedCount,
                        totalPages = pages.size
                    )
                }
            }

            // Fallback to system chooser when KomaVault is not installed (or could not accept direct handoff)
            val chooserLaunched = withContext(Dispatchers.Main) {
                launchSystemChooserFallback(context, contentUri, chapter.title)
            }

            if (chooserLaunched) {
                KomaVaultOpenResult.OpenedChooserFallback(
                    chapterTitle = chapter.title,
                    translatedPages = translatedCount,
                    totalPages = pages.size
                )
            } else {
                KomaVaultOpenResult.NotInstalled(chapter)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            KomaVaultOpenResult.Error(
                "Could not open in KomaVault: ${e.localizedMessage ?: "Unexpected error"}"
            )
        }
    }

    private fun launchKomaVaultViewIntent(
        context: Context,
        contentUri: Uri,
        mimeType: String,
        chapterTitle: String
    ): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, mimeType)
                setPackage(KOMAVAULT_PACKAGE)
                putExtra("chapter_title", chapterTitle)
                clipData = ClipData.newRawUri(chapterTitle, contentUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun launchKomaVaultSendIntent(
        context: Context,
        contentUri: Uri,
        mimeType: String,
        chapterTitle: String
    ): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                setPackage(KOMAVAULT_PACKAGE)
                putExtra(Intent.EXTRA_STREAM, contentUri)
                putExtra(Intent.EXTRA_TITLE, chapterTitle)
                putExtra("chapter_title", chapterTitle)
                clipData = ClipData.newRawUri(chapterTitle, contentUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun launchSystemChooserFallback(
        context: Context,
        contentUri: Uri,
        chapterTitle: String
    ): Boolean {
        return try {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, contentUri)
                putExtra(Intent.EXTRA_TITLE, "$chapterTitle-EN.cbz")
                putExtra("chapter_title", chapterTitle)
                clipData = ClipData.newRawUri(chapterTitle, contentUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(shareIntent, "Open \"$chapterTitle\" in a manga reader").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(chooser)
            true
        } catch (_: Exception) {
            false
        }
    }

    suspend fun downloadKomaVaultApk(
        context: Context,
        onProgress: (ApkDownloadProgress) -> Unit
    ): ApkDownloadResult = withContext(Dispatchers.IO) {
        val candidateUrls = mutableListOf(KOMAVAULT_DIRECT_APK_URL)

        val updatesDir = File(context.cacheDir, UPDATES_CACHE_SUBDIR).apply { mkdirs() }
        val targetFile = File(updatesDir, "KomaVault-latest.apk")
        val tempFile = File(updatesDir, "KomaVault-latest.apk.part")

        var lastError = "Could not download KomaVault APK."
        var triedDynamicLookup = false
        var idx = 0

        while (idx < candidateUrls.size) {
            ensureActive()
            val urlToTry = candidateUrls[idx]
            idx++

            val errorMsg = streamApkFromUrl(urlToTry, tempFile, onProgress)
            if (errorMsg == null) {
                if (tempFile.exists() && isValidApkFile(tempFile)) {
                    if (targetFile.exists()) targetFile.delete()
                    if (tempFile.renameTo(targetFile)) {
                        return@withContext ApkDownloadResult.Success(targetFile)
                    } else {
                        tempFile.copyTo(targetFile, overwrite = true)
                        tempFile.delete()
                        return@withContext ApkDownloadResult.Success(targetFile)
                    }
                } else {
                    tempFile.delete()
                    lastError = "Downloaded file was not a valid Android APK package."
                }
            } else {
                tempFile.delete()
                lastError = errorMsg
            }

            if (idx >= candidateUrls.size && !triedDynamicLookup) {
                triedDynamicLookup = true
                resolveLiveApkUrls().forEach { extraUrl ->
                    if (extraUrl !in candidateUrls) {
                        candidateUrls.add(extraUrl)
                    }
                }
            }
        }

        ApkDownloadResult.Error(lastError)
    }

    fun canRequestPackageInstalls(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun createUnknownSourcesIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            )
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS)
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File): Boolean {
        if (!apkFile.exists() || apkFile.length() == 0L) return false
        return try {
            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(installIntent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun openReleasesInBrowser(context: Context) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(KOMAVAULT_RELEASES_URL)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            // No browser available
        }
    }

    private fun resolveLiveApkUrls(): List<String> {
        val urls = mutableListOf<String>()
        httpGet("$KOMAVAULT_REMOTE_JSON_URL?t=${System.currentTimeMillis()}")?.let { body ->
            runCatching {
                val json = JSONObject(body)
                val apkUrl = json.optString("apkUrl", "").trim()
                val downloadUrl = json.optString("downloadUrl", "").trim()
                if (apkUrl.endsWith(".apk", ignoreCase = true)) urls.add(apkUrl)
                if (downloadUrl.endsWith(".apk", ignoreCase = true) && downloadUrl !in urls) {
                    urls.add(downloadUrl)
                }
            }
        }
        httpGet(KOMAVAULT_GITHUB_API_URL)?.let { body ->
            runCatching {
                val json = JSONObject(body)
                val assets = json.optJSONArray("assets") ?: return@runCatching
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    val url = asset.optString("browser_download_url", "").trim()
                    if (name.endsWith(".apk", ignoreCase = true) && url.isNotEmpty() && url !in urls) {
                        urls.add(url)
                    }
                }
            }
        }
        return urls
    }

    private suspend fun streamApkFromUrl(
        initialUrl: String,
        destFile: File,
        onProgress: (ApkDownloadProgress) -> Unit
    ): String? = withContext(Dispatchers.IO) {
        var currentUrl = initialUrl
        var connection: HttpURLConnection? = null
        try {
            var redirects = 0
            while (true) {
                ensureActive()
                connection?.disconnect()
                connection = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = TIMEOUT_MS
                    readTimeout = DOWNLOAD_READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    useCaches = false
                    setRequestProperty("Accept", "application/octet-stream, */*")
                    setRequestProperty("User-Agent", "KomaTL-Android/${BuildConfig.VERSION_NAME}")
                }

                val code = connection.responseCode
                if (code in listOf(
                        HttpURLConnection.HTTP_MOVED_PERM,
                        HttpURLConnection.HTTP_MOVED_TEMP,
                        HttpURLConnection.HTTP_SEE_OTHER,
                        307,
                        308
                    )
                ) {
                    val location = connection.getHeaderField("Location")
                        ?: return@withContext "Download server returned an empty redirect."
                    redirects++
                    if (redirects > MAX_REDIRECTS) {
                        return@withContext "Too many redirects while downloading KomaVault."
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }

                if (code !in 200..299) {
                    return@withContext if (code == 404) {
                        "KomaVault release APK was not found (HTTP 404). Try GitHub Releases below."
                    } else {
                        "Download failed (HTTP $code)."
                    }
                }
                break
            }

            val conn = connection ?: return@withContext "Connection unavailable."
            val totalBytes = conn.contentLengthLong.coerceAtLeast(-1L)
            var downloaded = 0L
            var lastReportedBytes = -1L

            BufferedInputStream(conn.inputStream, 32 * 1024).use { input ->
                FileOutputStream(destFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read

                        if (downloaded - lastReportedBytes >= 64 * 1024 ||
                            (totalBytes > 0 && downloaded >= totalBytes)
                        ) {
                            lastReportedBytes = downloaded
                            val pct = if (totalBytes > 0) {
                                ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            } else {
                                -1
                            }
                            onProgress(ApkDownloadProgress(downloaded, totalBytes, pct))
                        }
                    }
                    output.flush()
                }
            }

            onProgress(
                ApkDownloadProgress(
                    downloadedBytes = downloaded,
                    totalBytes = if (totalBytes > 0) totalBytes else downloaded,
                    percent = 100
                )
            )
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "Download interrupted: ${e.localizedMessage ?: "Network error"}"
        } finally {
            connection?.disconnect()
        }
    }

    private fun httpGet(urlString: String): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                useCaches = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "KomaTL-Android/${BuildConfig.VERSION_NAME}")
            }
            if (connection.responseCode !in 200..299) return null
            BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8)).use {
                it.readText()
            }
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun isValidApkFile(file: File): Boolean {
        if (!file.exists() || file.length() < 100_000L) return false
        return try {
            file.inputStream().use { input ->
                val header = ByteArray(4)
                val read = input.read(header)
                read == 4 &&
                    header[0] == 0x50.toByte() &&
                    header[1] == 0x4B.toByte() &&
                    header[2] == 0x03.toByte() &&
                    header[3] == 0x04.toByte()
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun pruneOldSharedArchives(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }
            ?: return
        files.drop(MAX_SHARED_ARCHIVE_FILES).forEach { old ->
            runCatching { old.delete() }
        }
    }

    private fun sanitizeTitle(raw: String): String {
        return raw
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(64)
            .ifBlank { "KomaTL_Chapter" }
    }
}
