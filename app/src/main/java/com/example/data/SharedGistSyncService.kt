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
 * Private GitHub Gist Sync compatible with KomaVault's shared Gist!
 *
 * Uses a dedicated file (`komatl_sync.json`) inside the same private Gist so KomaTL and KomaVault
 * (`komavault_backup.json`) can sync together using the exact same Gist ID without overwriting each other.
 */
class SharedGistSyncService {

    companion object {
        const val KOMATL_SYNC_FILENAME = "komatl_sync.json"
        const val KOMAVAULT_BACKUP_FILENAME = "komavault_backup.json"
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
            val payloadJson = buildSyncPayloadJson(settings, chapters, now)

            val filesObj = JSONObject().apply {
                put(
                    KOMATL_SYNC_FILENAME,
                    JSONObject().apply {
                        put("content", payloadJson.toString(2))
                    }
                )
            }

            val rootBody = JSONObject().apply {
                put("description", "KomaVault & KomaTL Shared Private Cloud Sync")
                put("public", false)
                put("files", filesObj)
            }

            val cleanGistId = existingGistId.trim().replace(Regex("[^A-Za-z0-9_-]"), "")
            val isPatch = cleanGistId.isNotEmpty()
            val endpoint = if (isPatch) {
                "https://api.github.com/gists/$cleanGistId"
            } else {
                "https://api.github.com/gists"
            }

            val responseBody = executeGithubRequest(
                urlString = endpoint,
                method = if (isPatch) "PATCH" else "POST",
                token = cleanToken,
                jsonBody = rootBody.toString()
            )

            val respJson = JSONObject(responseBody)
            val returnedId = respJson.optString("id", cleanGistId).ifBlank { cleanGistId }

            SharedGistPushOutcome(
                gistId = returnedId,
                syncedAt = now,
                chaptersSynced = chapters.size,
                message = if (isPatch) {
                    "Synced KomaTL with shared Gist"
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

            val komaTlFile = files.optJSONObject(KOMATL_SYNC_FILENAME)
            if (komaTlFile != null) {
                val content = komaTlFile.optString("content", "")
                if (content.isNotBlank()) {
                    val data = JSONObject(content)
                    syncedEmail = data.optString("accountEmail", "").takeIf { it.isNotBlank() }
                    val prefsObj = data.optJSONObject("preferences")
                    if (prefsObj != null) {
                        modelPresetId = prefsObj.optString("modelPreset", "").takeIf { it.isNotBlank() }
                        customModelId = prefsObj.optString("customModelId", "")
                        if (prefsObj.has("translateSfx")) {
                            translateSfx = prefsObj.optBoolean("translateSfx", true)
                        }
                        if (prefsObj.has("autoRetryRateLimit")) {
                            autoRetryRateLimit = prefsObj.optBoolean("autoRetryRateLimit", true)
                        }
                    }
                    komaTlChaptersInCloud = data.optJSONArray("chapters")?.length() ?: 0
                }
            }

            var komaVaultComics = 0
            var komaVaultSites = 0
            val komaVaultFile = files.optJSONObject(KOMAVAULT_BACKUP_FILENAME)
            if (komaVaultFile != null) {
                val kvContent = komaVaultFile.optString("content", "")
                if (kvContent.isNotBlank()) {
                    runCatching {
                        val kvJson = JSONObject(kvContent)
                        komaVaultComics = kvJson.optJSONArray("localProgress")?.length() ?: 0
                        komaVaultSites = kvJson.optJSONArray("savedSites")?.length() ?: 0
                    }
                }
            }

            if (komaTlFile == null && komaVaultFile == null) {
                throw IOException("No KomaTL or KomaVault sync files were found in this Gist.")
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

    private fun buildSyncPayloadJson(
        settings: AppSettings,
        chapters: List<MangaChapter>,
        timestamp: Long
    ): JSONObject {
        val chaptersArr = JSONArray()
        chapters.forEach { ch ->
            chaptersArr.put(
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

        val prefsObj = JSONObject().apply {
            put("modelPreset", settings.modelPreset.modelId)
            put("customModelId", settings.customModelId)
            put("activeModelId", settings.activeModelId)
            put("translateSfx", settings.translateSfx)
            put("autoRetryRateLimit", settings.autoRetryRateLimit)
        }

        return JSONObject().apply {
            put("schemaVersion", 1)
            put("app", "KomaTL")
            put("appVersion", BuildConfig.VERSION_NAME)
            put("syncedAt", timestamp)
            put("accountEmail", settings.signedInEmail)
            put("accountDisplayName", settings.signedInDisplayName)
            put("preferences", prefsObj)
            put("chapters", chaptersArr)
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
                // HttpURLConnection on older Android sometimes rejects "PATCH"; use X-HTTP-Method-Override fallback if needed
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
