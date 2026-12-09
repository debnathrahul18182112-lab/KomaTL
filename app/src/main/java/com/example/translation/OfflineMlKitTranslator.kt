package com.example.translation

import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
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
 * Tier-4 / Direct 100% Offline Japanese-to-English Translator powered by Google ML Kit Translate.
 * Downloads the ~30MB JA->EN on-device model over either Mobile Data (4G/5G) or Wi-Fi
 * (never restricting with `.requireWifi()`), verifies live download status via RemoteModelManager,
 * flattens vertical manga OCR line breaks for natural sentence translation, and surfaces exact
 * error diagnostics if model download or translation fails.
 */
class OfflineMlKitTranslator {

    private val client: Translator by lazy {
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.JAPANESE)
            .setTargetLanguage(TranslateLanguage.ENGLISH)
            .build()
        Translation.getClient(options)
    }

    private val remoteModelManager: RemoteModelManager by lazy {
        RemoteModelManager.getInstance()
    }

    private val japaneseModel: TranslateRemoteModel by lazy {
        TranslateRemoteModel.Builder(TranslateLanguage.JAPANESE).build()
    }

    private val englishModel: TranslateRemoteModel by lazy {
        TranslateRemoteModel.Builder(TranslateLanguage.ENGLISH).build()
    }

    @Volatile
    private var modelReady: Boolean = false

    /**
     * Checks via RemoteModelManager whether both Japanese and English ML Kit translation models
     * are currently downloaded and ready for offline use on this device.
     */
    suspend fun isModelDownloaded(): Boolean = withContext(Dispatchers.IO) {
        try {
            val jaDownloaded = awaitTask(remoteModelManager.isModelDownloaded(japaneseModel))
            val enDownloaded = awaitTask(remoteModelManager.isModelDownloaded(englishModel))
            val ready = jaDownloaded && enDownloaded
            modelReady = ready
            ready
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Pre-downloads the JA->EN ML Kit model over Mobile Data (4G/5G) or Wi-Fi (no `.requireWifi()`),
     * then verifies the model is ready and returns exact error details on failure.
     */
    suspend fun downloadModelNow(): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            ensureModelDownloaded()
            modelReady = true
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val detail = e.localizedMessage?.takeIf { it.isNotBlank() }
                ?: e.message?.takeIf { it.isNotBlank() }
                ?: e::class.java.simpleName
            Result.failure(IllegalStateException(detail, e))
        }
    }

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
            if (!modelReady && !isModelDownloaded()) {
                onStatusUpdate("Downloading offline JA→EN model (~30MB)…")
                ensureModelDownloaded()
                modelReady = true
            }

            val bubbles = ArrayList<TranslatedBubble>(ocrBlocks.size)
            for ((index, block) in ocrBlocks.withIndex()) {
                ensureActive()
                // Clean up vertical OCR line breaks so ML Kit translates full Japanese sentences
                // rather than fragmented single characters.
                val sourceText = block.rawText
                    .replace("\r", "")
                    .replace("\n", "")
                    .trim()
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
            val exactDetail = e.localizedMessage?.takeIf { it.isNotBlank() }
                ?: e.message?.takeIf { it.isNotBlank() }
                ?: e::class.java.simpleName
            PageTranslationResult.Failure(
                message = "Offline ML Kit failed: $exactDetail",
                isTransientError = true
            )
        }
    }

    private suspend fun ensureModelDownloaded() {
        // NEVER call .requireWifi() — allow downloads immediately over 4G/5G mobile data and Wi-Fi
        val conditions = DownloadConditions.Builder().build()
        awaitTask(client.downloadModelIfNeeded(conditions))
    }

    private suspend fun translateSingleLine(text: String): String {
        return awaitTask(client.translate(text)).orEmpty()
    }

    private suspend fun <T> awaitTask(task: Task<T>): T =
        suspendCancellableCoroutine { cont ->
            task
                .addOnSuccessListener { result ->
                    if (cont.isActive) cont.resume(result)
                }
                .addOnFailureListener { error ->
                    if (cont.isActive) cont.resumeWithException(error)
                }
                .addOnCanceledListener {
                    if (cont.isActive) cont.cancel()
                }
        }
}
