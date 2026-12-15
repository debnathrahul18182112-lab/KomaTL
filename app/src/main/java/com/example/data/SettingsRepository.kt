package com.example.data

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persists Gemini API key list (with rotation priority order) and translation preferences
 * locally in SharedPreferences.
 */
class SettingsRepository(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        private const val PREFS_NAME = "komatl_settings_prefs"
        private const val KEY_API_KEYS_JSON = "gemini_api_keys_json"
        private const val KEY_MODEL_PRESET = "gemini_model_preset"
        private const val KEY_CUSTOM_MODEL = "gemini_custom_model"
        private const val KEY_TRANSLATE_SFX = "translate_sfx"
        private const val KEY_AUTO_RETRY_429 = "auto_retry_429"
        private const val KEY_SIGNED_IN_EMAIL = "google_signed_in_email"
        private const val KEY_SIGNED_IN_NAME = "google_signed_in_name"
        private const val KEY_SIGNED_IN_PHOTO = "google_signed_in_photo"
        private const val KEY_GIST_TOKEN = "shared_gist_token"
        private const val KEY_GIST_ID = "shared_gist_id"
        private const val KEY_LAST_SYNC_AT = "shared_last_sync_at"
        private const val KEY_ENGINE_MODE = "translation_engine_mode"
        private const val KEY_GROQ_API_KEY = "backup_groq_api_key"
        private const val KEY_CLOUDFLARE_ACCOUNT_ID = "backup_cloudflare_account_id"
        private const val KEY_CLOUDFLARE_API_TOKEN = "backup_cloudflare_api_token"
        private const val KEY_SARVAM_API_KEY = "backup_sarvam_api_key"
        private const val KEY_OPENROUTER_API_KEY = "backup_openrouter_api_key"
        private const val KEY_CHARACTER_GLOSSARY = "character_gender_glossary"
        private const val KEY_APP_THEME = "app_theme_preset"
        private const val KEY_UPSCALE_RESOLUTION = "hd_upscale_resolution"
        private const val KEY_USE_REAL_ESRGAN_AI = "hd_use_real_esrgan_ai"
        private const val KEY_ENHANCE_COLOR_CONTRAST = "hd_enhance_color_contrast"
        private const val KEY_SHARPEN_STRENGTH = "hd_sharpen_strength"
    }

    fun loadSettings(): AppSettings {
        val keys = parseApiKeys(prefs.getString(KEY_API_KEYS_JSON, null))
        val rawStoredPreset = prefs.getString(KEY_MODEL_PRESET, null)
        var customModel = prefs.getString(KEY_CUSTOM_MODEL, "").orEmpty()
        var preset = ModelPreset.fromStored(rawStoredPreset)

        // Auto-migrate previously saved paid-only or deprecated models to Free-Tier default
        val presetNeedsMigration = ModelPreset.isPaidOrDeprecatedModel(rawStoredPreset)
        val customNeedsMigration =
            preset == ModelPreset.CUSTOM && ModelPreset.isPaidOrDeprecatedModel(customModel)
        if (presetNeedsMigration || customNeedsMigration) {
            preset = ModelPreset.GEMINI_3_5_FLASH_LITE
            val editor = prefs.edit().putString(KEY_MODEL_PRESET, ModelPreset.DEFAULT_MODEL_ID)
            if (ModelPreset.isPaidOrDeprecatedModel(customModel)) {
                customModel = ""
                editor.remove(KEY_CUSTOM_MODEL)
            }
            editor.apply()
        }

        val translateSfx = prefs.getBoolean(KEY_TRANSLATE_SFX, true)
        val autoRetry = prefs.getBoolean(KEY_AUTO_RETRY_429, true)
        val rawEngineMode = prefs.getString(KEY_ENGINE_MODE, null)
        val engineMode = TranslationEngineMode.fromStored(rawEngineMode)
        if (!rawEngineMode.isNullOrBlank() &&
            (rawEngineMode.equals("offline_mlkit", ignoreCase = true) ||
                rawEngineMode.equals("OFFLINE_MLKIT", ignoreCase = true))
        ) {
            prefs.edit().putString(KEY_ENGINE_MODE, TranslationEngineMode.AUTO_CHAIN.id).apply()
        }
        val themePreset = AppThemePreset.fromStored(prefs.getString(KEY_APP_THEME, null))
        val groqApiKey = prefs.getString(KEY_GROQ_API_KEY, "").orEmpty()
        val cloudflareAccountId = prefs.getString(KEY_CLOUDFLARE_ACCOUNT_ID, "").orEmpty()
        val cloudflareApiToken = prefs.getString(KEY_CLOUDFLARE_API_TOKEN, "").orEmpty()
        val sarvamApiKey = prefs.getString(KEY_SARVAM_API_KEY, "").orEmpty()
        val openRouterApiKey = prefs.getString(KEY_OPENROUTER_API_KEY, "").orEmpty()
        val characterGlossary = prefs.getString(KEY_CHARACTER_GLOSSARY, "").orEmpty()
        val upscaleResolution = UpscaleTargetResolution.fromStored(
            prefs.getString(KEY_UPSCALE_RESOLUTION, null)
        )
        val useRealEsrganAi = prefs.getBoolean(KEY_USE_REAL_ESRGAN_AI, true)
        val enhanceColorContrast = prefs.getBoolean(
            KEY_ENHANCE_COLOR_CONTRAST,
            upscaleResolution != UpscaleTargetResolution.ORIGINAL
        )
        val sharpenStrength = LineArtSharpenStrength.fromStored(
            prefs.getString(KEY_SHARPEN_STRENGTH, null)
        )
        val email = prefs.getString(KEY_SIGNED_IN_EMAIL, "").orEmpty()
        val displayName = prefs.getString(KEY_SIGNED_IN_NAME, "").orEmpty()
        val photoUrl = prefs.getString(KEY_SIGNED_IN_PHOTO, "").orEmpty()
        val gistToken = prefs.getString(KEY_GIST_TOKEN, "").orEmpty()
        val gistId = prefs.getString(KEY_GIST_ID, "").orEmpty()
        val lastSyncAt = prefs.getLong(KEY_LAST_SYNC_AT, 0L)

        return AppSettings(
            apiKeys = keys,
            modelPreset = preset,
            customModelId = customModel,
            themePreset = themePreset,
            engineMode = engineMode,
            groqApiKey = groqApiKey,
            cloudflareAccountId = cloudflareAccountId,
            cloudflareApiToken = cloudflareApiToken,
            sarvamApiKey = sarvamApiKey,
            openRouterApiKey = openRouterApiKey,
            characterGlossary = characterGlossary,
            upscaleResolution = upscaleResolution,
            useRealEsrganAi = useRealEsrganAi,
            enhanceColorContrast = enhanceColorContrast,
            sharpenStrength = sharpenStrength,
            translateSfx = translateSfx,
            autoRetryRateLimit = autoRetry,
            signedInEmail = email,
            signedInDisplayName = displayName,
            signedInPhotoUrl = photoUrl,
            gistToken = gistToken,
            gistId = gistId,
            lastSyncAt = lastSyncAt
        )
    }

    fun selectFetchedModel(modelId: String): AppSettings {
        val cleaned = modelId.trim()
        val matchingPreset = ModelPreset.entries.firstOrNull {
            it != ModelPreset.CUSTOM && it.modelId.equals(cleaned, ignoreCase = true)
        }
        val editor = prefs.edit()
        if (matchingPreset != null) {
            editor.putString(KEY_MODEL_PRESET, matchingPreset.modelId)
        } else {
            editor.putString(KEY_MODEL_PRESET, ModelPreset.CUSTOM.modelId)
            editor.putString(KEY_CUSTOM_MODEL, cleaned)
        }
        editor.apply()
        return loadSettings()
    }

    fun addApiKey(rawKey: String, label: String): AppSettings {
        val cleanedKey = rawKey.trim()
        if (cleanedKey.isEmpty()) return loadSettings()

        val current = loadSettings()
        val entry = ApiKeyEntry(
            id = UUID.randomUUID().toString(),
            key = cleanedKey,
            label = label.trim().ifEmpty { "Key ${current.apiKeys.size + 1}" },
            addedAt = System.currentTimeMillis()
        )
        val updatedKeys = current.apiKeys + entry
        saveApiKeys(updatedKeys)
        return current.copy(apiKeys = updatedKeys)
    }

    fun deleteApiKey(id: String): AppSettings {
        val current = loadSettings()
        val updatedKeys = current.apiKeys.filterNot { it.id == id }
        saveApiKeys(updatedKeys)
        return current.copy(apiKeys = updatedKeys)
    }

    fun moveApiKey(id: String, delta: Int): AppSettings {
        val current = loadSettings()
        val mutable = current.apiKeys.toMutableList()
        val idx = mutable.indexOfFirst { it.id == id }
        val target = idx + delta
        if (idx == -1 || target !in mutable.indices) return current

        val item = mutable.removeAt(idx)
        mutable.add(target, item)
        saveApiKeys(mutable)
        return current.copy(apiKeys = mutable)
    }

    fun updateModelPreset(preset: ModelPreset): AppSettings {
        prefs.edit().putString(KEY_MODEL_PRESET, preset.modelId).apply()
        return loadSettings()
    }

    fun updateCustomModelId(modelId: String): AppSettings {
        prefs.edit().putString(KEY_CUSTOM_MODEL, modelId).apply()
        return loadSettings()
    }

    fun updateTranslateSfx(enabled: Boolean): AppSettings {
        prefs.edit().putBoolean(KEY_TRANSLATE_SFX, enabled).apply()
        return loadSettings()
    }

    fun updateAutoRetryRateLimit(enabled: Boolean): AppSettings {
        prefs.edit().putBoolean(KEY_AUTO_RETRY_429, enabled).apply()
        return loadSettings()
    }

    fun updateEngineMode(mode: TranslationEngineMode): AppSettings {
        prefs.edit().putString(KEY_ENGINE_MODE, mode.id).apply()
        return loadSettings()
    }

    fun updateGroqApiKey(apiKey: String): AppSettings {
        prefs.edit().putString(KEY_GROQ_API_KEY, apiKey.trim()).apply()
        return loadSettings()
    }

    fun updateCloudflareConfig(accountId: String, apiToken: String): AppSettings {
        prefs.edit()
            .putString(KEY_CLOUDFLARE_ACCOUNT_ID, accountId.trim())
            .putString(KEY_CLOUDFLARE_API_TOKEN, apiToken.trim())
            .apply()
        return loadSettings()
    }

    fun updateSarvamApiKey(apiKey: String): AppSettings {
        prefs.edit().putString(KEY_SARVAM_API_KEY, apiKey.trim()).apply()
        return loadSettings()
    }

    fun updateOpenRouterApiKey(apiKey: String): AppSettings {
        prefs.edit().putString(KEY_OPENROUTER_API_KEY, apiKey.trim()).apply()
        return loadSettings()
    }

    fun updateCharacterGlossary(glossary: String): AppSettings {
        prefs.edit().putString(KEY_CHARACTER_GLOSSARY, glossary.trim()).apply()
        return loadSettings()
    }

    fun updateUpscaleResolution(resolution: UpscaleTargetResolution): AppSettings {
        val editor = prefs.edit().putString(KEY_UPSCALE_RESOLUTION, resolution.id)
        // Automatically enable color & contrast enhance when user turns upscaling on from Original
        if (resolution != UpscaleTargetResolution.ORIGINAL && !prefs.contains(KEY_ENHANCE_COLOR_CONTRAST)) {
            editor.putBoolean(KEY_ENHANCE_COLOR_CONTRAST, true)
        }
        editor.apply()
        return loadSettings()
    }

    fun updateUseRealEsrganAi(enabled: Boolean): AppSettings {
        prefs.edit().putBoolean(KEY_USE_REAL_ESRGAN_AI, enabled).apply()
        return loadSettings()
    }

    fun updateEnhanceColorContrast(enabled: Boolean): AppSettings {
        prefs.edit().putBoolean(KEY_ENHANCE_COLOR_CONTRAST, enabled).apply()
        return loadSettings()
    }

    fun updateSharpenStrength(strength: LineArtSharpenStrength): AppSettings {
        prefs.edit().putString(KEY_SHARPEN_STRENGTH, strength.id).apply()
        return loadSettings()
    }

    fun updateThemePreset(preset: AppThemePreset): AppSettings {
        prefs.edit().putString(KEY_APP_THEME, preset.id).apply()
        return loadSettings()
    }

    fun saveGoogleAccount(email: String, displayName: String, photoUrl: String): AppSettings {
        prefs.edit()
            .putString(KEY_SIGNED_IN_EMAIL, email.trim())
            .putString(KEY_SIGNED_IN_NAME, displayName.trim())
            .putString(KEY_SIGNED_IN_PHOTO, photoUrl.trim())
            .apply()
        return loadSettings()
    }

    fun clearGoogleAccount(): AppSettings {
        prefs.edit()
            .remove(KEY_SIGNED_IN_EMAIL)
            .remove(KEY_SIGNED_IN_NAME)
            .remove(KEY_SIGNED_IN_PHOTO)
            .apply()
        return loadSettings()
    }

    fun saveGistConfig(token: String, gistId: String): AppSettings {
        prefs.edit()
            .putString(KEY_GIST_TOKEN, token.trim())
            .putString(KEY_GIST_ID, gistId.trim())
            .apply()
        return loadSettings()
    }

    fun updateLastSyncAt(timestamp: Long): AppSettings {
        prefs.edit().putLong(KEY_LAST_SYNC_AT, timestamp).apply()
        return loadSettings()
    }

    fun applyPulledSyncPreferences(
        modelPresetId: String?,
        customModelId: String?,
        translateSfx: Boolean?,
        autoRetryRateLimit: Boolean?,
        syncedAt: Long
    ): AppSettings {
        val editor = prefs.edit().putLong(KEY_LAST_SYNC_AT, syncedAt)
        if (!modelPresetId.isNullOrBlank()) {
            val migratedPreset = ModelPreset.fromStored(modelPresetId)
            editor.putString(KEY_MODEL_PRESET, migratedPreset.modelId)
        }
        if (customModelId != null) {
            if (ModelPreset.isPaidOrDeprecatedModel(customModelId)) {
                editor.putString(KEY_MODEL_PRESET, ModelPreset.DEFAULT_MODEL_ID)
                editor.remove(KEY_CUSTOM_MODEL)
            } else {
                editor.putString(KEY_CUSTOM_MODEL, customModelId)
            }
        }
        if (translateSfx != null) {
            editor.putBoolean(KEY_TRANSLATE_SFX, translateSfx)
        }
        if (autoRetryRateLimit != null) {
            editor.putBoolean(KEY_AUTO_RETRY_429, autoRetryRateLimit)
        }
        editor.apply()
        return loadSettings()
    }

    private fun saveApiKeys(keys: List<ApiKeyEntry>) {
        val arr = JSONArray()
        keys.forEach { entry ->
            arr.put(
                JSONObject().apply {
                    put("id", entry.id)
                    put("key", entry.key)
                    put("label", entry.label)
                    put("addedAt", entry.addedAt)
                }
            )
        }
        prefs.edit().putString(KEY_API_KEYS_JSON, arr.toString()).apply()
    }

    private fun parseApiKeys(rawJson: String?): List<ApiKeyEntry> {
        if (rawJson.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(rawJson)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    val key = obj.optString("key")
                    if (id.isNotBlank() && key.isNotBlank()) {
                        add(
                            ApiKeyEntry(
                                id = id,
                                key = key,
                                label = obj.optString("label", "Key ${i + 1}"),
                                addedAt = obj.optLong("addedAt", System.currentTimeMillis())
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}
