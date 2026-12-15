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

enum class TranslationEngineMode(
    val id: String,
    val title: String,
    val description: String
) {
    AUTO_CHAIN(
        id = "auto_chain",
        title = "Auto Fallback Chain",
        description = "Auto Fallback Chain (Gemini → Groq → Cloudflare → Sarvam → OpenRouter)"
    ),
    GEMINI_ONLY(
        id = "gemini_only",
        title = "Gemini Vision Only",
        description = "Gemini Vision Only"
    ),
    GROQ_OCR(
        id = "groq_ocr",
        title = "GroqCloud Fast OCR + LLM",
        description = "GroqCloud Fast OCR + LLM (1,000/day Free)"
    ),
    CLOUDFLARE_OCR(
        id = "cloudflare_ocr",
        title = "Cloudflare Workers AI (10K Neurons/day Free)",
        description = "Cloudflare Workers AI (10K Neurons/day Free)"
    ),
    SARVAM_OCR(
        id = "sarvam_ocr",
        title = "Sarvam.ai (Gemma 4 OCR + LLM)",
        description = "Sarvam.ai (Gemma 4 OCR + LLM)"
    ),
    OPENROUTER_VISION(
        id = "openrouter_vision",
        title = "OpenRouter Free Vision",
        description = "OpenRouter Free Vision"
    );

    companion object {
        fun fromStored(value: String?): TranslationEngineMode {
            val trimmed = value?.trim().orEmpty()
            if (trimmed.isEmpty()) return AUTO_CHAIN
            return entries.firstOrNull {
                it.name.equals(trimmed, ignoreCase = true) ||
                    it.id.equals(trimmed, ignoreCase = true)
            } ?: AUTO_CHAIN
        }
    }
}

enum class AppThemePreset(
    val id: String,
    val displayName: String,
    val tagline: String
) {
    CRIMSON_INK(
        id = "crimson_ink",
        displayName = "Crimson Ink",
        tagline = "Editorial dark crimson"
    ),
    OBSIDIAN_BLUE(
        id = "obsidian_blue",
        displayName = "Obsidian Blue",
        tagline = "Midnight cobalt glow"
    ),
    AMOLED_GHOST(
        id = "amoled_ghost",
        displayName = "AMOLED Ghost",
        tagline = "Pure black monochrome"
    );

    companion object {
        fun fromStored(value: String?): AppThemePreset {
            val trimmed = value?.trim().orEmpty()
            if (trimmed.isEmpty()) return CRIMSON_INK
            return entries.firstOrNull {
                it.name.equals(trimmed, ignoreCase = true) ||
                    it.id.equals(trimmed, ignoreCase = true)
            } ?: CRIMSON_INK
        }
    }
}

enum class UpscaleTargetResolution(
    val id: String,
    val label: String,
    val shortLabel: String,
    val targetWidth: Int
) {
    ORIGINAL(
        id = "original",
        label = "Original (Off)",
        shortLabel = "Original",
        targetWidth = 0
    ),
    HD_1080P(
        id = "1080p",
        label = "1080p HD",
        shortLabel = "1080p HD",
        targetWidth = 1080
    ),
    QHD_1440P(
        id = "1440p",
        label = "1440p 2K (Recommended)",
        shortLabel = "1440p 2K",
        targetWidth = 1440
    ),
    UHD_2160P(
        id = "2160p",
        label = "2160p 4K Ultra",
        shortLabel = "2160p 4K",
        targetWidth = 2160
    );

    companion object {
        fun fromStored(value: String?): UpscaleTargetResolution {
            val trimmed = value?.trim().orEmpty()
            if (trimmed.isEmpty()) return QHD_1440P
            return entries.firstOrNull {
                it.name.equals(trimmed, ignoreCase = true) ||
                    it.id.equals(trimmed, ignoreCase = true)
            } ?: QHD_1440P
        }
    }
}

enum class LineArtSharpenStrength(
    val id: String,
    val label: String,
    val amount: Float,
    val edgeThreshold: Int
) {
    OFF(
        id = "off",
        label = "Off",
        amount = 0.0f,
        edgeThreshold = 999
    ),
    SOFT(
        id = "soft",
        label = "Soft",
        amount = 0.42f,
        edgeThreshold = 16
    ),
    CRISP(
        id = "crisp",
        label = "Crisp (Default)",
        amount = 0.72f,
        edgeThreshold = 12
    ),
    ULTRA(
        id = "ultra",
        label = "Ultra",
        amount = 1.05f,
        edgeThreshold = 9
    );

    companion object {
        fun fromStored(value: String?): LineArtSharpenStrength {
            val trimmed = value?.trim().orEmpty()
            if (trimmed.isEmpty()) return CRISP
            return entries.firstOrNull {
                it.name.equals(trimmed, ignoreCase = true) ||
                    it.id.equals(trimmed, ignoreCase = true)
            } ?: CRISP
        }
    }
}

data class AppSettings(
    val apiKeys: List<ApiKeyEntry> = emptyList(),
    val modelPreset: ModelPreset = ModelPreset.GEMINI_3_5_FLASH_LITE,
    val customModelId: String = "",
    val themePreset: AppThemePreset = AppThemePreset.CRIMSON_INK,
    val engineMode: TranslationEngineMode = TranslationEngineMode.AUTO_CHAIN,
    val groqApiKey: String = "",
    val cloudflareAccountId: String = "",
    val cloudflareApiToken: String = "",
    val sarvamApiKey: String = "",
    val openRouterApiKey: String = "",
    val characterGlossary: String = "",
    val upscaleResolution: UpscaleTargetResolution = UpscaleTargetResolution.QHD_1440P,
    val useRealEsrganAi: Boolean = true,
    val enhanceColorContrast: Boolean = true,
    val sharpenStrength: LineArtSharpenStrength = LineArtSharpenStrength.CRISP,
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

    val hasGeminiKey: Boolean
        get() = apiKeys.isNotEmpty()

    val hasGroqKey: Boolean
        get() = groqApiKey.isNotBlank()

    val hasCloudflareConfig: Boolean
        get() = cloudflareAccountId.isNotBlank() && cloudflareApiToken.isNotBlank()

    val hasSarvamKey: Boolean
        get() = sarvamApiKey.isNotBlank()

    val hasOpenRouterKey: Boolean
        get() = openRouterApiKey.isNotBlank()

    val canTranslateNow: Boolean
        get() = when (engineMode) {
            TranslationEngineMode.AUTO_CHAIN ->
                hasGeminiKey || hasGroqKey || hasCloudflareConfig || hasSarvamKey || hasOpenRouterKey
            TranslationEngineMode.GEMINI_ONLY -> hasGeminiKey
            TranslationEngineMode.GROQ_OCR -> hasGroqKey
            TranslationEngineMode.CLOUDFLARE_OCR -> hasCloudflareConfig
            TranslationEngineMode.SARVAM_OCR -> hasSarvamKey
            TranslationEngineMode.OPENROUTER_VISION -> hasOpenRouterKey
        }

    val missingEngineRequirementMessage: String
        get() = when (engineMode) {
            TranslationEngineMode.GEMINI_ONLY ->
                "Add a Gemini API key in Settings, or switch Translation Engine Mode."
            TranslationEngineMode.GROQ_OCR ->
                "Add a free Groq API key (gsk_...) in Settings to use GroqCloud Fast OCR + LLM."
            TranslationEngineMode.CLOUDFLARE_OCR ->
                "Add both your Cloudflare Account ID and API Token in Settings to use Cloudflare Workers AI."
            TranslationEngineMode.SARVAM_OCR ->
                "Add a Sarvam.ai API key (sk_...) in Settings to use Sarvam.ai (Gemma 4 OCR + LLM)."
            TranslationEngineMode.OPENROUTER_VISION ->
                "Add a free OpenRouter API key (sk-or-...) in Settings to use OpenRouter Vision."
            TranslationEngineMode.AUTO_CHAIN ->
                "Add at least one cloud API key (Gemini, Groq, Cloudflare, Sarvam.ai, or OpenRouter) in Settings to start translating."
        }

    val activeEngineHeaderSummary: String
        get() = when (engineMode) {
            TranslationEngineMode.AUTO_CHAIN -> {
                val tiers = buildList {
                    if (hasGeminiKey) add("Gemini ($activeModelId)")
                    if (hasGroqKey) add("Groq")
                    if (hasCloudflareConfig) add("Cloudflare")
                    if (hasSarvamKey) add("Sarvam")
                    if (hasOpenRouterKey) add("OpenRouter")
                }
                if (tiers.isEmpty()) {
                    "Auto Chain • Add a cloud API key"
                } else {
                    "Auto Chain: ${tiers.joinToString(" → ")}"
                }
            }
            TranslationEngineMode.GEMINI_ONLY -> "Gemini Vision • $activeModelId"
            TranslationEngineMode.GROQ_OCR -> "GroqCloud OCR + LLM (1,000/day Free)"
            TranslationEngineMode.CLOUDFLARE_OCR -> "Cloudflare Workers AI (10K Neurons/day Free)"
            TranslationEngineMode.SARVAM_OCR -> "Sarvam.ai • Gemma 4 OCR + LLM"
            TranslationEngineMode.OPENROUTER_VISION -> "OpenRouter Free Vision"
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
