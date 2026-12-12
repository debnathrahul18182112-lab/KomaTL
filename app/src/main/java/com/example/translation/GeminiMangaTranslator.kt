package com.example.translation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.example.data.ApiKeyEntry
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class TranslatedBubble(
    val ymin: Int,
    val xmin: Int,
    val ymax: Int,
    val xmax: Int,
    val text: String,
    val isSfx: Boolean,
    val shape: String = "oval",
    val id: Int = -1,
    val ocrYmin: Int? = null,
    val ocrXmin: Int? = null,
    val ocrYmax: Int? = null,
    val ocrXmax: Int? = null,
    val eraseYmin: Int = ymin,
    val eraseXmin: Int = xmin,
    val eraseYmax: Int = ymax,
    val eraseXmax: Int = xmax
)

data class DiscoveredModel(
    val id: String,
    val displayName: String
)

sealed interface ModelDiscoveryResult {
    data class Success(val models: List<DiscoveredModel>) : ModelDiscoveryResult
    data class Error(val message: String) : ModelDiscoveryResult
}

sealed interface PageTranslationResult {
    data class Success(
        val bubbles: List<TranslatedBubble>,
        val usedKeyIndex: Int
    ) : PageTranslationResult

    data class Failure(
        val message: String,
        val isMissingKey: Boolean = false,
        val isPermanentAuthError: Boolean = false,
        val isTransientError: Boolean = false
    ) : PageTranslationResult
}

/**
 * Hybrid On-Device Japanese OCR + Gemini Vision REST translator using standard HttpURLConnection
 * and org.json. Runs ML Kit Japanese OCR first to anchor exact glyph pixel boxes, sends a fast,
 * lightweight manga page (max 1200px, JPEG 78) + numbered OCR blocks to Gemini, and automatically
 * rotates across API keys and Free-Tier models (gemini-3.5-flash-lite, gemini-4-hydrogen,
 * gemini-3.8-flash) with generous exponential backoff on HTTP 503/502/504/429 or timeouts.
 */
class GeminiMangaTranslator {

    companion object {
        const val DEFAULT_MODEL_ID = "gemini-3.5-flash-lite"
        private val FREE_TIER_FALLBACK_MODELS = listOf(
            "gemini-3.5-flash-lite",
            "gemini-4-hydrogen",
            "gemini-3.8-flash"
        )
        private const val MAX_API_IMAGE_DIM = 1200
        private const val API_JPEG_QUALITY = 78
        private const val CONNECT_TIMEOUT_MS = 25_000
        private const val READ_TIMEOUT_MS = 90_000
        private val TRANSIENT_BACKOFF_SECONDS = intArrayOf(5, 10, 20, 30, 45, 45)
    }

    private val ocrDetector = JapaneseOcrDetector()

    /**
     * Queries Google's /v1beta/models endpoint using the user's API key to return the exact
     * list of Gemini generateContent models enabled on that key.
     */
    suspend fun fetchAvailableModels(apiKey: String): ModelDiscoveryResult = withContext(Dispatchers.IO) {
        val cleanedKey = apiKey.trim()
        if (cleanedKey.isEmpty()) {
            return@withContext ModelDiscoveryResult.Error("Add a Gemini API key first.")
        }

        val encodedKey = URLEncoder.encode(cleanedKey, "UTF-8")
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models?key=$encodedKey&pageSize=100"
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = 25_000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("x-goog-api-key", cleanedKey)
            }

            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.let { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { it.readText() }
            }.orEmpty()

            if (code !in 200..299) {
                val msg = extractApiErrorMessage(body) ?: "HTTP $code"
                return@withContext ModelDiscoveryResult.Error("Could not list models ($code): $msg")
            }

            val root = JSONObject(body)
            val arr = root.optJSONArray("models") ?: JSONArray()
            val discovered = mutableListOf<DiscoveredModel>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val rawName = obj.optString("name", "")
                val id = rawName.removePrefix("models/").trim()
                if (!id.startsWith("gemini-", ignoreCase = true)) continue
                if (id.contains("embedding", ignoreCase = true) ||
                    id.contains("tts", ignoreCase = true) ||
                    id.contains("imagen", ignoreCase = true) ||
                    id.contains("aqa", ignoreCase = true) ||
                    id.contains("audio", ignoreCase = true)
                ) {
                    continue
                }

                val methods = obj.optJSONArray("supportedGenerationMethods")
                var supportsGenerate = false
                if (methods != null) {
                    for (m in 0 until methods.length()) {
                        if (methods.optString(m) == "generateContent") {
                            supportsGenerate = true
                            break
                        }
                    }
                }
                if (!supportsGenerate) continue

                val displayName = obj.optString("displayName", id).ifBlank { id }
                discovered.add(DiscoveredModel(id = id, displayName = displayName))
            }

            val sorted = discovered.sortedByDescending { it.id }
            if (sorted.isEmpty()) {
                ModelDiscoveryResult.Error("No compatible Gemini vision models were returned for this API key.")
            } else {
                ModelDiscoveryResult.Success(sorted)
            }
        } catch (e: Exception) {
            ModelDiscoveryResult.Error(
                "Could not fetch models: ${e.localizedMessage ?: "Network error"}"
            )
        } finally {
            connection?.disconnect()
        }
    }

    suspend fun translatePage(
        imageFile: File,
        apiKeys: List<ApiKeyEntry>,
        startingKeyIndex: Int,
        modelId: String = DEFAULT_MODEL_ID,
        translateSfx: Boolean,
        autoRetryRateLimit: Boolean,
        onStatusUpdate: (status: String, activeKeyIndex: Int) -> Unit,
        precomputedOcrBlocks: List<OcrBlock>? = null,
        maxTransientRounds: Int? = null,
        characterGlossary: String = ""
    ): PageTranslationResult = withContext(Dispatchers.IO) {
        if (apiKeys.isEmpty()) {
            return@withContext PageTranslationResult.Failure(
                message = "No Gemini API key configured. Add a key in Settings to start translating.",
                isMissingKey = true
            )
        }

        if (!imageFile.exists() || imageFile.length() == 0L) {
            return@withContext PageTranslationResult.Failure("Source page image is missing.")
        }

        val totalKeys = apiKeys.size
        var currentKeyIdx = startingKeyIndex.floorMod(totalKeys)

        val requestedModelId = modelId.trim().ifEmpty { DEFAULT_MODEL_ID }
        // Smart Free-Tier model rotation: start with user's selected model, then cycle cleanly
        // through gemini-3.5-flash-lite, gemini-4-hydrogen, and gemini-3.8-flash (distinct, in order)
        val modelRotation = buildList {
            add(requestedModelId)
            for (candidate in FREE_TIER_FALLBACK_MODELS) {
                if (none { it.equals(candidate, ignoreCase = true) }) {
                    add(candidate)
                }
            }
        }
        val unsupportedModels = mutableSetOf<String>()

        // Stage 1: On-device ML Kit Japanese OCR to anchor exact pixel bounding boxes
        val ocrBlocks = precomputedOcrBlocks ?: run {
            onStatusUpdate("Scanning Japanese text (OCR)…", currentKeyIdx)
            ocrDetector.detectBlocks(imageFile)
        }
        ensureActive()

        val base64Image = try {
            encodeDownscaledJpegBase64(imageFile)
        } catch (_: OutOfMemoryError) {
            return@withContext PageTranslationResult.Failure("Image is too large to decode safely.")
        } catch (e: Exception) {
            return@withContext PageTranslationResult.Failure(
                "Could not prepare image for translation: ${e.localizedMessage ?: "Unknown error"}"
            )
        }

        val requestPayload = buildRequestJson(base64Image, translateSfx, ocrBlocks, characterGlossary)
        val maxRounds = (maxTransientRounds ?: TRANSIENT_BACKOFF_SECONDS.size)
            .coerceIn(0, TRANSIENT_BACKOFF_SECONDS.size)
        var round = 0
        var modelStartIdx = 0

        while (true) {
            ensureActive()

            val activeModels = modelRotation.filterNot { it in unsupportedModels }
            if (activeModels.isEmpty()) {
                return@withContext PageTranslationResult.Failure(
                    message = "No compatible Gemini models are enabled on your API key. Open Settings and tap \"Detect Models\".",
                    isPermanentAuthError = true
                )
            }

            var sawTransientError = false
            var sawAuthError = false
            var lastTransientCode = 503
            var lastTransientLabel = "Server busy (503)"
            var lastErrorMessage = "Translation request failed."
            var hadNonAuthResult = false

            // Rotate across every available Free-Tier model within the round before backing off
            for (modelOffset in activeModels.indices) {
                ensureActive()
                val activeModelId = activeModels[(modelStartIdx + modelOffset) % activeModels.size]
                if (modelOffset > 0) {
                    onStatusUpdate(
                        "Switching to $activeModelId…",
                        currentKeyIdx
                    )
                }

                var modelSupported = true
                var modelAllKeysAuthFailed = true

                for (attemptOffset in 0 until totalKeys) {
                    ensureActive()
                    val keyIdx = (currentKeyIdx + attemptOffset) % totalKeys
                    val apiKey = apiKeys[keyIdx].key.trim()
                    if (apiKey.isEmpty()) continue

                    onStatusUpdate(
                        "Translating with $activeModelId (Key #${keyIdx + 1}/$totalKeys)…",
                        keyIdx
                    )

                    val httpResult = executeGeminiRequest(
                        modelId = activeModelId,
                        apiKey = apiKey,
                        payload = requestPayload
                    )

                    when (httpResult) {
                        is HttpCallResult.Success -> {
                            val bubbles = parseBubblesFromResponse(httpResult.responseBody, ocrBlocks)
                            return@withContext PageTranslationResult.Success(
                                bubbles = bubbles,
                                usedKeyIndex = keyIdx
                            )
                        }

                        is HttpCallResult.TransientError -> {
                            hadNonAuthResult = true
                            modelAllKeysAuthFailed = false
                            sawTransientError = true
                            lastTransientCode = httpResult.httpCode
                            lastTransientLabel = httpResult.reasonLabel
                            lastErrorMessage = httpResult.detail

                            if (httpResult.httpCode == 429 && attemptOffset < totalKeys - 1) {
                                val nextIdx = (keyIdx + 1) % totalKeys
                                onStatusUpdate(
                                    "Key #${keyIdx + 1} rate limit (429) — rotating to Key #${nextIdx + 1}…",
                                    nextIdx
                                )
                                continue
                            }
                            // For 503/502/504/timeout or exhausted 429 keys on this model,
                            // break to immediately try the next fallback Free-Tier model!
                            break
                        }

                        is HttpCallResult.AuthError -> {
                            sawAuthError = true
                            lastErrorMessage = "Key #${keyIdx + 1} rejected (${httpResult.httpCode}): ${httpResult.detail}"
                            // HTTP 403 on a non-lite model can indicate model-tier restriction rather than a dead key
                            if (httpResult.httpCode == 403 &&
                                !activeModelId.equals(DEFAULT_MODEL_ID, ignoreCase = true)
                            ) {
                                modelAllKeysAuthFailed = false
                                hadNonAuthResult = true
                                unsupportedModels.add(activeModelId)
                                modelSupported = false
                                break
                            }
                            if (attemptOffset < totalKeys - 1) {
                                val nextIdx = (keyIdx + 1) % totalKeys
                                onStatusUpdate(
                                    "Key #${keyIdx + 1} unauthorized — trying Key #${nextIdx + 1}…",
                                    nextIdx
                                )
                            }
                        }

                        is HttpCallResult.FatalError -> {
                            hadNonAuthResult = true
                            modelAllKeysAuthFailed = false
                            if (httpResult.httpCode == 400 || httpResult.httpCode == 404) {
                                unsupportedModels.add(activeModelId)
                                modelSupported = false
                                lastErrorMessage =
                                    "Model \"$activeModelId\" unavailable (${httpResult.httpCode}) — trying fallback model…"
                                break
                            }
                            // Any other unexpected status: treat as transient rather than pausing permanently
                            sawTransientError = true
                            lastTransientCode = httpResult.httpCode
                            lastTransientLabel = "Server busy (${httpResult.httpCode})"
                            lastErrorMessage = httpResult.detail
                            break
                        }
                    }
                }

                // Permanent 401/403 across ALL API keys on the default Free-Tier model
                if (modelSupported &&
                    modelAllKeysAuthFailed &&
                    sawAuthError &&
                    !hadNonAuthResult &&
                    activeModelId.equals(DEFAULT_MODEL_ID, ignoreCase = true)
                ) {
                    return@withContext PageTranslationResult.Failure(
                        message = lastErrorMessage,
                        isPermanentAuthError = true
                    )
                }
            }

            // If every single active model & API key failed exclusively with permanent auth errors (401/403)
            if (sawAuthError && !sawTransientError && !hadNonAuthResult) {
                return@withContext PageTranslationResult.Failure(
                    message = lastErrorMessage,
                    isPermanentAuthError = true
                )
            }

            // Transient errors (503, 502, 504, 500, 429, timeout/IOException): generous backoff + rotate key & model
            val allowRetry = sawTransientError && (lastTransientCode != 429 || autoRetryRateLimit)
            if (allowRetry && round < maxRounds) {
                val waitSec = TRANSIENT_BACKOFF_SECONDS[round]
                val displayRound = round + 1
                round++
                for (remaining in waitSec downTo 1) {
                    ensureActive()
                    onStatusUpdate(
                        "$lastTransientLabel — retrying in ${remaining}s (round $displayRound/$maxRounds)…",
                        currentKeyIdx
                    )
                    delay(1_000L)
                }
                currentKeyIdx = (currentKeyIdx + 1) % totalKeys
                modelStartIdx = (modelStartIdx + 1) % activeModels.size.coerceAtLeast(1)
                continue
            }

            return@withContext PageTranslationResult.Failure(
                message = if (sawTransientError) {
                    "$lastTransientLabel — retrying automatically…"
                } else {
                    lastErrorMessage
                },
                isPermanentAuthError = sawAuthError && !sawTransientError,
                isTransientError = sawTransientError
            )
        }
        @Suppress("UNREACHABLE_CODE")
        PageTranslationResult.Failure("Translation failed.", isTransientError = true)
    }

    internal fun encodeDownscaledJpegBase64(file: File): String {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
        val rawW = boundsOpts.outWidth.coerceAtLeast(1)
        val rawH = boundsOpts.outHeight.coerceAtLeast(1)

        var sampleSize = 1
        while (max(rawW / sampleSize, rawH / sampleSize) > MAX_API_IMAGE_DIM * 2) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
            ?: throw IllegalStateException("Could not decode image file")

        var finalBitmap: Bitmap = decoded
        return try {
            val maxSide = max(decoded.width, decoded.height)
            if (maxSide > MAX_API_IMAGE_DIM) {
                val scale = MAX_API_IMAGE_DIM.toFloat() / maxSide.toFloat()
                val targetW = (decoded.width * scale).roundToInt().coerceAtLeast(1)
                val targetH = (decoded.height * scale).roundToInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
                if (scaled !== decoded) {
                    decoded.recycle()
                }
                finalBitmap = scaled
            }

            val baos = ByteArrayOutputStream()
            finalBitmap.compress(Bitmap.CompressFormat.JPEG, API_JPEG_QUALITY, baos)
            Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        } finally {
            if (!finalBitmap.isRecycled) {
                finalBitmap.recycle()
            }
            if (finalBitmap !== decoded && !decoded.isRecycled) {
                decoded.recycle()
            }
        }
    }

    private fun buildRequestJson(
        base64Jpeg: String,
        translateSfx: Boolean,
        ocrBlocks: List<OcrBlock>,
        characterGlossary: String = ""
    ): String {
        val sfxRule = if (translateSfx) {
            "Use \"isSfx\": true ONLY for standalone drawn onomatopoeia/sound effects (e.g., \"BOOM\", \"GRAB\", \"THUMP\", \"SLAM\", \"WHOOSH\") with \"shape\": \"none\". NEVER mark spoken dialogue, shouts, whispers, thought bubbles, or narration as \"isSfx\": true — even if the text is bold, stylized, or colored (red, pink, blue)."
        } else {
            "Do NOT include handwritten sound effects (SFX / onomatopoeia) — omit any OCR block that is purely SFX, and translate ONLY speech bubbles, thought bubbles, shout bubbles, narration boxes, and chapter titles with \"isSfx\": false."
        }

        val glossarySection = characterGlossary.trim().takeIf { it.isNotEmpty() }?.let { glossary ->
            """
            |
            |CHARACTER GENDER & PRONOUN GLOSSARY:
            |$glossary
            |Strictly follow these character names and genders/pronouns; never swap he/him and she/her.
            """.trimMargin()
        }.orEmpty()

        val ocrSection = if (ocrBlocks.isNotEmpty()) {
            buildString {
                appendLine("DETECTED ON-DEVICE JAPANESE OCR BLOCKS (normalized 0..1000 [ymin, xmin, ymax, xmax]):")
                for (block in ocrBlocks) {
                    val safeRaw = JSONObject.quote(block.rawText.take(200))
                    appendLine(
                        "- id=${block.id}, box_2d=[${block.ymin}, ${block.xmin}, ${block.ymax}, ${block.xmax}], rawText=$safeRaw"
                    )
                }
            }.trimEnd()
        } else {
            "DETECTED ON-DEVICE JAPANESE OCR BLOCKS: none detected automatically. Scan every panel on the page carefully from top to bottom, right to left, and use \"id\": -1 for every bubble you find."
        }

        val prompt = """
You are a professional English manga localizer and precision typesetter producing official-quality English manga pages.

$ocrSection

TASK INSTRUCTIONS:
1. Review every numbered OCR block above together with the manga page image:
   a) Return strictly ONE single entry and ONE single "box_2d" per speech bubble, thought bubble, or narration box (NEVER output two overlapping entries for the same speech bubble, and NEVER duplicate spoken text as both dialogue and SFX).
   b) For EVERY valid speech bubble, thought bubble, narration box, or (if SFX enabled) sound effect, return its matching OCR "id" (or -1 if OCR missed it), its exact refined "box_2d": [ymin, xmin, ymax, xmax] (integers 0..1000) covering ALL Japanese characters AND furigana inside that bubble WITHOUT extending onto character faces, hair, or outside the bubble border, and its natural English translation in "text".
   c) Omit page numbers, magazine margins, scanlator watermarks, or stray non-text OCR noise completely (do NOT return those IDs).
   d) Visually inspect EVERY panel from TOP to BOTTOM, RIGHT to LEFT and ALSO add any valid speech bubble, narration box, chapter title, or (if SFX enabled) SFX that OCR missed — set "id": -1 with accurate "box_2d" coordinates covering all Japanese characters and furigana inside that bubble.
   e) If two or more OCR blocks split a single speech bubble, combine their full translation into ONE single entry under the primary OCR block's "id" with "isSfx": false and set "box_2d" to cover all Japanese text and furigana inside that bubble (omitting redundant fragment IDs).
2. STRICT isSfx RULE:
   - ALL spoken dialogue, shouts, whispers, thought bubbles, and narration MUST have "isSfx": false (even colored red/pink/blue text or hand-lettered dialogue inside bubbles).
   - $sfxRule
3. Set "shape" to:
   - "oval" for rounded, oval, cloud, double-lobed, or spiky speech/thought bubbles
   - "rect" for rectangular narration or caption boxes
   - "none" for borderless text floating directly over artwork or sound effects
4. TRANSLATION QUALITY:
   - Translate into crisp, natural, punchy, idiomatic English manga dialogue (use contractions like WE'VE, CAN'T, YOU'D, WON'T).
   - Never output robotic literal phrasing, romaji, or translator notes.
   - Keep dialogue concise and accurate so it fits cleanly inside each speech bubble.$glossarySection

OUTPUT FORMAT:
Return ONLY a strict JSON array matching this exact schema:
[{"id": 1, "box_2d": [ymin, xmin, ymax, xmax], "text": "English text", "isSfx": false, "shape": "oval"}]
If the page has no translatable text, return [].
        """.trimIndent()

        val textPart = JSONObject().put("text", prompt)
        val imagePart = JSONObject().put(
            "inlineData",
            JSONObject()
                .put("mimeType", "image/jpeg")
                .put("data", base64Jpeg)
        )
        val parts = JSONArray().put(textPart).put(imagePart)
        val content = JSONObject().put("parts", parts)

        val generationConfig = JSONObject()
            .put("responseMimeType", "application/json")
            .put("temperature", 0.15)

        val safetySettings = JSONArray()
        listOf(
            "HARM_CATEGORY_HARASSMENT",
            "HARM_CATEGORY_HATE_SPEECH",
            "HARM_CATEGORY_SEXUALLY_EXPLICIT",
            "HARM_CATEGORY_DANGEROUS_CONTENT"
        ).forEach { category ->
            safetySettings.put(
                JSONObject()
                    .put("category", category)
                    .put("threshold", "BLOCK_NONE")
            )
        }

        return JSONObject()
            .put("contents", JSONArray().put(content))
            .put("generationConfig", generationConfig)
            .put("safetySettings", safetySettings)
            .toString()
    }

    private sealed interface HttpCallResult {
        data class Success(val responseBody: String) : HttpCallResult
        data class TransientError(
            val httpCode: Int,
            val reasonLabel: String,
            val detail: String
        ) : HttpCallResult

        data class AuthError(val httpCode: Int, val detail: String) : HttpCallResult
        data class FatalError(val httpCode: Int, val detail: String) : HttpCallResult
    }

    private fun executeGeminiRequest(
        modelId: String,
        apiKey: String,
        payload: String
    ): HttpCallResult {
        val encodedModel = URLEncoder.encode(modelId.trim(), "UTF-8")
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        val endpoint =
            "https://generativelanguage.googleapis.com/v1beta/models/$encodedModel:generateContent?key=$encodedKey"

        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doInput = true
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("x-goog-api-key", apiKey)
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
                HttpCallResult.Success(body)
            } else {
                val apiErrorMsg = extractApiErrorMessage(body) ?: "HTTP $code"
                val lower = (apiErrorMsg + " " + body).lowercase()
                when {
                    code == 503 || code == 502 || code == 504 || code == 500 ||
                        lower.contains("high demand") ||
                        lower.contains("unavailable") ||
                        lower.contains("overloaded") ||
                        lower.contains("try again later") ->
                        HttpCallResult.TransientError(
                            httpCode = code,
                            reasonLabel = "Server busy ($code)",
                            detail = apiErrorMsg
                        )

                    code == 429 || lower.contains("resource_exhausted") || lower.contains("quota") ->
                        HttpCallResult.TransientError(
                            httpCode = 429,
                            reasonLabel = "Server busy (429)",
                            detail = apiErrorMsg
                        )

                    code == 401 || code == 403 || lower.contains("api_key_invalid") ->
                        HttpCallResult.AuthError(code, apiErrorMsg)

                    else -> HttpCallResult.FatalError(code, "Gemini API error ($code): $apiErrorMsg")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SocketTimeoutException) {
            HttpCallResult.TransientError(
                httpCode = 504,
                reasonLabel = "Network timeout",
                detail = e.localizedMessage ?: "Request timed out"
            )
        } catch (e: IOException) {
            HttpCallResult.TransientError(
                httpCode = 503,
                reasonLabel = "Network hiccup",
                detail = e.localizedMessage ?: "Connection interrupted"
            )
        } catch (e: Exception) {
            HttpCallResult.TransientError(
                httpCode = 503,
                reasonLabel = "Temporary network error",
                detail = e.localizedMessage ?: "Unable to reach Gemini API"
            )
        } finally {
            connection?.disconnect()
        }
    }

    private fun extractApiErrorMessage(errorBody: String): String? {
        if (errorBody.isBlank()) return null
        return try {
            val root = JSONObject(errorBody)
            root.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Bulletproof parser that skips thinking parts from Gemini 3.8/4 models, strips accidental
     * markdown fences, parses both "box_2d" and "box" keys safely, and unions/anchors every
     * matched OCR block with its exact ML Kit pixel box so coordinates never drift away from
     * the actual Japanese characters.
     */
    internal fun parseBubblesFromResponse(
        rawResponse: String,
        ocrBlocks: List<OcrBlock> = emptyList()
    ): List<TranslatedBubble> {
        if (rawResponse.isBlank()) return emptyList()

        val candidateText = try {
            val root = JSONObject(rawResponse)
            val candidates = root.optJSONArray("candidates") ?: return emptyList()
            if (candidates.length() == 0) return emptyList()
            val content = candidates.optJSONObject(0)?.optJSONObject("content") ?: return emptyList()
            val parts = content.optJSONArray("parts") ?: return emptyList()
            buildString {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    if (part.optBoolean("thought", false)) continue
                    val partText = part.optString("text", "")
                    if (partText.isNotBlank()) {
                        if (isNotEmpty()) append('\n')
                        append(partText)
                    }
                }
            }
        } catch (_: Exception) {
            return emptyList()
        }

        return parseBubblesJsonArray(candidateText, ocrBlocks)
    }

    internal fun parseBubblesJsonArray(
        modelOutput: String,
        ocrBlocks: List<OcrBlock>
    ): List<TranslatedBubble> {
        var cleaned = modelOutput.trim()
        if (cleaned.isEmpty()) return emptyList()

        if (cleaned.startsWith("```")) {
            val firstNewline = cleaned.indexOf('\n')
            if (firstNewline != -1) {
                cleaned = cleaned.substring(firstNewline + 1)
            }
            val closingFence = cleaned.lastIndexOf("```")
            if (closingFence != -1) {
                cleaned = cleaned.substring(0, closingFence)
            }
            cleaned = cleaned.trim()
        }

        val startIdx = cleaned.indexOf('[')
        val endIdx = cleaned.lastIndexOf(']')
        if (startIdx == -1 || endIdx <= startIdx) return emptyList()

        val arraySlice = cleaned.substring(startIdx, endIdx + 1)
        val jsonArray = try {
            JSONArray(arraySlice)
        } catch (_: Exception) {
            return emptyList()
        }

        val ocrById = ocrBlocks.associateBy { it.id }
        val claimedOcrIds = mutableSetOf<Int>()

        // Pre-scan explicit IDs so implicit fallback matching never steals an already claimed block
        for (i in 0 until jsonArray.length()) {
            val obj = jsonArray.optJSONObject(i) ?: continue
            val id = obj.optInt("id", -1)
            if (id > 0 && ocrById.containsKey(id)) {
                claimedOcrIds.add(id)
            }
        }

        val results = mutableListOf<TranslatedBubble>()
        for (i in 0 until jsonArray.length()) {
            val obj = jsonArray.optJSONObject(i) ?: continue
            val text = obj.optString("text", "")
                .replace("\\n", "\n")
                .replace(Regex("[ \\t]+"), " ")
                .trim()
            if (text.isEmpty()) continue

            val id = obj.optInt("id", -1)
            val isSfx = obj.optBoolean("isSfx", false)
            val shape = obj.optString("shape", if (isSfx) "none" else "oval")
                .lowercase()
                .takeIf { it in setOf("oval", "rect", "none") }
                ?: if (isSfx) "none" else "oval"

            val boxArr = obj.optJSONArray("box_2d") ?: obj.optJSONArray("box")
            val explicitOcr = if (id > 0) ocrById[id] else null

            var gYmin: Int
            var gXmin: Int
            var gYmax: Int
            var gXmax: Int

            if (boxArr != null && boxArr.length() >= 4) {
                val rawYMin = boxArr.optDouble(0, Double.NaN)
                val rawXMin = boxArr.optDouble(1, Double.NaN)
                val rawYMax = boxArr.optDouble(2, Double.NaN)
                val rawXMax = boxArr.optDouble(3, Double.NaN)
                if (rawYMin.isNaN() || rawXMin.isNaN() || rawYMax.isNaN() || rawXMax.isNaN()) {
                    if (explicitOcr == null) continue
                    gYmin = explicitOcr.ymin
                    gXmin = explicitOcr.xmin
                    gYmax = explicitOcr.ymax
                    gXmax = explicitOcr.xmax
                } else {
                    val y1 = rawYMin.roundToInt().coerceIn(0, 1000)
                    val x1 = rawXMin.roundToInt().coerceIn(0, 1000)
                    val y2 = rawYMax.roundToInt().coerceIn(0, 1000)
                    val x2 = rawXMax.roundToInt().coerceIn(0, 1000)
                    gYmin = minOf(y1, y2)
                    gYmax = maxOf(y1, y2)
                    gXmin = minOf(x1, x2)
                    gXmax = maxOf(x1, x2)
                }
            } else if (explicitOcr != null) {
                gYmin = explicitOcr.ymin
                gXmin = explicitOcr.xmin
                gYmax = explicitOcr.ymax
                gXmax = explicitOcr.xmax
            } else {
                continue
            }

            // If Gemini matched an OCR block directly — or if id == -1 yet the box clearly wraps an unclaimed OCR block —
            // anchor & union the box with the exact ML Kit pixel coordinates so it NEVER drifts off the Japanese glyphs!
            val anchorOcr = explicitOcr ?: if (!isSfx) {
                findBestUnclaimedOcrAnchor(
                    ymin = gYmin,
                    xmin = gXmin,
                    ymax = gYmax,
                    xmax = gXmax,
                    ocrBlocks = ocrBlocks,
                    claimedOcrIds = claimedOcrIds
                )?.also { claimedOcrIds.add(it.id) }
            } else {
                null
            }

            val finalYmin: Int
            val finalXmin: Int
            val finalYmax: Int
            val finalXmax: Int

            if (anchorOcr != null) {
                val anchored = anchorBoxWithOcr(
                    gYmin = gYmin,
                    gXmin = gXmin,
                    gYmax = gYmax,
                    gXmax = gXmax,
                    ocr = anchorOcr
                )
                finalYmin = anchored[0]
                finalXmin = anchored[1]
                finalYmax = anchored[2]
                finalXmax = anchored[3]
            } else {
                finalYmin = gYmin
                finalXmin = gXmin
                finalYmax = gYmax
                finalXmax = gXmax
            }

            if (finalYmax - finalYmin < 6 || finalXmax - finalXmin < 6) continue

            // Build the FULL union eraseRect covering Gemini's box_2d PLUS every ML Kit Japanese
            // OCR block that overlaps or sits inside this bubble (even partially), guaranteeing
            // zero stray Japanese kanji or furigana columns are left behind next to the translation.
            var eraseYmin = finalYmin
            var eraseXmin = finalXmin
            var eraseYmax = finalYmax
            var eraseXmax = finalXmax

            var combinedOcrYmin = anchorOcr?.ymin
            var combinedOcrXmin = anchorOcr?.xmin
            var combinedOcrYmax = anchorOcr?.ymax
            var combinedOcrXmax = anchorOcr?.xmax

            if (!isSfx && ocrBlocks.isNotEmpty()) {
                val bubbleArea = max(1, (finalYmax - finalYmin) * (finalXmax - finalXmin))
                for (block in ocrBlocks) {
                    val isExplicitSelf = anchorOcr != null && block.id == anchorOcr.id
                    if (isExplicitSelf) {
                        eraseYmin = min(eraseYmin, block.ymin)
                        eraseXmin = min(eraseXmin, block.xmin)
                        eraseYmax = max(eraseYmax, block.ymax)
                        eraseXmax = max(eraseXmax, block.xmax)
                        continue
                    }

                    val interL = max(finalXmin, block.xmin)
                    val interT = max(finalYmin, block.ymin)
                    val interR = min(finalXmax, block.xmax)
                    val interB = min(finalYmax, block.ymax)
                    val hasOverlap = interR > interL && interB > interT

                    // Also catch immediately adjacent right-side furigana columns (within 6 normalized units)
                    val blockH = max(1, block.ymax - block.ymin)
                    val blockW = max(1, block.xmax - block.xmin)
                    val verticalOverlap = min(finalYmax, block.ymax) - max(finalYmin, block.ymin)
                    val horizGap = max(0, max(finalXmin, block.xmin) - min(finalXmax, block.xmax))
                    val isAdjacentFurigana = !hasOverlap &&
                        block.id !in claimedOcrIds &&
                        horizGap <= 6 &&
                        verticalOverlap >= (blockH * 0.45f).roundToInt() &&
                        blockW <= max(28, ((finalXmax - finalXmin) * 0.45f).roundToInt())

                    if (!hasOverlap && !isAdjacentFurigana) continue

                    val ocrArea = max(1, blockW * blockH)
                    val interArea = if (hasOverlap) (interR - interL) * (interB - interT) else 0
                    val ocrContainment = interArea.toFloat() / ocrArea.toFloat()

                    // Do not steal an OCR block explicitly assigned to a different bubble unless
                    // the majority of it actually sits inside this bubble
                    if (block.id in claimedOcrIds && ocrContainment < 0.50f) continue

                    // Safety guard against accidentally unioning a gigantic cross-panel block
                    val candYmin = min(eraseYmin, block.ymin)
                    val candXmin = min(eraseXmin, block.xmin)
                    val candYmax = max(eraseYmax, block.ymax)
                    val candXmax = max(eraseXmax, block.xmax)
                    val candArea = (candYmax - candYmin) * (candXmax - candXmin)
                    if (candArea > max(bubbleArea, ocrArea) * 2.8f && ocrContainment < 0.40f) {
                        continue
                    }

                    eraseYmin = candYmin
                    eraseXmin = candXmin
                    eraseYmax = candYmax
                    eraseXmax = candXmax

                    combinedOcrYmin = if (combinedOcrYmin == null) block.ymin else min(combinedOcrYmin, block.ymin)
                    combinedOcrXmin = if (combinedOcrXmin == null) block.xmin else min(combinedOcrXmin, block.xmin)
                    combinedOcrYmax = if (combinedOcrYmax == null) block.ymax else max(combinedOcrYmax, block.ymax)
                    combinedOcrXmax = if (combinedOcrXmax == null) block.xmax else max(combinedOcrXmax, block.xmax)
                }
            }

            results.add(
                TranslatedBubble(
                    ymin = finalYmin,
                    xmin = finalXmin,
                    ymax = finalYmax,
                    xmax = finalXmax,
                    text = text,
                    isSfx = isSfx,
                    shape = shape,
                    id = anchorOcr?.id ?: id,
                    ocrYmin = combinedOcrYmin,
                    ocrXmin = combinedOcrXmin,
                    ocrYmax = combinedOcrYmax,
                    ocrXmax = combinedOcrXmax,
                    eraseYmin = eraseYmin.coerceIn(0, 1000),
                    eraseXmin = eraseXmin.coerceIn(0, 1000),
                    eraseYmax = eraseYmax.coerceIn(eraseYmin, 1000),
                    eraseXmax = eraseXmax.coerceIn(eraseXmin, 1000)
                )
            )
        }
        return deduplicateOverlappingBubbles(results, ocrBlocks)
    }

    /**
     * Deduplicates any bubbles whose bounding boxes overlap by > 30% of the smaller box's area,
     * merging them into ONE `isSfx = false` bubble with the union `box_2d`, union `eraseRect`,
     * merged non-duplicate English text, and full coverage of all overlapping ML Kit OCR blocks.
     */
    private fun deduplicateOverlappingBubbles(
        bubbles: List<TranslatedBubble>,
        ocrBlocks: List<OcrBlock>
    ): List<TranslatedBubble> {
        if (bubbles.size <= 1) return bubbles

        val working = bubbles.toMutableList()
        var mergedAny = true
        while (mergedAny) {
            mergedAny = false
            outer@ for (i in 0 until working.size) {
                for (j in i + 1 until working.size) {
                    val a = working[i]
                    val b = working[j]
                    if (overlapRatioOfSmallerBox(a, b) > 0.30f) {
                        working[i] = mergeOverlappingPair(a, b, ocrBlocks)
                        working.removeAt(j)
                        mergedAny = true
                        break@outer
                    }
                }
            }
        }
        return working
    }

    private fun overlapRatioOfSmallerBox(a: TranslatedBubble, b: TranslatedBubble): Float {
        val interL = max(a.xmin, b.xmin)
        val interT = max(a.ymin, b.ymin)
        val interR = min(a.xmax, b.xmax)
        val interB = min(a.ymax, b.ymax)
        if (interR <= interL || interB <= interT) return 0f

        val interArea = (interR - interL) * (interB - interT)
        val areaA = max(1, (a.xmax - a.xmin) * (a.ymax - a.ymin))
        val areaB = max(1, (b.xmax - b.xmin) * (b.ymax - b.ymin))
        val smallerArea = min(areaA, areaB).coerceAtLeast(1)
        return interArea.toFloat() / smallerArea.toFloat()
    }

    private fun mergeOverlappingPair(
        a: TranslatedBubble,
        b: TranslatedBubble,
        ocrBlocks: List<OcrBlock>
    ): TranslatedBubble {
        val uYmin = min(a.ymin, b.ymin).coerceIn(0, 1000)
        val uXmin = min(a.xmin, b.xmin).coerceIn(0, 1000)
        val uYmax = max(a.ymax, b.ymax).coerceIn(uYmin, 1000)
        val uXmax = max(a.xmax, b.xmax).coerceIn(uXmin, 1000)

        var eYmin = min(min(a.eraseYmin, b.eraseYmin), uYmin)
        var eXmin = min(min(a.eraseXmin, b.eraseXmin), uXmin)
        var eYmax = max(max(a.eraseYmax, b.eraseYmax), uYmax)
        var eXmax = max(max(a.eraseXmax, b.eraseXmax), uXmax)

        var ocrYmin = minNullable(a.ocrYmin, b.ocrYmin)
        var ocrXmin = minNullable(a.ocrXmin, b.ocrXmin)
        var ocrYmax = maxNullable(a.ocrYmax, b.ocrYmax)
        var ocrXmax = maxNullable(a.ocrXmax, b.ocrXmax)

        // Ensure every ML Kit OCR block overlapping the merged union box is covered in eraseRect
        val mergedArea = max(1, (uYmax - uYmin) * (uXmax - uXmin))
        for (block in ocrBlocks) {
            val interL = max(uXmin, block.xmin)
            val interT = max(uYmin, block.ymin)
            val interR = min(uXmax, block.xmax)
            val interB = min(uYmax, block.ymax)
            if (interR <= interL || interB <= interT) continue

            val ocrArea = max(1, (block.xmax - block.xmin) * (block.ymax - block.ymin))
            val interArea = (interR - interL) * (interB - interT)
            val ocrContainment = interArea.toFloat() / ocrArea.toFloat()
            val candYmin = min(eYmin, block.ymin)
            val candXmin = min(eXmin, block.xmin)
            val candYmax = max(eYmax, block.ymax)
            val candXmax = max(eXmax, block.xmax)
            val candArea = (candYmax - candYmin) * (candXmax - candXmin)
            if (candArea > max(mergedArea, ocrArea) * 2.8f && ocrContainment < 0.40f) continue

            eYmin = candYmin
            eXmin = candXmin
            eYmax = candYmax
            eXmax = candXmax
            ocrYmin = minNullable(ocrYmin, block.ymin)
            ocrXmin = minNullable(ocrXmin, block.xmin)
            ocrYmax = maxNullable(ocrYmax, block.ymax)
            ocrXmax = maxNullable(ocrXmax, block.xmax)
        }

        val mergedShape = when {
            a.shape == "rect" || b.shape == "rect" -> "rect"
            a.shape == "oval" || b.shape == "oval" -> "oval"
            else -> "oval"
        }

        val mergedText = mergeNonDuplicateBubbleText(a, b)
        val mergedId = when {
            a.id > 0 -> a.id
            b.id > 0 -> b.id
            else -> -1
        }

        return TranslatedBubble(
            ymin = uYmin,
            xmin = uXmin,
            ymax = uYmax,
            xmax = uXmax,
            text = mergedText,
            isSfx = false,
            shape = mergedShape,
            id = mergedId,
            ocrYmin = ocrYmin,
            ocrXmin = ocrXmin,
            ocrYmax = ocrYmax,
            ocrXmax = ocrXmax,
            eraseYmin = eYmin.coerceIn(0, 1000),
            eraseXmin = eXmin.coerceIn(0, 1000),
            eraseYmax = eYmax.coerceIn(eYmin, 1000),
            eraseXmax = eXmax.coerceIn(eXmin, 1000)
        )
    }

    private fun mergeNonDuplicateBubbleText(a: TranslatedBubble, b: TranslatedBubble): String {
        val ta = a.text.trim()
        val tb = b.text.trim()
        if (ta.isEmpty()) return tb
        if (tb.isEmpty()) return ta

        val normA = ta.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
        val normB = tb.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

        if (normA == normB) {
            return if (!a.isSfx && b.isSfx) ta else if (a.isSfx && !b.isSfx) tb else if (ta.length >= tb.length) ta else tb
        }
        if (normA.isNotEmpty() && normB.contains(normA)) return tb
        if (normB.isNotEmpty() && normA.contains(normB)) return ta

        // If one was misclassified as SFX overlapping real dialogue with shorter noise, prefer the dialogue
        if (!a.isSfx && b.isSfx && tb.length <= ta.length) return ta
        if (a.isSfx && !b.isSfx && ta.length <= tb.length) return tb

        // Manga reads right-to-left, then top-to-bottom
        val aCx = (a.xmin + a.xmax) / 2
        val bCx = (b.xmin + b.xmax) / 2
        val aCy = (a.ymin + a.ymax) / 2
        val bCy = (b.ymin + b.ymax) / 2
        val aFirst = if (abs(aCx - bCx) > 25) aCx > bCx else aCy <= bCy
        return if (aFirst) "$ta $tb" else "$tb $ta"
    }

    private fun minNullable(a: Int?, b: Int?): Int? = when {
        a == null -> b
        b == null -> a
        else -> min(a, b)
    }

    private fun maxNullable(a: Int?, b: Int?): Int? = when {
        a == null -> b
        b == null -> a
        else -> max(a, b)
    }

    /**
     * Anchors Gemini's refined box_2d against the exact ML Kit OCR pixel bounding box:
     * - If Gemini drifted far away from the OCR block (zero overlap & distant centers), snaps back to OCR.
     * - Otherwise unions both boxes so 100% of OCR glyphs AND any adjacent furigana spotted by Gemini
     *   are covered, while clamping Gemini's outward expansion so it cannot bleed onto character art.
     */
    private fun anchorBoxWithOcr(
        gYmin: Int,
        gXmin: Int,
        gYmax: Int,
        gXmax: Int,
        ocr: OcrBlock
    ): IntArray {
        val ocrW = (ocr.xmax - ocr.xmin).coerceAtLeast(12)
        val ocrH = (ocr.ymax - ocr.ymin).coerceAtLeast(12)

        val interL = max(gXmin, ocr.xmin)
        val interT = max(gYmin, ocr.ymin)
        val interR = min(gXmax, ocr.xmax)
        val interB = min(gYmax, ocr.ymax)
        val hasOverlap = interR > interL && interB > interT

        val gCx = (gXmin + gXmax) / 2
        val gCy = (gYmin + gYmax) / 2
        val oCx = (ocr.xmin + ocr.xmax) / 2
        val oCy = (ocr.ymin + ocr.ymax) / 2

        val maxAllowedDriftX = max((ocrW * 1.35f).roundToInt(), 75)
        val maxAllowedDriftY = max((ocrH * 1.25f).roundToInt(), 75)

        if (!hasOverlap && (abs(gCx - oCx) > maxAllowedDriftX || abs(gCy - oCy) > maxAllowedDriftY)) {
            return intArrayOf(ocr.ymin, ocr.xmin, ocr.ymax, ocr.xmax)
        }

        // Allow Gemini to refine outward slightly for furigana/bubble edges, but clamp tightly so it cannot drift onto faces/hair
        val maxExpandX = (ocrW * 0.50f).roundToInt().coerceIn(16, 85)
        val maxExpandY = (ocrH * 0.40f).roundToInt().coerceIn(16, 75)

        val clampedGYmin = gYmin.coerceIn((ocr.ymin - maxExpandY).coerceAtLeast(0), ocr.ymax)
        val clampedGXmin = gXmin.coerceIn((ocr.xmin - maxExpandX).coerceAtLeast(0), ocr.xmax)
        val clampedGYmax = gYmax.coerceIn(ocr.ymin, (ocr.ymax + maxExpandY).coerceAtMost(1000))
        val clampedGXmax = gXmax.coerceIn(ocr.xmin, (ocr.xmax + maxExpandX).coerceAtMost(1000))

        // Union guarantees every single pixel detected by ML Kit OCR is inside the final box
        val finalYmin = min(ocr.ymin, clampedGYmin).coerceIn(0, 1000)
        val finalXmin = min(ocr.xmin, clampedGXmin).coerceIn(0, 1000)
        val finalYmax = max(ocr.ymax, clampedGYmax).coerceIn(finalYmin, 1000)
        val finalXmax = max(ocr.xmax, clampedGXmax).coerceIn(finalXmin, 1000)

        return intArrayOf(finalYmin, finalXmin, finalYmax, finalXmax)
    }

    private fun findBestUnclaimedOcrAnchor(
        ymin: Int,
        xmin: Int,
        ymax: Int,
        xmax: Int,
        ocrBlocks: List<OcrBlock>,
        claimedOcrIds: Set<Int>
    ): OcrBlock? {
        val gArea = max(1, (ymax - ymin) * (xmax - xmin))
        var best: OcrBlock? = null
        var bestScore = 0f

        for (block in ocrBlocks) {
            if (block.id in claimedOcrIds) continue
            val interL = max(xmin, block.xmin)
            val interT = max(ymin, block.ymin)
            val interR = min(xmax, block.xmax)
            val interB = min(ymax, block.ymax)
            if (interR <= interL || interB <= interT) continue

            val interArea = (interR - interL) * (interB - interT)
            val ocrArea = max(1, (block.ymax - block.ymin) * (block.xmax - block.xmin))
            val ocrContainment = interArea.toFloat() / ocrArea.toFloat()
            val iou = interArea.toFloat() / (gArea + ocrArea - interArea).coerceAtLeast(1).toFloat()

            // Must cover a meaningful share of the OCR block and not be a giant unrelated box
            if ((ocrContainment >= 0.55f || iou >= 0.30f) && gArea <= ocrArea * 4.5f) {
                val score = iou + ocrContainment * 0.5f
                if (score > bestScore) {
                    bestScore = score
                    best = block
                }
            }
        }
        return best
    }

    private fun Int.floorMod(mod: Int): Int {
        if (mod <= 0) return 0
        val r = this % mod
        return if (r < 0) r + mod else r
    }
}
