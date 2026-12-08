package com.example.update

import com.example.BuildConfig
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class AppUpdateInfo(
    val latestVersion: String,
    val latestVersionCode: Int,
    val releaseNotes: String,
    val downloadUrl: String,
    val isUpdateAvailable: Boolean
)

sealed interface UpdateCheckResult {
    data class UpdateAvailable(val info: AppUpdateInfo) : UpdateCheckResult
    data class UpToDate(val currentVersion: String, val latestVersion: String) : UpdateCheckResult
    data class Error(val message: String) : UpdateCheckResult
}

/**
 * Live GitHub release update checker using standard HttpURLConnection and org.json.
 * Checks repo-root remote.json first, falling back to GitHub Releases API if needed.
 */
class AppUpdateChecker {

    companion object {
        private const val REMOTE_JSON_URL =
            "https://raw.githubusercontent.com/debnathrahul18182112-lab/KomaTL/main/remote.json"
        private const val GITHUB_RELEASES_API_URL =
            "https://api.github.com/repos/debnathrahul18182112-lab/KomaTL/releases/latest"
        private const val DEFAULT_RELEASES_URL =
            "https://github.com/debnathrahul18182112-lab/KomaTL/releases/latest"
        private const val TIMEOUT_MS = 15_000
    }

    suspend fun checkForUpdates(): UpdateCheckResult = withContext(Dispatchers.IO) {
        val currentVersion = BuildConfig.VERSION_NAME
        val currentCode = BuildConfig.VERSION_CODE

        // Primary check: repo-root remote.json (with cache-busting query param)
        val remoteOutcome = fetchRemoteJson("$REMOTE_JSON_URL?t=${System.currentTimeMillis()}")
        if (remoteOutcome != null) {
            return@withContext evaluateUpdate(remoteOutcome, currentVersion, currentCode)
        }

        // Secondary fallback: GitHub Releases latest endpoint
        val githubOutcome = fetchGitHubLatestRelease()
        if (githubOutcome != null) {
            return@withContext evaluateUpdate(githubOutcome, currentVersion, currentCode)
        }

        UpdateCheckResult.Error(
            "Unable to reach update server. Check your internet connection and try again."
        )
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

    private fun fetchRemoteJson(urlString: String): AppUpdateInfo? {
        val body = httpGet(urlString) ?: return null
        return try {
            val json = JSONObject(body)
            val latestVersion = json.optString("latestVersion", "").trim().removePrefix("v")
            if (latestVersion.isEmpty()) return null
            val latestCode = json.optInt("latestVersionCode", 0)
            val notes = json.optString("releaseNotes", "").trim()
            val downloadUrl = json.optString("downloadUrl", DEFAULT_RELEASES_URL)
                .trim()
                .ifEmpty { DEFAULT_RELEASES_URL }

            AppUpdateInfo(
                latestVersion = latestVersion,
                latestVersionCode = latestCode,
                releaseNotes = notes,
                downloadUrl = downloadUrl,
                isUpdateAvailable = false
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchGitHubLatestRelease(): AppUpdateInfo? {
        val body = httpGet(GITHUB_RELEASES_API_URL) ?: return null
        return try {
            val json = JSONObject(body)
            val tagName = json.optString("tag_name", "").trim().removePrefix("v")
            if (tagName.isEmpty()) return null
            val notes = json.optString("body", "").trim()
            val htmlUrl = json.optString("html_url", DEFAULT_RELEASES_URL)
                .trim()
                .ifEmpty { DEFAULT_RELEASES_URL }

            AppUpdateInfo(
                latestVersion = tagName,
                latestVersionCode = 0,
                releaseNotes = notes,
                downloadUrl = htmlUrl,
                isUpdateAvailable = false
            )
        } catch (_: Exception) {
            null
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
