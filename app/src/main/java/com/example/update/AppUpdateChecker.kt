package com.example.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.BuildConfig
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class AppUpdateInfo(
    val latestVersion: String,
    val latestVersionCode: Int,
    val releaseNotes: String,
    val downloadUrl: String,
    val apkUrl: String,
    val isUpdateAvailable: Boolean
)

sealed interface UpdateCheckResult {
    data class UpdateAvailable(val info: AppUpdateInfo) : UpdateCheckResult
    data class UpToDate(val currentVersion: String, val latestVersion: String) : UpdateCheckResult
    data class Error(val message: String) : UpdateCheckResult
}

data class ApkDownloadProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val percent: Int
)

sealed interface ApkDownloadResult {
    data class Success(val apkFile: File) : ApkDownloadResult
    data class Error(val message: String) : ApkDownloadResult
}

/**
 * Live GitHub release update checker and direct in-app APK downloader/installer.
 * Downloads the signed release APK right inside KomaTL (no Chrome or GitHub redirect)
 * and launches Android's native Package Installer via FileProvider.
 */
class AppUpdateChecker {

    companion object {
        private const val REPO_SLUG = "debnathrahul18182112-lab/KomaTL"
        private const val GITHUB_CONTENTS_REMOTE_JSON_URL =
            "https://api.github.com/repos/$REPO_SLUG/contents/remote.json"
        private const val REMOTE_JSON_URL =
            "https://raw.githubusercontent.com/$REPO_SLUG/main/remote.json"
        private const val GITHUB_RELEASES_API_URL =
            "https://api.github.com/repos/$REPO_SLUG/releases/latest"
        private const val DEFAULT_RELEASES_URL =
            "https://github.com/$REPO_SLUG/releases/latest"
        private const val TIMEOUT_MS = 20_000
        private const val DOWNLOAD_READ_TIMEOUT_MS = 45_000
        private const val MAX_REDIRECTS = 8
        private const val UPDATES_CACHE_SUBDIR = "updates"
    }

    suspend fun checkForUpdates(): UpdateCheckResult = withContext(Dispatchers.IO) {
        val currentVersion = BuildConfig.VERSION_NAME
        val currentCode = BuildConfig.VERSION_CODE

        // Primary check: GitHub Contents API with raw media type (0-second instant freshness, zero CDN lag)
        val contentsOutcome = fetchRemoteJson(
            urlString = GITHUB_CONTENTS_REMOTE_JSON_URL,
            extraHeaders = mapOf(
                "Accept" to "application/vnd.github.raw+json",
                "Cache-Control" to "no-cache",
                "Pragma" to "no-cache",
                "User-Agent" to "Kana-Android"
            )
        )
        if (contentsOutcome != null) {
            val resolved = ensureDirectApkUrl(contentsOutcome)
            return@withContext evaluateUpdate(resolved, currentVersion, currentCode)
        }

        // Secondary fallback: raw.githubusercontent.com with cache-busting timestamp
        val rawOutcome = fetchRemoteJson(
            urlString = "$REMOTE_JSON_URL?t=${System.currentTimeMillis()}",
            extraHeaders = mapOf(
                "Accept" to "application/json",
                "Cache-Control" to "no-cache",
                "User-Agent" to "Kana-Android"
            )
        )
        if (rawOutcome != null) {
            val resolved = ensureDirectApkUrl(rawOutcome)
            return@withContext evaluateUpdate(resolved, currentVersion, currentCode)
        }

        // Tertiary fallback: GitHub Releases latest endpoint
        val githubOutcome = fetchGitHubLatestRelease()
        if (githubOutcome != null) {
            return@withContext evaluateUpdate(githubOutcome, currentVersion, currentCode)
        }

        UpdateCheckResult.Error(
            "Unable to reach update server. Check your internet connection and try again."
        )
    }

    /**
     * Streams the signed APK directly into app-private cache/updates/ while reporting progress.
     * Follows GitHub -> CDN redirects cleanly and verifies ZIP/APK magic bytes before returning.
     */
    suspend fun downloadApk(
        context: Context,
        updateInfo: AppUpdateInfo,
        onProgress: (ApkDownloadProgress) -> Unit
    ): ApkDownloadResult = withContext(Dispatchers.IO) {
        val candidateUrls = buildList {
            if (updateInfo.apkUrl.isNotBlank()) add(updateInfo.apkUrl.trim())
            val directFallback = buildDirectReleaseApkUrl(updateInfo.latestVersion)
            if (directFallback !in this) add(directFallback)
            // Also try querying GitHub Releases API live if both above fail
        }.toMutableList()

        val updatesDir = File(context.cacheDir, UPDATES_CACHE_SUBDIR).apply { mkdirs() }
        // Clean stale APKs before downloading
        updatesDir.listFiles()?.forEach { oldFile ->
            if (oldFile.isFile) oldFile.delete()
        }

        val safeVersion = updateInfo.latestVersion.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val targetFile = File(updatesDir, "Kana-v$safeVersion.apk")
        val tempFile = File(updatesDir, "Kana-v$safeVersion.apk.part")

        var lastError = "Could not download the update package."

        // First try known direct APK URLs; if none succeed, fetch live asset URL from GitHub API
        var triedGithubApi = false
        var idx = 0
        while (idx < candidateUrls.size) {
            ensureActive()
            val urlToTry = candidateUrls[idx]
            idx++

            val attempt = streamApkFromUrl(urlToTry, tempFile, onProgress)
            if (attempt == null) {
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
                lastError = attempt
            }

            if (idx >= candidateUrls.size && !triedGithubApi) {
                triedGithubApi = true
                val liveRelease = fetchGitHubLatestRelease()
                val liveApk = liveRelease?.apkUrl?.trim()
                if (!liveApk.isNullOrBlank() && liveApk !in candidateUrls) {
                    candidateUrls.add(liveApk)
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
                        ?: return@withContext "Update server returned an empty redirect."
                    redirects++
                    if (redirects > MAX_REDIRECTS) {
                        return@withContext "Too many redirects while downloading update."
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }

                if (code !in 200..299) {
                    return@withContext if (code == 404) {
                        "Release APK is still building on GitHub Actions (404). Please try again in a minute."
                    } else {
                        "Update download failed (HTTP $code)."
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

    private fun ensureDirectApkUrl(info: AppUpdateInfo): AppUpdateInfo {
        if (info.apkUrl.endsWith(".apk", ignoreCase = true)) {
            return info
        }
        // Check GitHub Releases API to find the exact uploaded .apk asset URL
        val liveRelease = fetchGitHubLatestRelease()
        val liveApk = liveRelease?.apkUrl?.takeIf { it.endsWith(".apk", ignoreCase = true) }
        val resolvedApk = liveApk ?: buildDirectReleaseApkUrl(info.latestVersion)
        return info.copy(apkUrl = resolvedApk)
    }

    private fun buildDirectReleaseApkUrl(version: String): String {
        val clean = version.trim().removePrefix("v")
        return "https://github.com/$REPO_SLUG/releases/download/v$clean/Kana-v$clean.apk"
    }

    private fun evaluateUpdate(
        info: AppUpdateInfo,
        currentVersion: String,
        currentCode: Int
    ): UpdateCheckResult {
        val newerByCode = info.latestVersionCode > 0 && info.latestVersionCode > currentCode
        val newerBySemVer = compareVersions(info.latestVersion, currentVersion) > 0
        val available = newerByCode || newerBySemVer

        return if (available) {
            UpdateCheckResult.UpdateAvailable(info.copy(isUpdateAvailable = true))
        } else {
            UpdateCheckResult.UpToDate(
                currentVersion = currentVersion,
                latestVersion = info.latestVersion
            )
        }
    }

    private fun fetchRemoteJson(
        urlString: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): AppUpdateInfo? {
        val body = httpGet(urlString, extraHeaders) ?: return null
        return try {
            val json = JSONObject(body)
            val latestVersion = json.optString("latestVersion", "").trim().removePrefix("v")
            if (latestVersion.isEmpty()) return null
            val latestCode = json.optInt("latestVersionCode", 0)
            val notes = json.optString("releaseNotes", "").trim()
            val downloadUrl = json.optString("downloadUrl", DEFAULT_RELEASES_URL)
                .trim()
                .ifEmpty { DEFAULT_RELEASES_URL }
            val explicitApkUrl = json.optString("apkUrl", "").trim()
            val apkUrl = when {
                explicitApkUrl.endsWith(".apk", ignoreCase = true) -> explicitApkUrl
                downloadUrl.endsWith(".apk", ignoreCase = true) -> downloadUrl
                else -> ""
            }

            AppUpdateInfo(
                latestVersion = latestVersion,
                latestVersionCode = latestCode,
                releaseNotes = notes,
                downloadUrl = downloadUrl,
                apkUrl = apkUrl,
                isUpdateAvailable = false
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchGitHubLatestRelease(): AppUpdateInfo? {
        val body = httpGet(
            GITHUB_RELEASES_API_URL,
            mapOf(
                "Accept" to "application/vnd.github+json",
                "Cache-Control" to "no-cache",
                "User-Agent" to "Kana-Android"
            )
        ) ?: return null
        return try {
            val json = JSONObject(body)
            val tagName = json.optString("tag_name", "").trim().removePrefix("v")
            if (tagName.isEmpty()) return null
            val notes = json.optString("body", "").trim()
            val htmlUrl = json.optString("html_url", DEFAULT_RELEASES_URL)
                .trim()
                .ifEmpty { DEFAULT_RELEASES_URL }

            var apkAssetUrl = ""
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    val url = asset.optString("browser_download_url", "").trim()
                    if (name.endsWith(".apk", ignoreCase = true) && url.isNotEmpty()) {
                        apkAssetUrl = url
                        break
                    }
                }
            }
            if (apkAssetUrl.isEmpty()) {
                apkAssetUrl = buildDirectReleaseApkUrl(tagName)
            }

            AppUpdateInfo(
                latestVersion = tagName,
                latestVersionCode = 0,
                releaseNotes = notes,
                downloadUrl = htmlUrl,
                apkUrl = apkAssetUrl,
                isUpdateAvailable = false
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun httpGet(
        urlString: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                useCaches = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", "Kana-Android")
                for ((header, value) in extraHeaders) {
                    setRequestProperty(header, value)
                }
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

    internal fun compareVersions(remote: String, local: String): Int {
        val remoteParts = remote.removePrefix("v").split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val localParts = local.removePrefix("v").split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val maxLen = maxOf(remoteParts.size, localParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val l = localParts.getOrElse(i) { 0 }
            if (r != l) return r.compareTo(l)
        }
        return 0
    }
}
