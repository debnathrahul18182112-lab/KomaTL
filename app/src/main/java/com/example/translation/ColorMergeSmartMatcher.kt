package com.example.translation

import com.example.data.AppSettings
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class SmartMatchedBubble(
    val text: String,
    val isSfx: Boolean
)

/**
 * Optional cloud LLM Smart-Match helper for EN -> Colored Merge mode.
 * Sends ONLY the compact numbered JSON lists of English OCR bubbles and Japanese OCR bubbles
 * (zero image upload!) to whichever cloud AI provider is configured in Kana's Settings
 * (Gemini -> Groq -> Cloudflare -> Sarvam -> OpenRouter), instructing the model to preserve
 * the exact verbatim English human translation for matching bubbles and naturally translate
 * any extra Japanese bubble not present on the English page.
 */
internal class ColorMergeSmartMatcher {

    companion object {
        private const val CONNECT_TIMEOUT_MS = 18_000
        private const val READ_TIMEOUT_MS = 45_000
    }

    fun hasConfiguredCloudProvider(settings: AppSettings): Boolean =
        settings.hasGeminiKey ||
            settings.hasGroqKey ||
            settings.hasCloudflareConfig ||
            settings.hasSarvamKey ||
            settings.hasOpenRouterKey

    suspend fun matchBubbles(
        jpBlocks: List<OcrBlock>,
        enBlocks: List<EnglishOcrBlock>,
        settings: AppSettings,
        onStatusUpdate: (String) -> Unit
    ): Map<Int, SmartMatchedBubble>? = withContext(Dispatchers.IO) {
        if (jpBlocks.isEmpty()) return@withContext emptyMap()
        if (!hasConfiguredCloudProvider(settings)) return@withContext null

        val systemPrompt = buildSystemPrompt(settings.characterGlossary, settings.translateSfx)
        val userPrompt = buildUserPrompt(jpBlocks, enBlocks)

        // Try configured cloud providers in priority order; never stall if one fails
        if (settings.hasGeminiKey) {
            ensureActive()
            onStatusUpdate("AI Smart-Match via Gemini…")
            val text = callGemini(
                apiKey = settings.apiKeys.first().key.trim(),
                modelId = settings.activeModelId,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt
            )
            parseSmartMatchResponse(text)?.let { return@withContext it }
        }

        if (settings.hasGroqKey) {
            ensureActive()
            onStatusUpdate("AI Smart-Match via GroqCloud…")
            val text = callOpenAiCompatible(
                endpoint = "https://api.groq.com/openai/v1/chat/completions",
                bearerToken = settings.groqApiKey.trim(),
                modelId = "openai/gpt-oss-120b",
                systemPrompt = systemPrompt,
                userPrompt = userPrompt
            )
            parseSmartMatchResponse(text)?.let { return@withContext it }
        }

        if (settings.hasCloudflareConfig) {
            ensureActive()
            onStatusUpdate("AI Smart-Match via Cloudflare Workers AI…")
            val encodedAcc = URLEncoder.encode(settings.cloudflareAccountId.trim(), "UTF-8")
            val text = callOpenAiCompatible(
                endpoint = "https://api.cloudflare.com/client/v4/accounts/$encodedAcc/ai/v1/chat/completions",
                bearerToken = settings.cloudflareApiToken.trim(),
                modelId = "@cf/openai/gpt-oss-20b",
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                extraHeaders = mapOf("cf-aig-gateway-id" to "default")
            )
            parseSmartMatchResponse(text)?.let { return@withContext it }
        }

        if (settings.hasSarvamKey) {
            ensureActive()
            onStatusUpdate("AI Smart-Match via Sarvam.ai…")
            val text = callOpenAiCompatible(
                endpoint = "https://api.sarvam.ai/v2/chat/completions",
                bearerToken = settings.sarvamApiKey.trim(),
                modelId = "gemma4",
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                maxTokens = 2048
            )
            parseSmartMatchResponse(text)?.let { return@withContext it }
        }

        if (settings.hasOpenRouterKey) {
            ensureActive()
            onStatusUpdate("AI Smart-Match via OpenRouter…")
            val text = callOpenAiCompatible(
                endpoint = "https://openrouter.ai/api/v1/chat/completions",
                bearerToken = settings.openRouterApiKey.trim(),
                modelId = "openrouter/free",
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                extraHeaders = mapOf(
                    "HTTP-Referer" to "https://github.com/debnathrahul18182112-lab/KomaTL",
                    "X-Title" to "Kana"
                )
            )
            parseSmartMatchResponse(text)?.let { return@withContext it }
        }

        null
    }

    private fun buildSystemPrompt(characterGlossary: String, translateSfx: Boolean): String {
        val glossaryRule = characterGlossary.trim().takeIf { it.isNotEmpty() }?.let { glossary ->
            """
            |
            |CHARACTER GENDER & PRONOUN GLOSSARY (for any extra Japanese bubbles translated from scratch):
            |$glossary
            |Strictly follow these character names and genders/pronouns; never swap he/him and she/her.
            """.trimMargin()
        }.orEmpty()

        val sfxRule = if (translateSfx) {
            "Set \"isSfx\": true ONLY for standalone sound effects."
        } else {
            "Omit standalone sound effects / onomatopoeia and set \"isSfx\": false for all dialogue and narration."
        }

        return """
You are aligning a human-translated English manga page (EN_BUBBLES) onto the matching Raw Colored Japanese manga page (JP_BUBBLES).
Coordinates are normalized 0..1000 [ymin, xmin, ymax, xmax].

STRICT RULES:
1. For each Japanese bubble (jpId) that corresponds to an English bubble in EN_BUBBLES (based on spatial position and meaning), copy the EXACT VERBATIM "text" from EN_BUBBLES. NEVER paraphrase, rewrite, censor, or alter pronouns in the human English translation.
2. If two EN_BUBBLES clearly split a single JP bubble, concatenate their exact verbatim English text with a single space.
3. If a JP bubble is genuine dialogue/narration with NO counterpart in EN_BUBBLES, translate that Japanese bubble cleanly into natural English manga dialogue.
4. Omit stray page numbers, magazine headers, or OCR garbage.
5. $sfxRule$glossaryRule

Return ONLY a strict JSON array (no markdown fences, no commentary):
[{"jpId": 1, "text": "Exact verbatim English text", "isSfx": false}]
        """.trimIndent()
    }

    private fun buildUserPrompt(
        jpBlocks: List<OcrBlock>,
        enBlocks: List<EnglishOcrBlock>
    ): String {
        val enArr = JSONArray()
        for (b in enBlocks) {
            enArr.put(
                JSONObject()
                    .put("enId", b.id)
                    .put("box_2d", JSONArray(b.toBox2dList()))
                    .put("text", b.text.take(260))
            )
        }

        val jpArr = JSONArray()
        for (b in jpBlocks) {
            jpArr.put(
                JSONObject()
                    .put("jpId", b.id)
                    .put("box_2d", JSONArray(b.toBox2dList()))
                    .put("rawText", b.rawText.take(220))
            )
        }

        return """
EN_BUBBLES (Human-translated English reference):
$enArr

JP_BUBBLES (Raw colored Japanese target):
$jpArr

Return ONLY the JSON array mapping each valid jpId to its exact English text:
        """.trimIndent()
    }

    private fun callGemini(
        apiKey: String,
        modelId: String,
        systemPrompt: String,
        userPrompt: String
    ): String? {
        if (apiKey.isEmpty()) return null
        val encodedModel = URLEncoder.encode(modelId.ifBlank { GeminiMangaTranslator.DEFAULT_MODEL_ID }, "UTF-8")
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        val endpoint =
            "https://generativelanguage.googleapis.com/v1beta/models/$encodedModel:generateContent?key=$encodedKey"

        val payload = JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", "$systemPrompt\n\n$userPrompt"))
                    )
                )
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseMimeType", "application/json")
                    .put("temperature", 0.1)
            )
            .toString()

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doInput = true
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("x-goog-api-key", apiKey)
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                it.write(payload)
                it.flush()
            }
            if (conn.responseCode !in 200..299) return null
            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use {
                it.readText()
            }
            extractGeminiCandidateText(body)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun callOpenAiCompatible(
        endpoint: String,
        bearerToken: String,
        modelId: String,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ): String? {
        if (bearerToken.isEmpty()) return null
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt))
            .put(JSONObject().put("role", "user").put("content", userPrompt))

        val payloadObj = JSONObject()
            .put("model", modelId)
            .put("temperature", 0.1)
            .put("messages", messages)
        if (maxTokens != null) {
            payloadObj.put("max_tokens", maxTokens)
        }

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doInput = true
                doOutput = true
                setRequestProperty("Authorization", "Bearer $bearerToken")
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Accept", "application/json")
                for ((k, v) in extraHeaders) {
                    setRequestProperty(k, v)
                }
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                it.write(payloadObj.toString())
                it.flush()
            }
            if (conn.responseCode !in 200..299) return null
            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use {
                it.readText()
            }
            extractOpenAiContent(body)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun extractGeminiCandidateText(rawBody: String): String? {
        return try {
            val root = JSONObject(rawBody)
            val parts = root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?: return null
            buildString {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    if (part.optBoolean("thought", false)) continue
                    val t = part.optString("text", "")
                    if (t.isNotBlank()) {
                        if (isNotEmpty()) append('\n')
                        append(t)
                    }
                }
            }.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractOpenAiContent(rawBody: String): String? {
        return try {
            val root = JSONObject(rawBody)
            val msg = root.optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?: return root.optJSONObject("result")?.optString("response")?.takeIf { it.isNotBlank() }
            when (val content = msg.opt("content")) {
                is String -> content.takeIf { it.isNotBlank() }
                is JSONArray -> buildString {
                    for (i in 0 until content.length()) {
                        val t = content.optJSONObject(i)?.optString("text", "").orEmpty()
                        if (t.isNotBlank()) {
                            if (isNotEmpty()) append('\n')
                            append(t)
                        }
                    }
                }.takeIf { it.isNotBlank() }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseSmartMatchResponse(rawText: String?): Map<Int, SmartMatchedBubble>? {
        if (rawText.isNullOrBlank()) return null
        var cleaned = rawText.trim()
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

        val arr = try {
            JSONArray(cleaned.substring(start, end + 1))
        } catch (_: Exception) {
            return null
        }

        val mapped = LinkedHashMap<Int, SmartMatchedBubble>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val jpId = obj.optInt("jpId", obj.optInt("id", -1))
            if (jpId <= 0 || mapped.containsKey(jpId)) continue
            val text = obj.optString("text", "")
                .replace("\\n", "\n")
                .replace(Regex("[ \\t]+"), " ")
                .trim()
            if (text.isEmpty()) continue
            val isSfx = obj.optBoolean("isSfx", false)
            mapped[jpId] = SmartMatchedBubble(text = text, isSfx = isSfx)
        }
        return mapped
    }
}
