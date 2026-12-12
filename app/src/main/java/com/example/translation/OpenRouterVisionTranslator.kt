package com.example.translation

import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Tier-3 Free Vision translator powered by OpenRouter (`openrouter/free` with automatic fallback
 * to `google/gemma-4-26b-a4b-it:free`). Sends the downscaled manga page JPEG plus ML Kit OCR
 * block hints and reuses KomaTL's shared OCR-anchored JSON parser and overlap deduplicator.
 */
class OpenRouterVisionTranslator(
    private val geminiHelper: GeminiMangaTranslator
) {

    companion object {
        private const val ENDPOINT = "https://openrouter.ai/api/v1/chat/completions"
        private const val REFERER = "https://github.com/debnathrahul18182112-lab/KomaTL"
        private const val APP_TITLE = "Kana"
        private val OPENROUTER_MODELS = listOf(
            "openrouter/free",
            "google/gemma-4-26b-a4b-it:free"
        )
        private const val CONNECT_TIMEOUT_MS = 25_000
        private const val READ_TIMEOUT_MS = 90_000
    }

    suspend fun translatePage(
        imageFile: File,
        ocrBlocks: List<OcrBlock>,
        apiKey: String,
        translateSfx: Boolean,
        onStatusUpdate: (String) -> Unit,
        characterGlossary: String = ""
    ): PageTranslationResult = withContext(Dispatchers.IO) {
        val cleanedKey = apiKey.trim()
        if (cleanedKey.isEmpty()) {
            return@withContext PageTranslationResult.Failure(
                message = "No OpenRouter API key configured. Add an OpenRouter key (sk-or-...) in Settings.",
                isMissingKey = true
            )
        }

        if (!imageFile.exists() || imageFile.length() == 0L) {
            return@withContext PageTranslationResult.Failure("Source page image is missing.")
        }

        val base64Jpeg = try {
            geminiHelper.encodeDownscaledJpegBase64(imageFile)
        } catch (_: OutOfMemoryError) {
            return@withContext PageTranslationResult.Failure("Image is too large to decode safely.")
        } catch (e: Exception) {
            return@withContext PageTranslationResult.Failure(
                "Could not prepare image for OpenRouter: ${e.localizedMessage ?: "Unknown error"}"
            )
        }

        var lastError = "OpenRouter Vision translation failed."
        var sawAuthError = false
        var sawTransientError = false

        for ((index, modelId) in OPENROUTER_MODELS.withIndex()) {
            ensureActive()
            onStatusUpdate(
                if (index == 0) {
                    "Translating via OpenRouter Vision ($modelId)…"
                } else {
                    "Switching OpenRouter model to $modelId…"
                }
            )

            val payload = buildRequestPayload(modelId, base64Jpeg, ocrBlocks, translateSfx, characterGlossary)
            when (val call = executeRequest(cleanedKey, payload)) {
                is OpenRouterHttpResult.Success -> {
                    val content = extractAssistantContent(call.body)
                    val bubbles = geminiHelper.parseBubblesJsonArray(content, ocrBlocks)
                    return@withContext PageTranslationResult.Success(
                        bubbles = bubbles,
                        usedKeyIndex = 0
                    )
                }

                is OpenRouterHttpResult.AuthError -> {
                    sawAuthError = true
                    lastError = "OpenRouter API key rejected (${call.code}): ${call.detail}"
                    break
                }

                is OpenRouterHttpResult.TransientError -> {
                    sawTransientError = true
                    lastError = "OpenRouter busy (${call.code}): ${call.detail}"
                }

                is OpenRouterHttpResult.ModelError -> {
                    sawTransientError = true
                    lastError = "OpenRouter model $modelId unavailable (${call.code}): ${call.detail}"
                }
            }
        }

        PageTranslationResult.Failure(
            message = lastError,
            isPermanentAuthError = sawAuthError && !sawTransientError,
            isTransientError = sawTransientError
        )
    }

    private fun buildRequestPayload(
        modelId: String,
        base64Jpeg: String,
        ocrBlocks: List<OcrBlock>,
        translateSfx: Boolean,
        characterGlossary: String = ""
    ): String {
        val sfxRule = if (translateSfx) {
            "Use \"isSfx\": true ONLY for standalone sound effects (e.g., BOOM, GRAB, THUMP). ALL spoken dialogue, shouts, whispers, thought bubbles, and narration MUST have \"isSfx\": false."
        } else {
            "Omit pure sound effects / onomatopoeia and return ONLY speech bubbles, thought bubbles, narration boxes, and chapter titles with \"isSfx\": false."
        }

        val glossarySection = characterGlossary.trim().takeIf { it.isNotEmpty() }?.let { glossary ->
            """
            |
            |CHARACTER GENDER & PRONOUN GLOSSARY:
            |$glossary
            |Strictly follow these character names and genders/pronouns; never swap he/him and she/her.
            """.trimMargin()
        }.orEmpty()

        val ocrHints = if (ocrBlocks.isNotEmpty()) {
            buildString {
                appendLine("ON-DEVICE JAPANESE OCR BLOCK HINTS (0..1000 [ymin, xmin, ymax, xmax]):")
                for (b in ocrBlocks) {
                    appendLine("- id=${b.id}, box_2d=[${b.ymin}, ${b.xmin}, ${b.ymax}, ${b.xmax}], rawText=${JSONObject.quote(b.rawText.take(200))}")
                }
            }.trimEnd()
        } else {
            "No OCR blocks detected automatically; scan the manga page top-to-bottom, right-to-left and use \"id\": -1."
        }

        val prompt = """
You are a professional English manga localizer and precision typesetter.

$ocrHints

INSTRUCTIONS:
1. Return strictly ONE entry per speech bubble, thought bubble, or narration box with natural, idiomatic English manga dialogue (use contractions like WE'VE, CAN'T, DON'T).
2. Match each bubble's OCR "id" (or -1 if OCR missed it) and return accurate "box_2d": [ymin, xmin, ymax, xmax] (integers 0..1000) covering all Japanese characters and furigana inside that bubble.
3. Omit page numbers, magazine margins, and non-text OCR noise.
4. $sfxRule
5. Set "shape" to "oval" (speech/thought bubbles), "rect" (narration boxes), or "none" (borderless text/SFX).$glossarySection

Return ONLY a strict JSON array (no markdown fences or commentary):
[{"id": 1, "box_2d": [ymin, xmin, ymax, xmax], "text": "English text", "isSfx": false, "shape": "oval"}]
If there is no translatable text, return [].
        """.trimIndent()

        val contentParts = JSONArray()
            .put(JSONObject().put("type", "text").put("text", prompt))
            .put(
                JSONObject()
                    .put("type", "image_url")
                    .put(
                        "image_url",
                        JSONObject().put("url", "data:image/jpeg;base64,$base64Jpeg")
                    )
            )

        val messages = JSONArray()
            .put(JSONObject().put("role", "user").put("content", contentParts))

        return JSONObject()
            .put("model", modelId)
            .put("temperature", 0.2)
            .put("messages", messages)
            .toString()
    }

    private sealed interface OpenRouterHttpResult {
        data class Success(val body: String) : OpenRouterHttpResult
        data class AuthError(val code: Int, val detail: String) : OpenRouterHttpResult
        data class TransientError(val code: Int, val detail: String) : OpenRouterHttpResult
        data class ModelError(val code: Int, val detail: String) : OpenRouterHttpResult
    }

    private fun executeRequest(apiKey: String, payload: String): OpenRouterHttpResult {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doInput = true
                doOutput = true
                setRequestProperty("Authorization", "Bearer $apiKey")
                setRequestProperty("HTTP-Referer", REFERER)
                setRequestProperty("X-Title", APP_TITLE)
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Accept", "application/json")
            }

            OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payload)
                writer.flush()
            }

            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.let { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { it.readText() }
            }.orEmpty()

            if (code in 200..299) {
                OpenRouterHttpResult.Success(body)
            } else {
                val msg = extractErrorMessage(body) ?: "HTTP $code"
                when {
                    code == 401 || code == 403 -> OpenRouterHttpResult.AuthError(code, msg)
                    code == 429 || code in 500..599 -> OpenRouterHttpResult.TransientError(code, msg)
                    else -> OpenRouterHttpResult.ModelError(code, msg)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SocketTimeoutException) {
            OpenRouterHttpResult.TransientError(504, e.localizedMessage ?: "Request timed out")
        } catch (e: IOException) {
            OpenRouterHttpResult.TransientError(503, e.localizedMessage ?: "Network error")
        } catch (e: Exception) {
            OpenRouterHttpResult.TransientError(503, e.localizedMessage ?: "Unexpected OpenRouter error")
        } finally {
            connection?.disconnect()
        }
    }

    private fun extractErrorMessage(body: String): String? {
        if (body.isBlank()) return null
        return try {
            JSONObject(body).optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractAssistantContent(rawBody: String): String {
        return try {
            val root = JSONObject(rawBody)
            val choices = root.optJSONArray("choices") ?: return ""
            if (choices.length() == 0) return ""
            val message = choices.optJSONObject(0)?.optJSONObject("message") ?: return ""
            val rawContent = message.opt("content")
            when (rawContent) {
                is String -> rawContent
                is JSONArray -> buildString {
                    for (i in 0 until rawContent.length()) {
                        val part = rawContent.optJSONObject(i) ?: continue
                        val t = part.optString("text", "")
                        if (t.isNotBlank()) {
                            if (isNotEmpty()) append('\n')
                            append(t)
                        }
                    }
                }
                else -> ""
            }
        } catch (_: Exception) {
            ""
        }
    }
}
