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
    val isSfx: Boolean
)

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
 * Handles safe JPEG downscaling (<=1400px), strict JSON parsing, multi-key rotation,
 * and exponential backoff retry on HTTP 429 rate limits.
 */
class GeminiMangaTranslator {

    companion object {
        const val DEFAULT_MODEL_ID = "gemini-4-hydrogen"
        private const val MAX_API_IMAGE_DIM = 1400
        private const val API_JPEG_QUALITY = 82
        private const val CONNECT_TIMEOUT_MS = 25_000
        private const val READ_TIMEOUT_MS = 90_000
        private val BACKOFF_SECONDS = intArrayOf(5, 10, 20, 30, 30)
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

        val resolvedModelId = modelId.trim().let { candidate ->
            if (candidate.isEmpty() || candidate.startsWith("gemini-2.5-", ignoreCase = true)) {
                DEFAULT_MODEL_ID
            } else {
                candidate
            }
        }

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

        while (true) {
            ensureActive()

            var allKeysRateLimited = true
            var lastErrorMessage = "Translation request failed."

            for (attemptOffset in 0 until totalKeys) {
                ensureActive()
                val keyIdx = (currentKeyIdx + attemptOffset) % totalKeys
                val apiKey = apiKeys[keyIdx].key.trim()
                if (apiKey.isEmpty()) continue

                onStatusUpdate(
                    "Translating with $resolvedModelId (Key #${keyIdx + 1}/$totalKeys)…",
                    keyIdx
                )

                val httpResult = executeGeminiRequest(
                    modelId = resolvedModelId,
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
                        lastErrorMessage = httpResult.detail
                        // Break out on non-retryable 400/404 model errors
                        if (httpResult.httpCode in 400..499 && httpResult.httpCode != 429) {
                            return@withContext PageTranslationResult.Failure(lastErrorMessage)
                        }
                    }
                }
            }

            if (allKeysRateLimited && autoRetryRateLimit && retryRound < BACKOFF_SECONDS.size) {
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
                    "All API keys reached rate limit (429). Wait a moment or add another key in Settings."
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
            "Also detect handwritten sound effects (SFX / onomatopoeia) and set \"isSfx\": true for them."
        } else {
            "Do NOT include handwritten sound effects (SFX / onomatopoeia) — translate only speech bubbles, thought bubbles, and narration boxes."
        }

        val prompt = """
You are an expert professional manga localizer and typesetter.
Analyze this manga page carefully and detect every speech bubble, thought bubble, and narration box.
$sfxRule

Translation rules:
1. Translate all detected text into crisp, natural, idiomatic English manga dialogue.
2. Never output robotic literal phrasing, never output romaji, and never include translator notes.
3. Ignore page numbers, margin credits, and scanlator watermarks.
4. Keep lines concise so they typeset cleanly inside each bubble.
5. Return ONLY a JSON array of objects in this exact schema:
[{"box": [ymin, xmin, ymax, xmax], "text": "English text", "isSfx": false}]
6. Coordinates [ymin, xmin, ymax, xmax] must be integers on a normalized 0 to 1000 scale tightly bounding the text area inside each bubble.
7. If the page has no translatable text, return [].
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
            .put("temperature", 0.2)

        return JSONObject()
            .put("contents", JSONArray().put(content))
            .put("generationConfig", generationConfig)
            .toString()
    }

    private sealed interface HttpCallResult {
        data class Success(val responseBody: String) : HttpCallResult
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
     * Bulletproof parser that unwraps Gemini candidate text, strips accidental markdown fences,
     * extracts the JSON array safely, clamps coordinates to 0..1000, and drops empty entries.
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
                    val partText = parts.optJSONObject(i)?.optString("text", "").orEmpty()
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

        // Strip markdown code fences if present (```json ... ``` or ``` ... ```)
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

        // Locate outermost JSON array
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

            // Ignore degenerate boxes
            if (ymax - ymin < 6 || xmax - xmin < 6) continue

            val isSfx = obj.optBoolean("isSfx", false)
            results.add(
                TranslatedBubble(
                    ymin = ymin,
                    xmin = xmin,
                    ymax = ymax,
                    xmax = xmax,
                    text = text,
                    isSfx = isSfx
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
