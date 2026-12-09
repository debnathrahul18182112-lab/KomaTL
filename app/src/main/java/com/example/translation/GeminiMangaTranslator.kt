package com.example.translation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.example.data.ApiKeyEntry
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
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
        val isMissingKey: Boolean = false
    ) : PageTranslationResult
}

/**
 * Hybrid On-Device Japanese OCR + Gemini Vision REST translator using standard HttpURLConnection
 * and org.json. Runs ML Kit Japanese OCR first to anchor exact glyph pixel boxes, sends the manga
 * page + numbered OCR blocks to Gemini for contextual translation and box_2d refinement, and
 * supports AQ.* and AIza* Google AI Studio keys, live model discovery, anime-safe BLOCK_NONE
 * safety settings, thinking-part filtering, 503 high-demand auto-fallback, and 429 key rotation.
 */
class GeminiMangaTranslator {

    companion object {
        const val DEFAULT_MODEL_ID = "gemini-3.5-flash-lite"
        private const val FALLBACK_MODEL_ID = "gemini-3.5-flash-lite"
        private const val MAX_API_IMAGE_DIM = 1800
        private const val API_JPEG_QUALITY = 86
        private const val CONNECT_TIMEOUT_MS = 25_000
        private const val READ_TIMEOUT_MS = 90_000
        private val BACKOFF_SECONDS = intArrayOf(5, 10, 20, 30, 30)
        private val OVERLOAD_BACKOFF_SECONDS = intArrayOf(3, 6)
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
        onStatusUpdate: (status: String, activeKeyIndex: Int) -> Unit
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
        var activeModelId = requestedModelId
        var hasFallenBackToLite = activeModelId.equals(FALLBACK_MODEL_ID, ignoreCase = true)

        // Stage 1: On-device ML Kit Japanese OCR to anchor exact pixel bounding boxes
        onStatusUpdate("Scanning Japanese text (OCR)…", currentKeyIdx)
        val ocrBlocks = ocrDetector.detectBlocks(imageFile)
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

        val requestPayload = buildRequestJson(base64Image, translateSfx, ocrBlocks)
        var retryRound = 0
        var overloadRound = 0

        while (true) {
            ensureActive()

            var allKeysRateLimited = true
            var sawServerOverload = false
            var lastErrorMessage = "Translation request failed."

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

                    is HttpCallResult.ServerOverloaded -> {
                        allKeysRateLimited = false
                        sawServerOverload = true
                        lastErrorMessage = "Model \"$activeModelId\" is experiencing high demand (${httpResult.httpCode})."
                        break
                    }

                    is HttpCallResult.RateLimited -> {
                        lastErrorMessage = httpResult.detail
                        if (attemptOffset < totalKeys - 1) {
                            val nextIdx = (keyIdx + 1) % totalKeys
                            onStatusUpdate(
                                "Key #${keyIdx + 1} quota reached — rotating to Key #${nextIdx + 1}…",
                                nextIdx
                            )
                        }
                    }

                    is HttpCallResult.AuthError -> {
                        allKeysRateLimited = false
                        lastErrorMessage = "Key #${keyIdx + 1} rejected: ${httpResult.detail}"
                        if (attemptOffset < totalKeys - 1) {
                            val nextIdx = (keyIdx + 1) % totalKeys
                            onStatusUpdate(
                                "Key #${keyIdx + 1} unauthorized — trying Key #${nextIdx + 1}…",
                                nextIdx
                            )
                        }
                    }

                    is HttpCallResult.FatalError -> {
                        allKeysRateLimited = false
                        lastErrorMessage = if (httpResult.httpCode == 404) {
                            "Model \"$activeModelId\" is not enabled on this API key (404). Open Settings and tap \"Detect Models\" to pick a supported model."
                        } else {
                            httpResult.detail
                        }
                        if (httpResult.httpCode in 400..499 && httpResult.httpCode != 429) {
                            return@withContext PageTranslationResult.Failure(lastErrorMessage)
                        }
                    }
                }
            }

            if (sawServerOverload) {
                if (overloadRound < OVERLOAD_BACKOFF_SECONDS.size) {
                    val waitSec = OVERLOAD_BACKOFF_SECONDS[overloadRound]
                    overloadRound++
                    for (remaining in waitSec downTo 1) {
                        ensureActive()
                        onStatusUpdate(
                            "$activeModelId high demand (503) — retrying in ${remaining}s ($overloadRound/${OVERLOAD_BACKOFF_SECONDS.size})…",
                            currentKeyIdx
                        )
                        delay(1_000L)
                    }
                    continue
                } else if (!hasFallenBackToLite) {
                    hasFallenBackToLite = true
                    activeModelId = FALLBACK_MODEL_ID
                    overloadRound = 0
                    retryRound = 0
                    onStatusUpdate(
                        "$requestedModelId is busy (503) — switching seamlessly to $FALLBACK_MODEL_ID…",
                        currentKeyIdx
                    )
                    delay(600L)
                    continue
                } else {
                    return@withContext PageTranslationResult.Failure(
                        "Gemini servers are temporarily overloaded (503). Please try again in a moment."
                    )
                }
            }

            if (allKeysRateLimited && autoRetryRateLimit && retryRound < BACKOFF_SECONDS.size) {
                if (!hasFallenBackToLite && retryRound >= 1) {
                    hasFallenBackToLite = true
                    activeModelId = FALLBACK_MODEL_ID
                    retryRound = 0
                    onStatusUpdate(
                        "$requestedModelId hit rate limit — switching to $FALLBACK_MODEL_ID…",
                        currentKeyIdx
                    )
                    delay(600L)
                    continue
                }
                val waitSec = BACKOFF_SECONDS[retryRound]
                retryRound++
                for (remaining in waitSec downTo 1) {
                    ensureActive()
                    onStatusUpdate(
                        "Rate limit reached — retrying in ${remaining}s (attempt $retryRound/${BACKOFF_SECONDS.size})…",
                        currentKeyIdx
                    )
                    delay(1_000L)
                }
                currentKeyIdx = (currentKeyIdx + 1) % totalKeys
            } else {
                val msg = if (allKeysRateLimited) {
                    "Model \"$activeModelId\" hit quota/rate limit (429). Try gemini-3.5-flash-lite or tap \"Detect Models\" in Settings."
                } else {
                    lastErrorMessage
                }
                return@withContext PageTranslationResult.Failure(msg)
            }
        }
        @Suppress("UNREACHABLE_CODE")
        PageTranslationResult.Failure("Translation failed.")
    }

    private fun encodeDownscaledJpegBase64(file: File): String {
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

        val maxSide = max(decoded.width, decoded.height)
        val finalBitmap = if (maxSide > MAX_API_IMAGE_DIM) {
            val scale = MAX_API_IMAGE_DIM.toFloat() / maxSide.toFloat()
            val targetW = (decoded.width * scale).roundToInt().coerceAtLeast(1)
            val targetH = (decoded.height * scale).roundToInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
            if (scaled !== decoded) {
                decoded.recycle()
            }
            scaled
        } else {
            decoded
        }

        return try {
            val baos = ByteArrayOutputStream()
            finalBitmap.compress(Bitmap.CompressFormat.JPEG, API_JPEG_QUALITY, baos)
            Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        } finally {
            finalBitmap.recycle()
        }
    }

    private fun buildRequestJson(
        base64Jpeg: String,
        translateSfx: Boolean,
        ocrBlocks: List<OcrBlock>
    ): String {
        val sfxRule = if (translateSfx) {
            "Also include major handwritten sound effects (SFX) with \"isSfx\": true and \"shape\": \"none\". Keep SFX concise (1-2 words such as SLAM, WHOOSH, FWOOO)."
        } else {
            "Do NOT include handwritten sound effects (SFX / onomatopoeia) — omit any OCR block that is purely SFX, and translate ONLY speech bubbles, thought bubbles, shout bubbles, narration boxes, and chapter titles."
        }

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
   a) For EVERY numbered OCR block that contains real dialogue, thought, narration, or (if SFX enabled) sound effects, return its matching "id", its exact refined "box_2d": [ymin, xmin, ymax, xmax] (integers 0..1000) tightly covering ALL Japanese characters AND furigana inside that bubble WITHOUT extending onto character faces, hair, or outside the bubble border, and its natural English translation in "text".
   b) Omit page numbers, magazine margins, scanlator watermarks, or stray non-text OCR noise completely (do NOT return those IDs).
   c) Visually inspect EVERY panel from TOP to BOTTOM, RIGHT to LEFT and ALSO add any valid speech bubble, narration box, chapter title, or (if SFX enabled) SFX that OCR missed — set "id": -1 with accurate "box_2d" coordinates tightly covering all Japanese characters and furigana inside that bubble.
   d) If two OCR blocks split a single speech bubble, combine their full translation under the primary OCR block's "id" and set "box_2d" to tightly cover all Japanese text and furigana inside that bubble (omitting the redundant fragment ID).
2. $sfxRule
3. Set "shape" to:
   - "oval" for rounded, oval, cloud, double-lobed, or spiky speech/thought bubbles
   - "rect" for rectangular narration or caption boxes
   - "none" for borderless text floating directly over artwork or sound effects
4. TRANSLATION QUALITY:
   - Translate into crisp, natural, punchy, idiomatic English manga dialogue (use contractions like WE'VE, CAN'T, YOU'D, WON'T).
   - Never output robotic literal phrasing, romaji, or translator notes.
   - Keep dialogue concise and accurate so it fits cleanly inside each speech bubble.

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
        data class ServerOverloaded(val httpCode: Int, val detail: String) : HttpCallResult
        data class RateLimited(val detail: String) : HttpCallResult
        data class AuthError(val detail: String) : HttpCallResult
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
                    code == 503 || code == 500 || code == 502 || code == 504 ||
                        lower.contains("high demand") ||
                        lower.contains("unavailable") ||
                        lower.contains("overloaded") ||
                        lower.contains("try again later") ->
                        HttpCallResult.ServerOverloaded(code, apiErrorMsg)

                    code == 429 || lower.contains("resource_exhausted") || lower.contains("quota") ->
                        HttpCallResult.RateLimited(apiErrorMsg)

                    code == 401 || code == 403 || lower.contains("api_key_invalid") ->
                        HttpCallResult.AuthError(apiErrorMsg)

                    else -> HttpCallResult.FatalError(code, "Gemini API error ($code): $apiErrorMsg")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            HttpCallResult.FatalError(
                httpCode = -1,
                detail = "Network error: ${e.localizedMessage ?: "Unable to reach Gemini API"}"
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

    private fun parseBubblesJsonArray(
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
        return results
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
