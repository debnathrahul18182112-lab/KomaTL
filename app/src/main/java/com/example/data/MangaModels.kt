package com.example.data

enum class SourceType(val badgeLabel: String) {
    CBZ("CBZ"),
    ZIP("ZIP"),
    CBR("CBR"),
    RAR("RAR"),
    PDF("PDF"),
    GALLERY("IMG");

    companion object {
        fun fromStored(value: String): SourceType =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: ZIP
    }
}

data class MangaChapter(
    val id: String,
    val title: String,
    val sourceType: SourceType,
    val totalPages: Int,
    val translatedPages: Int,
    val createdAt: Long,
    val coverPath: String
) {
    val progressFraction: Float
        get() = if (totalPages <= 0) 0f else (translatedPages.toFloat() / totalPages.toFloat()).coerceIn(0f, 1f)
}

data class ApiKeyEntry(
    val id: String,
    val key: String,
    val label: String,
    val addedAt: Long
) {
    fun maskedKey(): String {
        val trimmed = key.trim()
        return when {
            trimmed.length >= 12 -> "${trimmed.take(6)}••••••${trimmed.takeLast(4)}"
            trimmed.length >= 6 -> "${trimmed.take(2)}••••${trimmed.takeLast(2)}"
            trimmed.isNotEmpty() -> "••••••"
            else -> ""
        }
    }
}

enum class ModelPreset(
    val modelId: String,
    val title: String,
    val description: String
) {
    GEMINI_3_5_FLASH_LITE(
        modelId = "gemini-3.5-flash-lite",
        title = "gemini-3.5-flash-lite",
        description = "Default - Fastest & High Free Quota"
    ),
    GEMINI_4_HYDROGEN(
        modelId = "gemini-4-hydrogen",
        title = "gemini-4-hydrogen",
        description = "Gemini 4 - Smart & Accurate (Free Tier)"
    ),
    GEMINI_3_8_FLASH(
        modelId = "gemini-3.8-flash",
        title = "gemini-3.8-flash",
        description = "Smart Flash Multimodal (Free Tier)"
    ),
    CUSTOM(
        modelId = "custom",
        title = "Custom Model",
        description = "Specify any custom Gemini model ID"
    );

    companion object {
        const val DEFAULT_MODEL_ID = "gemini-3.5-flash-lite"

        fun isPaidOrDeprecatedModel(value: String?): Boolean {
            val normalized = value?.trim()?.lowercase().orEmpty()
            if (normalized.isEmpty()) return false
            return normalized == "gemini-4-neon" ||
                normalized == "gemini_4_neon" ||
                normalized == "gemini-4-carbon" ||
                normalized == "gemini_4_carbon" ||
                normalized.startsWith("gemini-2.5-") ||
                normalized.startsWith("gemini_2_5_")
        }

        fun fromStored(value: String?): ModelPreset {
            val trimmed = value?.trim().orEmpty()
            if (trimmed.isEmpty() || isPaidOrDeprecatedModel(trimmed)) {
                return GEMINI_3_5_FLASH_LITE
            }
            return entries.firstOrNull {
                it.name.equals(trimmed, ignoreCase = true) ||
                    it.modelId.equals(trimmed, ignoreCase = true)
            } ?: GEMINI_3_5_FLASH_LITE
        }
    }
}

data class AppSettings(
    val apiKeys: List<ApiKeyEntry> = emptyList(),
    val modelPreset: ModelPreset = ModelPreset.GEMINI_3_5_FLASH_LITE,
    val customModelId: String = "",
    val translateSfx: Boolean = true,
    val autoRetryRateLimit: Boolean = true,
    val signedInEmail: String = "",
    val signedInDisplayName: String = "",
    val signedInPhotoUrl: String = "",
    val gistToken: String = "",
    val gistId: String = "",
    val lastSyncAt: Long = 0L
) {
    val activeModelId: String
        get() = if (modelPreset == ModelPreset.CUSTOM) {
            customModelId.trim().ifEmpty { ModelPreset.DEFAULT_MODEL_ID }
        } else {
            modelPreset.modelId
        }

    val isGoogleSignedIn: Boolean
        get() = signedInEmail.isNotBlank()

    val hasGistConfig: Boolean
        get() = gistToken.isNotBlank()
}

data class ImportProgress(
    val status: String,
    val currentPage: Int = 0,
    val totalPages: Int? = null
)

sealed interface ImportResult {
    data class Success(val chapter: MangaChapter) : ImportResult
    data class Error(val message: String) : ImportResult
}
