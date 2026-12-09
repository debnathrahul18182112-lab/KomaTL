package com.example.translation

import com.example.data.AppSettings
import com.example.data.TranslationEngineMode
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * 4-Tier Multi-AI Translation Orchestrator so manga chapters NEVER stall on HTTP 503 or quota limits:
 *   Tier 1: Google Gemini Vision (multi-model Free-Tier rotation + multi-key rotation)
 *   Tier 2: GroqCloud Fast OCR + LLM (1,000 free requests/day, zero image upload)
 *   Tier 3: OpenRouter Free Vision (openrouter/free -> google/gemma-4-26b-a4b-it:free)
 *   Tier 4: 100% Offline Google ML Kit Japanese -> English (unlimited, no API key required)
 *
 * Also allows directly running any individual tier (GEMINI_ONLY, GROQ_OCR, OPENROUTER_VISION,
 * OFFLINE_MLKIT) even when zero Gemini API keys are configured.
 */
class TranslationOrchestrator {

    private val ocrDetector = JapaneseOcrDetector()
    private val geminiTranslator = GeminiMangaTranslator()
    private val groqTranslator = GroqOcrTranslator()
    private val cloudflareTranslator = CloudflareOcrTranslator()
    private val sarvamTranslator = SarvamOcrTranslator()
    private val openRouterTranslator = OpenRouterVisionTranslator(geminiTranslator)
    private val offlineTranslator = OfflineMlKitTranslator()

    suspend fun translatePage(
        imageFile: File,
        settings: AppSettings,
        startingGeminiKeyIndex: Int,
        onStatusUpdate: (status: String, activeGeminiKeyIndex: Int) -> Unit
    ): PageTranslationResult = withContext(Dispatchers.IO) {
        if (!settings.canTranslateNow) {
            return@withContext PageTranslationResult.Failure(
                message = settings.missingEngineRequirementMessage,
                isMissingKey = true
            )
        }

        if (!imageFile.exists() || imageFile.length() == 0L) {
            return@withContext PageTranslationResult.Failure("Source page image is missing.")
        }

        val safeGeminiIdx = if (settings.apiKeys.isNotEmpty()) {
            ((startingGeminiKeyIndex % settings.apiKeys.size) + settings.apiKeys.size) % settings.apiKeys.size
        } else {
            0
        }

        // Run on-device ML Kit Japanese OCR once per page and share across every active tier
        onStatusUpdate("Scanning Japanese text (OCR)…", safeGeminiIdx)
        val ocrBlocks = ocrDetector.detectBlocks(imageFile)
        ensureActive()

        when (settings.engineMode) {
            TranslationEngineMode.GEMINI_ONLY -> {
                geminiTranslator.translatePage(
                    imageFile = imageFile,
                    apiKeys = settings.apiKeys,
                    startingKeyIndex = safeGeminiIdx,
                    modelId = settings.activeModelId,
                    translateSfx = settings.translateSfx,
                    autoRetryRateLimit = settings.autoRetryRateLimit,
                    onStatusUpdate = onStatusUpdate,
                    precomputedOcrBlocks = ocrBlocks,
                    maxTransientRounds = null
                )
            }

            TranslationEngineMode.GROQ_OCR -> {
                groqTranslator.translateBlocks(
                    ocrBlocks = ocrBlocks,
                    apiKey = settings.groqApiKey,
                    translateSfx = settings.translateSfx,
                    onStatusUpdate = { status -> onStatusUpdate(status, 0) }
                )
            }

            TranslationEngineMode.CLOUDFLARE_OCR -> {
                cloudflareTranslator.translateBlocks(
                    ocrBlocks = ocrBlocks,
                    accountId = settings.cloudflareAccountId,
                    apiToken = settings.cloudflareApiToken,
                    translateSfx = settings.translateSfx,
                    onStatusUpdate = { status -> onStatusUpdate(status, 0) }
                )
            }

            TranslationEngineMode.SARVAM_OCR -> {
                sarvamTranslator.translateBlocks(
                    ocrBlocks = ocrBlocks,
                    apiKey = settings.sarvamApiKey,
                    translateSfx = settings.translateSfx,
                    onStatusUpdate = { status -> onStatusUpdate(status, 0) }
                )
            }

            TranslationEngineMode.OPENROUTER_VISION -> {
                openRouterTranslator.translatePage(
                    imageFile = imageFile,
                    ocrBlocks = ocrBlocks,
                    apiKey = settings.openRouterApiKey,
                    translateSfx = settings.translateSfx,
                    onStatusUpdate = { status -> onStatusUpdate(status, 0) }
                )
            }

            TranslationEngineMode.OFFLINE_MLKIT -> {
                offlineTranslator.translateBlocks(
                    ocrBlocks = ocrBlocks,
                    onStatusUpdate = { status -> onStatusUpdate(status, 0) }
                )
            }

            TranslationEngineMode.AUTO_CHAIN -> {
                translateWithAutoChain(
                    imageFile = imageFile,
                    ocrBlocks = ocrBlocks,
                    settings = settings,
                    safeGeminiIdx = safeGeminiIdx,
                    onStatusUpdate = onStatusUpdate
                )
            }
        }
    }

    private suspend fun translateWithAutoChain(
        imageFile: File,
        ocrBlocks: List<OcrBlock>,
        settings: AppSettings,
        safeGeminiIdx: Int,
        onStatusUpdate: (status: String, activeGeminiKeyIndex: Int) -> Unit
    ): PageTranslationResult {
        val hasBackupTier = settings.hasGroqKey ||
            settings.hasCloudflareConfig ||
            settings.hasSarvamKey ||
            settings.hasOpenRouterKey ||
            settings.enableOfflineFallback
        var triedGemini = false
        var triedAnyCloud = false
        var lastFailure: PageTranslationResult.Failure? = null
        var sawAnyTransient = false

        // Tier 1: Google Gemini Vision
        if (settings.hasGeminiKey) {
            triedGemini = true
            triedAnyCloud = true
            val geminiResult = geminiTranslator.translatePage(
                imageFile = imageFile,
                apiKeys = settings.apiKeys,
                startingKeyIndex = safeGeminiIdx,
                modelId = settings.activeModelId,
                translateSfx = settings.translateSfx,
                autoRetryRateLimit = settings.autoRetryRateLimit,
                onStatusUpdate = onStatusUpdate,
                precomputedOcrBlocks = ocrBlocks,
                // Quick failover (1 short 5s retry after cycling all models/keys) when backup tiers exist;
                // otherwise use full 6-round backoff.
                maxTransientRounds = if (hasBackupTier) 1 else null
            )
            when (geminiResult) {
                is PageTranslationResult.Success -> return geminiResult
                is PageTranslationResult.Failure -> {
                    lastFailure = geminiResult
                    if (geminiResult.isTransientError) sawAnyTransient = true
                }
            }
        }

        // Tier 2: GroqCloud Fast OCR + LLM (1,000 free/day)
        if (settings.hasGroqKey) {
            triedAnyCloud = true
            onStatusUpdate(
                if (triedGemini) "Gemini busy — using GroqCloud..." else "Translating via GroqCloud...",
                safeGeminiIdx
            )
            val groqResult = groqTranslator.translateBlocks(
                ocrBlocks = ocrBlocks,
                apiKey = settings.groqApiKey,
                translateSfx = settings.translateSfx,
                onStatusUpdate = { status -> onStatusUpdate(status, safeGeminiIdx) }
            )
            when (groqResult) {
                is PageTranslationResult.Success -> return groqResult
                is PageTranslationResult.Failure -> {
                    lastFailure = groqResult
                    if (groqResult.isTransientError) sawAnyTransient = true
                }
            }
        }

        // Tier 3: Cloudflare Workers AI (10,000 free Neurons/day, gpt-oss-20b -> gpt-oss-120b)
        if (settings.hasCloudflareConfig) {
            triedAnyCloud = true
            onStatusUpdate("Switching to Cloudflare Workers AI...", safeGeminiIdx)
            val cloudflareResult = cloudflareTranslator.translateBlocks(
                ocrBlocks = ocrBlocks,
                accountId = settings.cloudflareAccountId,
                apiToken = settings.cloudflareApiToken,
                translateSfx = settings.translateSfx,
                onStatusUpdate = { status -> onStatusUpdate(status, safeGeminiIdx) }
            )
            when (cloudflareResult) {
                is PageTranslationResult.Success -> return cloudflareResult
                is PageTranslationResult.Failure -> {
                    lastFailure = cloudflareResult
                    if (cloudflareResult.isTransientError) sawAnyTransient = true
                }
            }
        }

        // Tier 4: Sarvam.ai Token Factory (Gemma 4 OCR + LLM -> DeepSeek V4.1 Flash fallback)
        if (settings.hasSarvamKey) {
            triedAnyCloud = true
            onStatusUpdate("Switching to Sarvam.ai (Gemma 4)...", safeGeminiIdx)
            val sarvamResult = sarvamTranslator.translateBlocks(
                ocrBlocks = ocrBlocks,
                apiKey = settings.sarvamApiKey,
                translateSfx = settings.translateSfx,
                onStatusUpdate = { status -> onStatusUpdate(status, safeGeminiIdx) }
            )
            when (sarvamResult) {
                is PageTranslationResult.Success -> return sarvamResult
                is PageTranslationResult.Failure -> {
                    lastFailure = sarvamResult
                    if (sarvamResult.isTransientError) sawAnyTransient = true
                }
            }
        }

        // Tier 4: OpenRouter Free Vision
        if (settings.hasOpenRouterKey) {
            triedAnyCloud = true
            onStatusUpdate("Switching to OpenRouter Vision...", safeGeminiIdx)
            val openRouterResult = openRouterTranslator.translatePage(
                imageFile = imageFile,
                ocrBlocks = ocrBlocks,
                apiKey = settings.openRouterApiKey,
                translateSfx = settings.translateSfx,
                onStatusUpdate = { status -> onStatusUpdate(status, safeGeminiIdx) }
            )
            when (openRouterResult) {
                is PageTranslationResult.Success -> return openRouterResult
                is PageTranslationResult.Failure -> {
                    lastFailure = openRouterResult
                    if (openRouterResult.isTransientError) sawAnyTransient = true
                }
            }
        }

        // Tier 4: 100% Offline Google ML Kit Japanese -> English Emergency Fallback
        if (settings.enableOfflineFallback) {
            onStatusUpdate(
                if (triedAnyCloud) {
                    "Cloud busy — translating offline (ML Kit)..."
                } else {
                    "Translating offline (ML Kit)..."
                },
                safeGeminiIdx
            )
            val offlineResult = offlineTranslator.translateBlocks(
                ocrBlocks = ocrBlocks,
                onStatusUpdate = { status -> onStatusUpdate(status, safeGeminiIdx) }
            )
            when (offlineResult) {
                is PageTranslationResult.Success -> return offlineResult
                is PageTranslationResult.Failure -> {
                    lastFailure = offlineResult
                    if (offlineResult.isTransientError) sawAnyTransient = true
                }
            }
        }

        val finalFailure = lastFailure ?: PageTranslationResult.Failure(
            message = settings.missingEngineRequirementMessage,
            isMissingKey = true
        )
        return if (sawAnyTransient) {
            finalFailure.copy(
                isPermanentAuthError = false,
                isTransientError = true
            )
        } else {
            finalFailure
        }
    }
}
