package com.example.data

import com.example.BuildConfig
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class SharedGistPushOutcome(
    val gistId: String,
    val syncedAt: Long,
    val chaptersSynced: Int,
    val preservedKomaVaultKeys: Boolean,
    val message: String
)

data class SharedGistPullOutcome(
    val syncedEmail: String?,
    val modelPresetId: String?,
    val customModelId: String?,
    val translateSfx: Boolean?,
    val autoRetryRateLimit: Boolean?,
    val komaTlChaptersInCloud: Int,
    val komaVaultComicsInCloud: Int,
    val komaVaultSitesInCloud: Int,
    val syncedAt: Long
)

/**
 * Non-destructive Private GitHub Gist Sync shared with KomaVault.
 *
 * When pushing to an existing Gist, ALWAYS fetches the current Gist JSON first and merges
 * KomaTL's `komatl_chapters` and `komatl_updated_at` (plus `komatl_preferences`) into the existing
 * JSON object WITHOUT overwriting any KomaVault keys (`comics`, `history`, `koma_vault`,
 * `savedSites`, `webHistory`, `localProgress`, `blockedDomains`, etc.).
 */
class SharedGistSyncService {

    companion object {
        const val KOMAVAULT_BACKUP_FILENAME = "komavault_backup.json"
        const val KOMATL_SYNC_FILENAME = "komatl_sync.json"
        private const val TIMEOUT_MS = 18_000
    }

    suspend fun pushToSharedGist(
        token: String,
        existingGistId: String,
        settings: AppSettings,
        chapters: List<MangaChapter>
    ): Result<SharedGistPushOutcome> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanToken = token.trim()
            if (cleanToken.isEmpty()) {
                throw IllegalArgumentException("GitHub Personal Access Token (gist scope) is required.")
            }

            val now = System.currentTimeMillis()
            val cleanGistId = existingGistId.trim().replace(Regex("[^A-Za-z0-9_-]"), "")
            val isPatch = cleanGistId.isNotEmpty()

            // 1. ALWAYS fetch existing Gist JSON first before patching so KomaVault's keys are preserved 100%
            var targetFilename = KOMAVAULT_BACKUP_FILENAME
            var mergedRootJson = JSONObject()
            var preservedExistingKeys = false

            if (isPatch) {
                val existingGistBody = executeGithubRequest(
                    urlString = "https://api.github.com/gists/$cleanGistId",
                    method = "GET",
                    token = cleanToken,
                    jsonBody = null
                )
                val existingGistObj = JSONObject(existingGistBody)
                val existingFiles = existingGistObj.optJSONObject("files")
                if (existingFiles != null) {
                    val existingTargetName = resolvePrimarySharedFilename(existingFiles)
                    if (existingTargetName != null) {
                        targetFilename = existingTargetName
                        val rawContent = existingFiles.optJSONObject(existingTargetName)
                            ?.optString("content", "")
                            .orEmpty()
                        if (rawContent.isNotBlank()) {
                            mergedRootJson = runCatching { JSONObject(rawContent) }
                                .getOrElse { JSONObject() }
                            preservedExistingKeys = mergedRootJson.length() > 0
                        }
                    }
                }
            }

            // 2. Non-destructively merge KomaTL keys onto the existing JSON object
            val chaptersArray = buildChaptersArray(chapters)
            val prefsObj = buildPreferencesObject(settings)

            mergedRootJson.put("komatl_chapters", chaptersArray)
            mergedRootJson.put("komatl_updated_at", now)
            mergedRootJson.put("komatl_app_version", BuildConfig.VERSION_NAME)
            if (settings.signedInEmail.isNotBlank()) {
                mergedRootJson.put("komatl_account_email", settings.signedInEmail)
            }
            mergedRootJson.put("komatl_preferences", prefsObj)

            val filesObj = JSONObject().apply {
                put(
                    targetFilename,
                    JSONObject().apply {
                        put("content", mergedRootJson.toString(2))
                    }
                )
            }

            val requestBody = JSONObject().apply {
                if (!isPatch) {
                    put("description", "KomaVault & KomaTL Shared Private Cloud Sync")
                    put("public", false)
                }
                put("files", filesObj)
            }

            val endpoint = if (isPatch) {
                "https://api.github.com/gists/$cleanGistId"
            } else {
                "https://api.github.com/gists"
            }

            val responseBody = executeGithubRequest(
                urlString = endpoint,
                method = if (isPatch) "PATCH" else "POST",
                token = cleanToken,
                jsonBody = requestBody.toString()
            )

            val respJson = JSONObject(responseBody)
            val returnedId = respJson.optString("id", cleanGistId).ifBlank { cleanGistId }

            SharedGistPushOutcome(
                gistId = returnedId,
                syncedAt = now,
                chaptersSynced = chapters.size,
                preservedKomaVaultKeys = preservedExistingKeys,
                message = if (isPatch) {
                    "Merged KomaTL into shared Gist"
                } else {
                    "Created shared private Gist backup"
                }
            )
        }
    }

    suspend fun pullFromSharedGist(
        token: String,
        gistId: String
    ): Result<SharedGistPullOutcome> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanToken = token.trim()
            val cleanGistId = gistId.trim().replace(Regex("[^A-Za-z0-9_-]"), "")
            if (cleanToken.isEmpty() || cleanGistId.isEmpty()) {
                throw IllegalArgumentException("Both GitHub Token and Gist ID are required to pull.")
            }

            val responseBody = executeGithubRequest(
                urlString = "https://api.github.com/gists/$cleanGistId",
                method = "GET",
                token = cleanToken,
                jsonBody = null
            )

            val root = JSONObject(responseBody)
            val files = root.optJSONObject("files")
                ?: throw IOException("Gist contains no files.")

            var syncedEmail: String? = null
            var modelPresetId: String? = null
            var customModelId: String? = null
            var translateSfx: Boolean? = null
            var autoRetryRateLimit: Boolean? = null
            var komaTlChaptersInCloud = 0
            var komaVaultComics = 0
            var komaVaultSites = 0
            var foundAnyJson = false

            // Inspect primary merged file first (komavault_backup.json or first JSON file), plus legacy komatl_sync.json
            val candidateNames = buildList {
                resolvePrimarySharedFilename(files)?.let { add(it) }
                if (files.has(KOMATL_SYNC_FILENAME) && KOMATL_SYNC_FILENAME !in this) {
                    add(KOMATL_SYNC_FILENAME)
                }
            }

            for (name in candidateNames) {
                val content = files.optJSONObject(name)?.optString("content", "").orEmpty()
                if (content.isBlank()) continue
                val data = runCatching { JSONObject(content) }.getOrNull() ?: continue
                foundAnyJson = true

                // Read KomaTL merged keys (support both new merged keys and legacy komatl_sync.json keys)
                if (syncedEmail == null) {
                    syncedEmail = data.optString("komatl_account_email", "")
                        .ifBlank { data.optString("accountEmail", "") }
                        .takeIf { it.isNotBlank() }
                }

                val prefsObj = data.optJSONObject("komatl_preferences") ?: data.optJSONObject("preferences")
                if (prefsObj != null && modelPresetId == null) {
                    modelPresetId = prefsObj.optString("modelPreset", "").takeIf { it.isNotBlank() }
                    customModelId = prefsObj.optString("customModelId", "")
                    if (prefsObj.has("translateSfx")) {
                        translateSfx = prefsObj.optBoolean("translateSfx", true)
                    }
                    if (prefsObj.has("autoRetryRateLimit")) {
                        autoRetryRateLimit = prefsObj.optBoolean("autoRetryRateLimit", true)
                    }
                }

                val chaptersArr = data.optJSONArray("komatl_chapters") ?: data.optJSONArray("chapters")
                if (chaptersArr != null && komaTlChaptersInCloud == 0) {
                    komaTlChaptersInCloud = chaptersArr.length()
                }

                // Read KomaVault keys non-destructively for sync status summary
                val kvComicsCount = data.optJSONArray("localProgress")?.length()
                    ?: data.optJSONArray("comics")?.length()
                    ?: data.optJSONObject("koma_vault")?.optJSONArray("comics")?.length()
                    ?: 0
                if (kvComicsCount > komaVaultComics) {
                    komaVaultComics = kvComicsCount
                }

                val kvSitesCount = data.optJSONArray("savedSites")?.length()
                    ?: data.optJSONArray("history")?.length()
                    ?: 0
                if (kvSitesCount > komaVaultSites) {
                    komaVaultSites = kvSitesCount
                }
            }

            if (!foundAnyJson) {
                throw IOException("No KomaTL or KomaVault JSON files were found in this Gist.")
            }

            SharedGistPullOutcome(
                syncedEmail = syncedEmail,
                modelPresetId = modelPresetId,
                customModelId = customModelId,
                translateSfx = translateSfx,
                autoRetryRateLimit = autoRetryRateLimit,
                komaTlChaptersInCloud = komaTlChaptersInCloud,
                komaVaultComicsInCloud = komaVaultComics,
                komaVaultSitesInCloud = komaVaultSites,
                syncedAt = System.currentTimeMillis()
            )
        }
    }

    private fun resolvePrimarySharedFilename(files: JSONObject): String? {
        if (files.has(KOMAVAULT_BACKUP_FILENAME)) return KOMAVAULT_BACKUP_FILENAME
        val keys = files.keys()
        var fallbackName: String? = null
        while (keys.hasNext()) {
            val key = keys.next()
            if (key.endsWith(".json", ignoreCase = true) && key != KOMATL_SYNC_FILENAME) {
                return key
            }
            if (fallbackName == null) fallbackName = key
        }
        return fallbackName
    }

    private fun buildChaptersArray(chapters: List<MangaChapter>): JSONArray {
        val arr = JSONArray()
        chapters.forEach { ch ->
            arr.put(
                JSONObject().apply {
                    put("id", ch.id)
                    put("title", ch.title)
                    put("sourceType", ch.sourceType.name)
                    put("totalPages", ch.totalPages)
                    put("translatedPages", ch.translatedPages)
                    put("createdAt", ch.createdAt)
                }
            )
        }
        return arr
    }

    private fun buildPreferencesObject(settings: AppSettings): JSONObject {
        return JSONObject().apply {
            put("modelPreset", settings.modelPreset.modelId)
            put("customModelId", settings.customModelId)
            put("activeModelId", settings.activeModelId)
            put("translateSfx", settings.translateSfx)
            put("autoRetryRateLimit", settings.autoRetryRateLimit)
        }
    }

    private fun executeGithubRequest(
        urlString: String,
        method: String,
        token: String,
        jsonBody: String?
    ): String {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                try {
                    requestMethod = method
                } catch (_: Exception) {
                    requestMethod = "POST"
                    setRequestProperty("X-HTTP-Method-Override", method)
                }
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                useCaches = false
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "KomaTL-Android/${BuildConfig.VERSION_NAME}")
                if (jsonBody != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }

            if (jsonBody != null) {
                OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(jsonBody)
                    writer.flush()
                }
            }

            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val bodyText = stream?.let {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { reader -> reader.readText() }
            }.orEmpty()

            if (code !in 200..299) {
                throw IOException(
                    "GitHub Gist sync failed (HTTP $code). Verify your token has 'gist' scope."
                )
            }
            return bodyText
        } finally {
            connection?.disconnect()
        }
    }
}
