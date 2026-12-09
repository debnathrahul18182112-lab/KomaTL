package com.example.translation

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Tier-4 100% Offline Japanese-to-English Translator powered by Google ML Kit Translate.
 * Downloads the ~30MB JA->EN on-device model once on demand, translates unlimited pages
 * completely offline with zero API keys, and anchors every line directly to its exact OcrBlock.
 */
class OfflineMlKitTranslator {

    private val client: Translator by lazy {
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.JAPANESE)
            .setTargetLanguage(TranslateLanguage.ENGLISH)
            .build()
        Translation.getClient(options)
    }

    @Volatile
    private var modelReady: Boolean = false

    suspend fun translateBlocks(
        ocrBlocks: List<OcrBlock>,
        onStatusUpdate: (String) -> Unit
    ): PageTranslationResult = withContext(Dispatchers.IO) {
        if (ocrBlocks.isEmpty()) {
            return@withContext PageTranslationResult.Success(
                bubbles = emptyList(),
                usedKeyIndex = 0
            )
        }

        try {
            if (!modelReady) {
                onStatusUpdate("Preparing offline JA→EN model (~30MB once)…")
                ensureModelDownloaded()
                modelReady = true
            }

            val bubbles = ArrayList<TranslatedBubble>(ocrBlocks.size)
            for ((index, block) in ocrBlocks.withIndex()) {
                ensureActive()
                val sourceText = block.rawText.trim()
                if (sourceText.isEmpty()) continue

                onStatusUpdate("Translating offline (ML Kit ${index + 1}/${ocrBlocks.size})…")
                val translated = translateSingleLine(sourceText)
                    .replace(Regex("[ \\t]+"), " ")
                    .trim()
                if (translated.isEmpty()) continue

                bubbles.add(
                    TranslatedBubble(
                        ymin = block.ymin,
                        xmin = block.xmin,
                        ymax = block.ymax,
                        xmax = block.xmax,
                        text = translated,
                        isSfx = false,
                        shape = "oval",
                        id = block.id,
                        ocrYmin = block.ymin,
                        ocrXmin = block.xmin,
                        ocrYmax = block.ymax,
                        ocrXmax = block.xmax,
                        eraseYmin = block.ymin,
                        eraseXmin = block.xmin,
                        eraseYmax = block.ymax,
                        eraseXmax = block.xmax
                    )
                )
            }

            PageTranslationResult.Success(
                bubbles = bubbles,
                usedKeyIndex = 0
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PageTranslationResult.Failure(
                message = "Offline ML Kit translation error: ${e.localizedMessage ?: "Model download failed (internet needed once for ~30MB model)"}",
                isTransientError = true
            )
        }
    }

    private suspend fun ensureModelDownloaded() = suspendCancellableCoroutine<Unit> { cont ->
        val conditions = DownloadConditions.Builder().build()
        client.downloadModelIfNeeded(conditions)
            .addOnSuccessListener {
                if (cont.isActive) cont.resume(Unit)
            }
            .addOnFailureListener { error ->
                if (cont.isActive) cont.resumeWithException(error)
            }
    }

    private suspend fun translateSingleLine(text: String): String =
        suspendCancellableCoroutine { cont ->
            client.translate(text)
                .addOnSuccessListener { translated ->
                    if (cont.isActive) cont.resume(translated.orEmpty())
                }
                .addOnFailureListener { error ->
                    if (cont.isActive) cont.resumeWithException(error)
                }
        }
}
