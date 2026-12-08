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
    }

    fun loadSettings(): AppSettings {
        val keys = parseApiKeys(prefs.getString(KEY_API_KEYS_JSON, null))
        val rawStoredPreset = prefs.getString(KEY_MODEL_PRESET, null)
        val rawStoredCustom = prefs.getString(KEY_CUSTOM_MODEL, "").orEmpty()

        var preset = ModelPreset.fromStored(rawStoredPreset)
        var customModel = rawStoredCustom

        // Auto-migrate deprecated gemini-2.5-* saved values to gemini-4-hydrogen
        val legacyPreset = rawStoredPreset != null && (
            rawStoredPreset.trim().startsWith("gemini-2.5-", ignoreCase = true) ||
                rawStoredPreset in setOf("FLASH", "FLASH_LITE", "PRO")
            )
        val legacyCustom = rawStoredCustom.trim().startsWith("gemini-2.5-", ignoreCase = true)

        if (legacyPreset || legacyCustom) {
            val editor = prefs.edit()
            if (legacyPreset) {
                preset = ModelPreset.GEMINI_4_HYDROGEN
                editor.putString(KEY_MODEL_PRESET, ModelPreset.GEMINI_4_HYDROGEN.modelId)
            }
            if (legacyCustom) {
                customModel = ModelPreset.DEFAULT_MODEL_ID
                editor.putString(KEY_CUSTOM_MODEL, ModelPreset.DEFAULT_MODEL_ID)
                if (preset == ModelPreset.CUSTOM) {
                    preset = ModelPreset.GEMINI_4_HYDROGEN
                    editor.putString(KEY_MODEL_PRESET, ModelPreset.GEMINI_4_HYDROGEN.modelId)
                }
            }
            editor.apply()
        }

        val translateSfx = prefs.getBoolean(KEY_TRANSLATE_SFX, true)
        val autoRetry = prefs.getBoolean(KEY_AUTO_RETRY_429, true)

        return AppSettings(
            apiKeys = keys,
            modelPreset = preset,
            customModelId = customModel,
            translateSfx = translateSfx,
            autoRetryRateLimit = autoRetry
        )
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
