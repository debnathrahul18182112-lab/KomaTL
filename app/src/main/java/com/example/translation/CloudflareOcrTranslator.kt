package com.example.translation

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Backup OCR + LLM manga translator powered by Cloudflare Workers AI (10,000 free Neurons/day).
 * Uses the OpenAI-compatible Chat Completions endpoint:
 *   `https://api.cloudflare.com/client/v4/accounts/{accountId}/ai/v1/chat/completions`
 * Primary model: `@cf/openai/gpt-oss-20b` (ultra-low Neuron usage & fast), with automatic
 * fallback to `@cf/openai/gpt-oss-120b` if unavailable or rate-limited.
 */
class CloudflareOcrTranslator {

    companion object {
        private const val PRIMARY_MODEL = "@cf/openai/gpt-oss-20b"
        private const val FALLBACK_MODEL = "@cf/openai/gpt-oss-120b"
        private val CLOUDFLARE_MODELS = listOf(PRIMARY_MODEL, FALLBACK_MODEL)
        private const val GATEWAY_ID_HEADER = "cf-aig-gateway-id"
        private const val GATEWAY_ID_VALUE = "default"
        private const val MAX_TOKENS = 2048
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 60_000
    }

    suspend fun translateBlocks(
        ocrBlocks: List<OcrBlock>,
        accountId: String,
        apiToken: String,
        translateSfx: Boolean,
        onStatusUpdate: (String) -> Unit,
        characterGlossary: String = ""
    ): PageTranslationResult = withContext(Dispatchers.IO) {
        val cleanedAccountId = accountId.trim()
        val cleanedToken = apiToken.trim()
        if (cleanedAccountId.isEmpty() || cleanedToken.isEmpty()) {
            return@withContext PageTranslationResult.Failure(
                message = "Cloudflare Workers AI requires both an Account ID and an API Token in Settings.",
                isMissingKey = true
            )
        }

        if (ocrBlocks.isEmpty()) {
            return@withContext PageTranslationResult.Success(
                bubbles = emptyList(),
                usedKeyIndex = 0
            )
        }

        val ocrById = ocrBlocks.associateBy { it.id }
        val encodedAccountId = URLEncoder.encode(cleanedAccountId, "UTF-8")
        val endpoint =
            "https://api.cloudflare.com/client/v4/accounts/$encodedAccountId/ai/v1/chat/completions"

        var lastError = "Cloudflare Workers AI translation failed."
        var sawAuthError = false
        var sawTransientError = false

        for ((index, modelId) in CLOUDFLARE_MODELS.withIndex()) {
            ensureActive()
            onStatusUpdate(
                if (index == 0) {
                    "Translating via Cloudflare Workers AI (gpt-oss-20b)…"
                } else {
                    "Switching Cloudflare Workers AI model to gpt-oss-120b…"
                }
            )

            val payload = buildRequestPayload(modelId, ocrBlocks, translateSfx, characterGlossary)
            when (val call = executeRequest(endpoint, cleanedToken, payload)) {
                is CloudflareHttpResult.Success -> {
                    val bubbles = parseCloudflareResponse(call.body, ocrById, translateSfx)
                    if (bubbles.isNotEmpty() || index == CLOUDFLARE_MODELS.lastIndex) {
                        return@withContext PageTranslationResult.Success(
                            bubbles = bubbles,
                            usedKeyIndex = 0
                        )
                    }
                    sawTransientError = true
                    lastError = "Cloudflare Workers AI ($modelId) returned an empty translation; retrying fallback model."
                }

                is CloudflareHttpResult.AuthError -> {
                    sawAuthError = true
                    lastError = "Cloudflare Workers AI auth error (${call.code}): ${call.detail}"
                    break
                }

                is CloudflareHttpResult.TransientError -> {
                    sawTransientError = true
                    lastError = "Cloudflare Workers AI busy (${call.code}): ${call.detail}"
                }

                is CloudflareHttpResult.ModelUnavailable -> {
                    sawTransientError = true
                    lastError = "Cloudflare model $modelId unavailable (${call.code}): ${call.detail}"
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
        ocrBlocks: List<OcrBlock>,
        translateSfx: Boolean,
        characterGlossary: String = ""
    ): String {
        val sfxInstruction = if (translateSfx) {
            "Set \"isSfx\": true ONLY for standalone sound effects / onomatopoeia (e.g., BOOM, THUMP, GRAB, WHOOSH). ALL spoken dialogue, shouts, whispers, thought bubbles, and narration MUST have \"isSfx\": false."
        } else {
            "Omit pure sound effects / onomatopoeia completely, and set \"isSfx\": false for all dialogue, thoughts, and narration."
        }

        val glossarySection = characterGlossary.trim().takeIf { it.isNotEmpty() }?.let { glossary ->
            """
            |
            |CHARACTER GENDER & PRONOUN GLOSSARY:
            |$glossary
            |Strictly follow these character names and genders/pronouns; never swap he/him and she/her.
            """.trimMargin()
        }.orEmpty()

        val blocksText = buildString {
            for (block in ocrBlocks) {
                val safeRaw = JSONObject.quote(block.rawText.take(240))
                appendLine("- id=${block.id}, text=$safeRaw")
            }
        }.trimEnd()

        val systemPrompt = """
You are a professional English manga localizer producing official-quality natural manga dialogue.
Translate the numbered Japanese OCR lines from a single manga page into crisp, punchy, idiomatic English (use natural contractions like WE'VE, CAN'T, DON'T).
Never output romaji, translator notes, or literal robotic phrasing.
Omit stray page numbers, magazine headers, or OCR garbage.
$sfxInstruction$glossarySection
Return ONLY a valid JSON array matching this exact schema (no markdown fences, no commentary):
[{"id": 1, "text": "English text", "isSfx": false}]
        """.trimIndent()

        val userPrompt = """
NUMBERED JAPANESE MANGA OCR LINES (ordered top-to-bottom, right-to-left):
$blocksText

Return ONLY the JSON array of translations mapped by "id":
        """.trimIndent()

        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt))
            .put(JSONObject().put("role", "user").put("content", userPrompt))

        return JSONObject()
            .put("model", modelId)
            .put("max_tokens", MAX_TOKENS)
            .put("temperature", 0.2)
            .put("messages", messages)
            .toString()
    }

    private sealed interface CloudflareHttpResult {
        data class Success(val body: String) : CloudflareHttpResult
        data class AuthError(val code: Int, val detail: String) : CloudflareHttpResult
        data class TransientError(val code: Int, val detail: String) : CloudflareHttpResult
        data class ModelUnavailable(val code: Int, val detail: String) : CloudflareHttpResult
    }

    private fun executeRequest(
        endpoint: String,
        apiToken: String,
        payload: String
    ): CloudflareHttpResult {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doInput = true
                doOutput = true
                setRequestProperty("Authorization", "Bearer $apiToken")
                setRequestProperty(GATEWAY_ID_HEADER, GATEWAY_ID_VALUE)
                setRequestProperty("Content-Type", "application/json")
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
                CloudflareHttpResult.Success(body)
            } else {
                val msg = extractErrorMessage(body) ?: "HTTP $code"
                when {
                    code == 401 || code == 403 -> CloudflareHttpResult.AuthError(code, msg)
                    code == 429 || code in 500..599 -> CloudflareHttpResult.TransientError(code, msg)
                    else -> CloudflareHttpResult.ModelUnavailable(code, msg)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SocketTimeoutException) {
            CloudflareHttpResult.TransientError(504, e.localizedMessage ?: "Request timed out")
        } catch (e: IOException) {
            CloudflareHttpResult.TransientError(503, e.localizedMessage ?: "Network error")
        } catch (e: Exception) {
            CloudflareHttpResult.TransientError(503, e.localizedMessage ?: "Unexpected Cloudflare error")
        } finally {
            connection?.disconnect()
        }
    }

    private fun extractErrorMessage(body: String): String? {
        if (body.isBlank()) return null
        return try {
            val root = JSONObject(body)
            // Cloudflare v4 envelope: {"errors": [{"code": ..., "message": "..."}]}
            val errorsArray = root.optJSONArray("errors")
            if (errorsArray != null && errorsArray.length() > 0) {
                val firstErr = errorsArray.optJSONObject(0)
                val cfMsg = firstErr?.optString("message")?.takeIf { it.isNotBlank() }
                if (cfMsg != null) return cfMsg
            }
            // OpenAI-compatible error envelope
            root.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                ?: root.optString("message").takeIf { it.isNotBlank() }
                ?: root.optString("detail").takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseCloudflareResponse(
        rawBody: String,
        ocrById: Map<Int, OcrBlock>,
        translateSfx: Boolean
    ): List<TranslatedBubble> {
        val content = extractContentString(rawBody)
        if (content.isBlank()) return emptyList()

        val jsonArray = extractJsonArray(content) ?: return emptyList()
        val seenIds = mutableSetOf<Int>()
        val results = mutableListOf<TranslatedBubble>()

        for (i in 0 until jsonArray.length()) {
            val obj = jsonArray.optJSONObject(i) ?: continue
            val id = obj.optInt("id", -1)
            if (id <= 0 || id in seenIds) continue
            val block = ocrById[id] ?: continue

            val text = obj.optString("text", "")
                .replace("\\n", "\n")
                .replace(Regex("[ \\t]+"), " ")
                .trim()
            if (text.isEmpty()) continue

            val isSfx = obj.optBoolean("isSfx", false)
            if (isSfx && !translateSfx) continue

            seenIds.add(id)
            results.add(
                TranslatedBubble(
                    ymin = block.ymin,
                    xmin = block.xmin,
                    ymax = block.ymax,
                    xmax = block.xmax,
                    text = text,
                    isSfx = isSfx,
                    shape = if (isSfx) "none" else "oval",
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
        return results
    }

    private fun extractContentString(rawBody: String): String {
        return try {
            val root = JSONObject(rawBody)
            val choices = root.optJSONArray("choices")
            if (choices != null && choices.length() > 0) {
                val message = choices.optJSONObject(0)?.optJSONObject("message")
                val rawContent = message?.opt("content")
                val extracted = when (rawContent) {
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
                if (extracted.isNotBlank()) return extracted
            }
            // Fallback for Workers AI native envelope if ever returned
            root.optJSONObject("result")?.optString("response").orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private fun extractJsonArray(rawText: String): JSONArray? {
        var cleaned = rawText.trim()
        if (cleaned.isEmpty()) return null
        if (cleaned.startsWith("```")) {
            val nl = cleaned.indexOf('\n')
            if (nl != -1) cleaned = cleaned.substring(nl + 1)
            val endFence = cleaned.lastIndexOf("```")
            if (endFence != -1) cleaned = cleaned.substring(0, endFence)
            cleaned = cleaned.trim()
        }
        val start = cleaned.indexOf('[')
        val end = cleaned.lastIndexOf(']')
        if (start == -1 || end <= start) return null
        return try {
            JSONArray(cleaned.substring(start, end + 1))
        } catch (_: Exception) {
            null
        }
    }
}
