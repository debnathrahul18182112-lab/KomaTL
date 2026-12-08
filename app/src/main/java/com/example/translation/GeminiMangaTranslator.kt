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
import kotlin.math.max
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
    val shape: String = "oval"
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
 * Gemini Vision REST translator using standard HttpURLConnection and org.json.
 * Supports AQ.* and AIza* Google AI Studio keys, live model discovery, anime-safe BLOCK_NONE
 * safety settings, thinking-part filtering, multi-key rotation, and 429 exponential backoff.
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

        val requestedModelId = modelId.trim().ifEmpty { DEFAULT_MODEL_ID }
        var activeModelId = requestedModelId
        var hasFallenBackToLite = activeModelId.equals(FALLBACK_MODEL_ID, ignoreCase = true)

        val base64Image = try {
            encodeDownscaledJpegBase64(imageFile)
        } catch (e: OutOfMemoryError) {
            return@withContext PageTranslationResult.Failure("Image is too large to decode safely.")
        } catch (e: Exception) {
            return@withContext PageTranslationResult.Failure(
                "Could not prepare image for translation: ${e.localizedMessage ?: "Unknown error"}"
            )
        }

        val requestPayload = buildRequestJson(base64Image, translateSfx)
        val totalKeys = apiKeys.size
        var currentKeyIdx = startingKeyIndex.floorMod(totalKeys)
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
                        val bubbles = parseBubblesFromResponse(httpResult.responseBody)
                        return@withContext PageTranslationResult.Success(
                            bubbles = bubbles,
                            usedKeyIndex = keyIdx
                        )
                    }

                    is HttpCallResult.ServerOverloaded -> {
                        allKeysRateLimited = false
                        sawServerOverload = true
                        lastErrorMessage = "Model \"$activeModelId\" is experiencing high demand (${httpResult.httpCode})."
                        // 503 high-demand is model-wide, no need to burn through every key immediately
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

    private fun buildRequestJson(base64Jpeg: String, translateSfx: Boolean): String {
        val sfxRule = if (translateSfx) {
            "Also detect major handwritten sound effects (SFX) and set \"isSfx\": true, \"shape\": \"none\". Keep SFX translations short (1-2 words like FWOOO, SLAM, WHOOSH)."
        } else {
            "Do NOT include handwritten sound effects (SFX / onomatopoeia) — translate ONLY speech bubbles, thought bubbles, narration boxes, and chapter titles."
        }

        val prompt = """
You are a professional English manga localizer and typesetter producing clean official-quality English manga pages.
Systematically scan EVERY panel on this page from TOP to BOTTOM, RIGHT to LEFT.
Detect and translate EVERY SINGLE speech bubble, thought bubble, shout bubble, narration caption box, and chapter title box — DO NOT SKIP ANY BUBBLE (including small bubbles, side bubbles, or short exclamations).
$sfxRule

CRITICAL BOUNDING BOX RULES:
1. For EVERY speech/thought/shout bubble, "box": [ymin, xmin, ymax, xmax] MUST completely cover ALL Japanese characters and furigana inside that bubble AND span the full clean interior width and height of the bubble (from inner left wall to inner right wall, inner top wall to inner bottom wall — NEVER leave half of a bubble or stray kana outside the box!).
2. Stay inside the bubble's black outline so you do not cover faces or hair.
3. Set "shape" to:
   - "oval" for normal rounded, oval, cloud, double-lobed, or spiky speech/thought bubbles
   - "rect" for rectangular narration or caption boxes
   - "none" for borderless text floating directly over artwork or sound effects
4. Merge all vertical columns of text belonging to the SAME single speech bubble into ONE combined bounding box and ONE English translation.

TRANSLATION RULES:
1. Translate into crisp, natural, punchy, idiomatic English manga dialogue (use natural contractions like WE'VE, CAN'T, YOU'D, WON'T; sound like an official English manga volume).
2. NEVER output robotic literal phrasing, NEVER output romaji, NEVER output translator notes.
3. Ignore tiny page numbers, magazine margins, and scanlator watermarks.
4. Keep English dialogue concise and natural so it typesets cleanly with full words inside each bubble.

Return ONLY a JSON array of objects in this exact schema:
[{"box": [ymin, xmin, ymax, xmax], "text": "WE'VE FINALLY FOUND YOU.", "isSfx": false, "shape": "oval"}]
Coordinates must be integers on a normalized 0 to 1000 scale. If the page has no translatable text, return [].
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
     * markdown fences, extracts the JSON array safely, clamps coordinates, and drops empty entries.
     */
    internal fun parseBubblesFromResponse(rawResponse: String): List<TranslatedBubble> {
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
                    // Skip internal reasoning/thought parts on Gemini 3.8 / 4 thinking models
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

        return parseBubblesJsonArray(candidateText)
    }

    private fun parseBubblesJsonArray(modelOutput: String): List<TranslatedBubble> {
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

        val results = mutableListOf<TranslatedBubble>()
        for (i in 0 until jsonArray.length()) {
            val obj = jsonArray.optJSONObject(i) ?: continue
            val text = obj.optString("text", "")
                .replace("\\n", "\n")
                .replace(Regex("[ \\t]+"), " ")
                .trim()
            if (text.isEmpty()) continue

            val boxArr = obj.optJSONArray("box") ?: obj.optJSONArray("box_2d") ?: continue
            if (boxArr.length() < 4) continue

            val rawYMin = boxArr.optDouble(0, Double.NaN)
            val rawXMin = boxArr.optDouble(1, Double.NaN)
            val rawYMax = boxArr.optDouble(2, Double.NaN)
            val rawXMax = boxArr.optDouble(3, Double.NaN)
            if (rawYMin.isNaN() || rawXMin.isNaN() || rawYMax.isNaN() || rawXMax.isNaN()) continue

            val y1 = rawYMin.roundToInt().coerceIn(0, 1000)
            val x1 = rawXMin.roundToInt().coerceIn(0, 1000)
            val y2 = rawYMax.roundToInt().coerceIn(0, 1000)
            val x2 = rawXMax.roundToInt().coerceIn(0, 1000)

            val ymin = minOf(y1, y2)
            val ymax = maxOf(y1, y2)
            val xmin = minOf(x1, x2)
            val xmax = maxOf(x1, x2)

            if (ymax - ymin < 6 || xmax - xmin < 6) continue

            val isSfx = obj.optBoolean("isSfx", false)
            val shape = obj.optString("shape", if (isSfx) "none" else "oval")
                .lowercase()
                .takeIf { it in setOf("oval", "rect", "none") }
                ?: if (isSfx) "none" else "oval"

            results.add(
                TranslatedBubble(
                    ymin = ymin,
                    xmin = xmin,
                    ymax = ymax,
                    xmax = xmax,
                    text = text,
                    isSfx = isSfx,
                    shape = shape
                )
            )
        }
        return results
    }

    private fun Int.floorMod(mod: Int): Int {
        if (mod <= 0) return 0
        val r = this % mod
        return if (r < 0) r + mod else r
    }
}
