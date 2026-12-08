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
    GEMINI_4_HYDROGEN(
        modelId = "gemini-4-hydrogen",
        title = "gemini-4-hydrogen",
        description = "Default - Gemini 4 Fast & Accurate (Free Tier)"
    ),
    GEMINI_3_5_FLASH_LITE(
        modelId = "gemini-3.5-flash-lite",
        title = "gemini-3.5-flash-lite",
        description = "High Quota & Fastest (Free Tier)"
    ),
    GEMINI_3_8_FLASH(
        modelId = "gemini-3.8-flash",
        title = "gemini-3.8-flash",
        description = "Smart Flash Multimodal"
    ),
    GEMINI_4_NEON(
        modelId = "gemini-4-neon",
        title = "gemini-4-neon",
        description = "Deep Reasoning (Paid Tier)"
    ),
    GEMINI_4_CARBON(
        modelId = "gemini-4-carbon",
        title = "gemini-4-carbon",
        description = "Strongest Reasoning (Paid Tier)"
    ),
    CUSTOM(
        modelId = "custom",
        title = "Custom Model",
        description = "Specify any custom Gemini model ID"
    );

    companion object {
        const val DEFAULT_MODEL_ID = "gemini-4-hydrogen"

        fun fromStored(value: String?): ModelPreset {
            val trimmed = value?.trim().orEmpty()
            if (trimmed.isEmpty() ||
                trimmed.startsWith("gemini-2.5-", ignoreCase = true) ||
                trimmed in setOf("FLASH", "FLASH_LITE", "PRO")
            ) {
                return GEMINI_4_HYDROGEN
            }
            return entries.firstOrNull { it.name == trimmed || it.modelId == trimmed }
                ?: GEMINI_4_HYDROGEN
        }
    }
}

data class AppSettings(
    val apiKeys: List<ApiKeyEntry> = emptyList(),
    val modelPreset: ModelPreset = ModelPreset.GEMINI_4_HYDROGEN,
    val customModelId: String = "",
    val translateSfx: Boolean = true,
    val autoRetryRateLimit: Boolean = true
) {
    val activeModelId: String
        get() = if (modelPreset == ModelPreset.CUSTOM) {
            val cleaned = customModelId.trim()
            if (cleaned.isEmpty() || cleaned.startsWith("gemini-2.5-", ignoreCase = true)) {
                ModelPreset.DEFAULT_MODEL_ID
            } else {
                cleaned
            }
        } else {
            modelPreset.modelId
        }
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
