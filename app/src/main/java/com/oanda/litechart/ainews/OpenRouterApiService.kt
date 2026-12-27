package com.oanda.litechart.ainews

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

data class OpenRouterCompletion(
    val text: String,
    val returnedModelId: String?,
    val provider: String? = null,
    val requestId: String? = null,
    val finishReason: String? = null,
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    val totalTokens: Int? = null
) {
    fun metaSummary(): String {
        val parts = ArrayList<String>()
        parts.add(returnedModelId?.takeIf { it.isNotBlank() } ?: "Free model (unspecified)")
        provider?.takeIf { it.isNotBlank() }?.let { parts.add("via $it") }
        totalTokens?.let { parts.add("${it} tok") }
        finishReason?.takeIf { it.isNotBlank() && it != "stop" }?.let { parts.add("finish:$it") }
        return parts.joinToString(" · ")
    }
}

sealed class OpenRouterParseResult {
    data class Ok(val completion: OpenRouterCompletion) : OpenRouterParseResult()
    data class Err(val kind: ProviderErrorKind, val message: String) : OpenRouterParseResult()
}

/**
 * Pure policy enforcement, payload builder, and robust response parser for OpenRouter.
 *
 * Supports two strictly free-only modes:
 * - Automatic Free Model: "openrouter/free"
 * - Individual Free Model: exact ":free" model ID verified in the dynamic catalogue
 *
 * Zero paid model fallbacks, zero "openrouter/auto", zero x402/wallet logic.
 */
object OpenRouterPolicy {
    const val ENDPOINT_URL = "https://openrouter.ai/api/v1/chat/completions"
    const val REQUIRED_MODEL = "openrouter/free"

    fun isAllowedModelId(modelId: String, verifiedFreeIds: Set<String> = emptySet()): Boolean {
        val m = modelId.trim()
        if (m.isEmpty() || m == "openrouter/auto") return false
        if (m == REQUIRED_MODEL) return true
        if (!m.endsWith(":free", ignoreCase = false)) return false
        if (!m.contains("/")) return false
        return verifiedFreeIds.isEmpty() || verifiedFreeIds.contains(m)
    }

    fun validateOutgoingRequest(
        endpointUrl: String,
        payload: JSONObject,
        verifiedFreeIds: Set<String> = emptySet()
    ): String? {
        if (endpointUrl != ENDPOINT_URL) {
            return "Blocked request to non-OpenRouter endpoint."
        }
        val model = payload.optString("model", "").trim()
        if (!isAllowedModelId(model, verifiedFreeIds)) {
            return "Blocked model '$model'. Only '$REQUIRED_MODEL' or verified ':free' models are permitted."
        }
        if (payload.has("models") || payload.has("route") || payload.has("fallback")) {
            return "Blocked fallback routing fields; only a single free model is allowed."
        }
        return null
    }

    fun buildChatPayload(
        systemPrompt: String,
        messages: List<Pair<String, String>>,
        modelId: String = REQUIRED_MODEL,
        maxTokens: Int = 1500,
        temperature: Double = 0.2
    ): JSONObject {
        val msgArr = JSONArray()
        msgArr.put(JSONObject().apply {
            put("role", "system")
            put("content", systemPrompt)
        })
        for ((role, content) in messages) {
            val safeRole = if (role == "assistant") "assistant" else "user"
            msgArr.put(JSONObject().apply {
                put("role", safeRole)
                put("content", content)
            })
        }
        return JSONObject().apply {
            put("model", modelId.trim())
            put("messages", msgArr)
            // Generous budget so reasoning-capable free models can emit a full final answer.
            put("max_tokens", maxTokens.coerceIn(128, 3000))
            put("temperature", temperature.coerceIn(0.0, 1.0))
        }
    }

    /**
     * Deeply inspects every OpenRouter HTTP 200 (or error JSON) response so blank/truncated/
     * reasoning-only/tool-call-only responses produce clear, actionable explanations instead
     * of a generic error or blank bubble.
     */
    fun parseCompletionDetailed(rawBody: String): OpenRouterParseResult {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) {
            return OpenRouterParseResult.Err(
                ProviderErrorKind.EMPTY_RESPONSE,
                "OpenRouter returned an empty body. The selected free model may be overloaded — try again or switch free models."
            )
        }
        val root = try {
            JSONObject(trimmed)
        } catch (_: Exception) {
            return OpenRouterParseResult.Err(
                ProviderErrorKind.PARSE_ERROR,
                "OpenRouter returned invalid JSON instead of a readable answer."
            )
        }

        // Top-level provider/OpenRouter error envelope (sometimes returned even with HTTP 200!)
        val topErr = root.optJSONObject("error")
        if (topErr != null) {
            val errCode = topErr.opt("code")?.toString()?.trim().orEmpty()
            val errMsg = ForexFactoryParser.sanitizeText(topErr.optString("message", "")).take(180)
            val lower = "$errCode $errMsg".lowercase(Locale.US)
            val kind = when {
                errCode == "401" || lower.contains("unauthorized") || lower.contains("invalid api key") -> ProviderErrorKind.INVALID_KEY
                errCode == "402" || lower.contains("insufficient credits") || lower.contains("payment") -> ProviderErrorKind.PAYMENT_REQUIRED_402
                errCode == "429" || lower.contains("rate limit") -> ProviderErrorKind.RATE_LIMITED_429
                lower.contains("context") || lower.contains("token") -> ProviderErrorKind.CONTEXT_TOO_LARGE
                lower.contains("no endpoints") || lower.contains("unavailable") || errCode == "404" -> ProviderErrorKind.MODEL_UNAVAILABLE
                else -> ProviderErrorKind.FREE_ROUTER_UNAVAILABLE
            }
            val userMsg = if (errMsg.isNotEmpty()) {
                "OpenRouter error: $errMsg"
            } else {
                "OpenRouter reported an error while running the free model."
            }
            return OpenRouterParseResult.Err(kind, userMsg)
        }

        val returnedModel = optClean(root, "model")
        val provider = optClean(root, "provider")
        val requestId = optClean(root, "id")
        val usage = root.optJSONObject("usage")
        val promptTok = usage?.optInt("prompt_tokens", -1)?.takeIf { it >= 0 }
        val compTok = usage?.optInt("completion_tokens", -1)?.takeIf { it >= 0 }
        val totalTok = usage?.optInt("total_tokens", -1)?.takeIf { it >= 0 }

        val choices = root.optJSONArray("choices")
            ?: return OpenRouterParseResult.Err(
                ProviderErrorKind.EMPTY_RESPONSE,
                "OpenRouter response contained no 'choices' array. Please retry or select a different free model."
            )
        if (choices.length() == 0) {
            return OpenRouterParseResult.Err(
                ProviderErrorKind.EMPTY_RESPONSE,
                "OpenRouter returned zero choices for this free model. Try again later or pick another verified free model."
            )
        }
        val first = choices.optJSONObject(0)
            ?: return OpenRouterParseResult.Err(
                ProviderErrorKind.PARSE_ERROR,
                "OpenRouter returned a malformed choice entry."
            )
        val finishReason = optClean(first, "finish_reason")
        val choiceErr = first.optJSONObject("error")
        if (choiceErr != null) {
            val cMsg = ForexFactoryParser.sanitizeText(choiceErr.optString("message", "")).take(160)
            return OpenRouterParseResult.Err(
                ProviderErrorKind.FREE_ROUTER_UNAVAILABLE,
                if (cMsg.isNotEmpty()) "Model error: $cMsg" else "The upstream free model returned an error."
            )
        }

        val msg = first.optJSONObject("message")
        val contentText = extractContentText(msg)

        if (!contentText.isNullOrBlank()) {
            return OpenRouterParseResult.Ok(
                OpenRouterCompletion(
                    text = contentText,
                    returnedModelId = returnedModel,
                    provider = provider,
                    requestId = requestId,
                    finishReason = finishReason,
                    promptTokens = promptTok,
                    completionTokens = compTok,
                    totalTokens = totalTok
                )
            )
        }

        // Empty or null content — give the user the EXACT reason!
        val hasToolCalls = msg?.optJSONArray("tool_calls")?.let { it.length() > 0 } == true ||
            msg?.optJSONObject("function_call") != null
        if (hasToolCalls) {
            return OpenRouterParseResult.Err(
                ProviderErrorKind.EMPTY_RESPONSE,
                "The model returned tool calls instead of readable text. Try another free model."
            )
        }

        val hasReasoningOnly = !optClean(msg, "reasoning").isNullOrBlank() ||
            !optClean(msg, "reasoning_content").isNullOrBlank()
        if (hasReasoningOnly || finishReason.equals("length", ignoreCase = true)) {
            val modelLabel = returnedModel ?: "This free model"
            val hint = if (hasReasoningOnly) {
                "$modelLabel produced internal reasoning without a final answer (likely hit the output token limit). Retry or select a non-reasoning free model in Settings."
            } else {
                "$modelLabel hit the output limit before finishing text. Retry with a shorter request or select another free model."
            }
            return OpenRouterParseResult.Err(ProviderErrorKind.OUTPUT_TRUNCATED, hint)
        }

        if (finishReason.equals("content_filter", ignoreCase = true)) {
            return OpenRouterParseResult.Err(
                ProviderErrorKind.EMPTY_RESPONSE,
                "The free model filtered the response and returned no text."
            )
        }

        val mLabel = returnedModel ?: "OpenRouter free model"
        return OpenRouterParseResult.Err(
            ProviderErrorKind.EMPTY_RESPONSE,
            "$mLabel returned an empty answer. Try retrying or switch to another verified free model in Settings."
        )
    }

    /** Backwards-compatible wrapper returning null on failure. */
    fun parseCompletionResponse(rawBody: String): OpenRouterCompletion? =
        (parseCompletionDetailed(rawBody) as? OpenRouterParseResult.Ok)?.completion

    private fun extractContentText(msg: JSONObject?): String? {
        if (msg == null || !msg.has("content") || msg.isNull("content")) return null
        val raw = msg.opt("content") ?: return null
        return when (raw) {
            is String -> raw.trim().takeIf { it.isNotEmpty() }
            is JSONArray -> {
                val sb = StringBuilder()
                for (i in 0 until raw.length()) {
                    val part = raw.optJSONObject(i)
                    if (part != null) {
                        val txt = optClean(part, "text")
                        if (!txt.isNullOrBlank()) {
                            if (sb.isNotEmpty()) sb.append('\n')
                            sb.append(txt)
                        }
                    } else {
                        val s = raw.optString(i, "").trim()
                        if (s.isNotEmpty()) {
                            if (sb.isNotEmpty()) sb.append('\n')
                            sb.append(s)
                        }
                    }
                }
                sb.toString().trim().takeIf { it.isNotEmpty() }
            }
            else -> raw.toString().trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        }
    }

    /**
     * Robustly converts a plain-text OR JSON model response into an AiAnalysis.
     * Never crashes on malformed JSON and extracts labeled sections when the model returns plain text.
     */
    fun parseStructuredAnalysis(
        rawText: String,
        targetId: String,
        targetType: String,
        analysisType: String,
        contextVersion: String,
        modelId: String?,
        allowedSourceIds: Set<String>,
        createdAtMs: Long = System.currentTimeMillis()
    ): AiAnalysis {
        val cleaned = rawText.trim()
        val jsonCandidate = extractJsonObject(cleaned)
        if (jsonCandidate != null) {
            try {
                val obj = JSONObject(jsonCandidate)
                val summary = obj.optString("summary", "").trim()
                if (summary.isNotEmpty()) {
                    val detailed = optClean(obj, "detailed_summary")
                    val facts = readStringArray(obj, "facts")
                    val sentiment = NewsSentiment.fromRaw(obj.optString("sentiment", "neutral"))
                    val sentimentBasis = optClean(obj, "sentiment_basis")
                    val evidence = normalizeEvidenceLabel(obj.optString("evidence_level", ""))
                    val instruments = readStringArray(obj, "relevant_instruments")
                    val implications = readStringArray(obj, "market_implications")
                    val uncertainties = readStringArray(obj, "uncertainties")
                    val conflicts = readStringArray(obj, "conflicts")
                    val rawSources = readStringArray(obj, "source_ids")
                    val verifiedSources = if (allowedSourceIds.isEmpty()) rawSources
                    else rawSources.filter { allowedSourceIds.contains(it) }

                    return AiAnalysis(
                        analysisId = UUID.randomUUID().toString(),
                        targetId = targetId,
                        targetType = targetType,
                        analysisType = analysisType,
                        summary = ForexFactoryParser.sanitizeText(summary),
                        detailedSummary = detailed?.let { ForexFactoryParser.sanitizeText(it) },
                        facts = facts.map { ForexFactoryParser.sanitizeText(it) },
                        sentiment = sentiment,
                        sentimentBasis = sentimentBasis?.let { ForexFactoryParser.sanitizeText(it) },
                        evidenceLabel = evidence,
                        relevantInstruments = instruments.map { ForexFactoryParser.sanitizeText(it) },
                        marketImplications = implications.map { ForexFactoryParser.sanitizeText(it) },
                        uncertainties = uncertainties.map { ForexFactoryParser.sanitizeText(it) },
                        conflicts = conflicts.map { ForexFactoryParser.sanitizeText(it) },
                        sourceIds = verifiedSources.distinct(),
                        modelId = modelId,
                        createdAtMs = createdAtMs,
                        contextVersion = contextVersion,
                        isStructured = true
                    )
                }
            } catch (_: Exception) {
                // Fall through cleanly to plain-text display below.
            }
        }
        val plain = ForexFactoryParser.sanitizeText(cleaned).ifBlank { "No analysis returned." }
        val detectedSentiment = Regex("(?im)^\\s*(?:\\*\\*)?sentiment(?:\\*\\*)?\\s*[:\\-]\\s*([a-z /]+)")
            .find(plain)?.groupValues?.getOrNull(1)?.let { NewsSentiment.fromRaw(it) } ?: NewsSentiment.UNCLEAR
        val matchedSources = allowedSourceIds.filter { plain.contains(it) }
        val firstBlock = plain.lineSequence().firstOrNull { it.isNotBlank() }?.take(420) ?: plain.take(420)
        return AiAnalysis(
            analysisId = UUID.randomUUID().toString(),
            targetId = targetId,
            targetType = targetType,
            analysisType = analysisType,
            summary = if (plain.length <= 500) plain else firstBlock,
            detailedSummary = if (plain.length > 500) plain else null,
            facts = emptyList(),
            sentiment = detectedSentiment,
            sentimentBasis = "Plain-text analysis returned by model (informational interpretation, not a trading signal).",
            evidenceLabel = "Moderate supporting evidence",
            relevantInstruments = emptyList(),
            marketImplications = emptyList(),
            uncertainties = emptyList(),
            conflicts = emptyList(),
            sourceIds = matchedSources.ifEmpty { allowedSourceIds.toList().take(8) },
            modelId = modelId,
            createdAtMs = createdAtMs,
            contextVersion = contextVersion,
            isStructured = false
        )
    }

    private fun extractJsonObject(text: String): String? {
        var s = text.trim()
        if (s.startsWith("```")) {
            val firstNl = s.indexOf('\n')
            if (firstNl > 0) s = s.substring(firstNl + 1)
            val endFence = s.lastIndexOf("```")
            if (endFence > 0) s = s.substring(0, endFence)
            s = s.trim()
        }
        val start = s.indexOf('{')
        val end = s.lastIndexOf('}')
        return if (start >= 0 && end > start) s.substring(start, end + 1) else null
    }

    private fun readStringArray(obj: JSONObject, key: String): List<String> {
        val arr = obj.optJSONArray(key) ?: return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    private fun normalizeEvidenceLabel(raw: String): String {
        val n = raw.trim().lowercase(Locale.US)
        return when {
            n.contains("strong") -> "Strong supporting evidence"
            n.contains("mod") -> "Moderate supporting evidence"
            n.contains("conflict") -> "Conflicting information"
            else -> "Limited evidence"
        }
    }

    private fun optClean(obj: JSONObject?, key: String): String? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null
        val v = obj.optString(key, "").trim()
        return if (v.isEmpty() || v.equals("null", ignoreCase = true)) null else v
    }
}

/**
 * Provider 2: OpenRouter ONLY.
 *
 * Strictly uses EITHER:
 * - "openrouter/free" (Automatic Free Model mode)
 * - An exact ":free" model ID verified in the dynamic catalogue (Individual mode)
 *
 * Zero paid fallbacks, zero silent model switching, zero automatic retries, zero x402/wallet logic.
 */
class OpenRouterApiService(
    private val keyStore: SecureKeyStore,
    private val quotaManager: QuotaManager,
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    suspend fun complete(
        systemPrompt: String,
        messages: List<Pair<String, String>>,
        modelId: String = OpenRouterPolicy.REQUIRED_MODEL,
        verifiedFreeIds: Set<String> = emptySet(),
        maxTokens: Int = 1500,
        temperature: Double = 0.2
    ): AiNewsResult<OpenRouterCompletion> = withContext(Dispatchers.IO) {
        val payload = OpenRouterPolicy.buildChatPayload(
            systemPrompt = systemPrompt,
            messages = messages,
            modelId = modelId,
            maxTokens = maxTokens,
            temperature = temperature
        )

        val policyError = OpenRouterPolicy.validateOutgoingRequest(
            OpenRouterPolicy.ENDPOINT_URL,
            payload,
            verifiedFreeIds
        )
        if (policyError != null) {
            return@withContext AiNewsResult.Failure(ProviderErrorKind.BLOCKED_POLICY, policyError)
        }

        val apiKey = keyStore.getKey(ProviderKeyType.OPENROUTER)
            ?: return@withContext AiNewsResult.Failure(
                ProviderErrorKind.MISSING_KEY,
                "OpenRouter API key is not configured. Add it in Settings → AI & Data Providers."
            )

        when (val reservation = quotaManager.reserveOpenRouterCall(modelId.trim())) {
            is QuotaReservation.Denied -> {
                return@withContext AiNewsResult.Failure(
                    reservation.kind,
                    reservation.message,
                    retryAfterMs = reservation.retryAfterMs
                )
            }
            QuotaReservation.Allowed -> {}
        }

        val body = payload.toString().toRequestBody(JSON_MEDIA_TYPE)
        val req = Request.Builder()
            .url(OpenRouterPolicy.ENDPOINT_URL)
            .post(body)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .addHeader("Accept", "application/json")
            .addHeader("X-Title", "DCC Lite Chart")
            .build()

        return@withContext try {
            httpClient.newCall(req).execute().use { resp ->
                val code = resp.code
                val respBody = resp.body?.string().orEmpty()
                when {
                    code in 200..299 -> {
                        when (val parsed = OpenRouterPolicy.parseCompletionDetailed(respBody)) {
                            is OpenRouterParseResult.Ok -> {
                                quotaManager.recordOpenRouterSuccess(parsed.completion.returnedModelId)
                                AiNewsResult.Success(parsed.completion, modelId = parsed.completion.returnedModelId)
                            }
                            is OpenRouterParseResult.Err -> {
                                quotaManager.recordOpenRouterError(parsed.kind, parsed.message)
                                AiNewsResult.Failure(parsed.kind, parsed.message, httpCode = code)
                            }
                        }
                    }
                    code == 401 -> {
                        val msg = "OpenRouter authentication failed (HTTP 401). Please check your API key."
                        quotaManager.recordOpenRouterError(ProviderErrorKind.INVALID_KEY, msg)
                        AiNewsResult.Failure(ProviderErrorKind.INVALID_KEY, msg, httpCode = 401)
                    }
                    code == 402 -> {
                        val msg = "OpenRouter rejected the request (HTTP 402). Paid fallback is permanently disabled."
                        quotaManager.recordOpenRouterError(ProviderErrorKind.PAYMENT_REQUIRED_402, msg)
                        AiNewsResult.Failure(ProviderErrorKind.PAYMENT_REQUIRED_402, msg, httpCode = 402)
                    }
                    code == 403 -> {
                        val msg = "OpenRouter denied access (HTTP 403). Verify your key permissions."
                        quotaManager.recordOpenRouterError(ProviderErrorKind.INVALID_KEY, msg)
                        AiNewsResult.Failure(ProviderErrorKind.INVALID_KEY, msg, httpCode = 403)
                    }
                    code == 413 -> {
                        val msg = "Context was too large for the selected free model. Try narrowing the news selection."
                        quotaManager.recordOpenRouterError(ProviderErrorKind.CONTEXT_TOO_LARGE, msg)
                        AiNewsResult.Failure(ProviderErrorKind.CONTEXT_TOO_LARGE, msg, httpCode = 413)
                    }
                    code == 429 -> {
                        val retryMs = parseRetryAfterMs(resp.header("Retry-After"))
                        val msg = "OpenRouter free-tier rate limit reached (HTTP 429). Cooldown started — no paid fallback used."
                        quotaManager.recordOpenRouterError(ProviderErrorKind.RATE_LIMITED_429, msg, retryMs)
                        AiNewsResult.Failure(ProviderErrorKind.RATE_LIMITED_429, msg, httpCode = 429, retryAfterMs = retryMs)
                    }
                    code == 404 || code == 502 || code == 503 || code == 504 -> {
                        val label = if (modelId == OpenRouterPolicy.REQUIRED_MODEL) "Free router" else "Selected free model"
                        val msg = "$label is temporarily unavailable (HTTP $code). No paid fallback will be used — try again or switch free models."
                        quotaManager.recordOpenRouterError(ProviderErrorKind.FREE_ROUTER_UNAVAILABLE, msg, 60_000L)
                        AiNewsResult.Failure(ProviderErrorKind.FREE_ROUTER_UNAVAILABLE, msg, httpCode = code)
                    }
                    else -> {
                        val lower = respBody.lowercase(Locale.US)
                        val kind = if (lower.contains("context") || lower.contains("token")) {
                            ProviderErrorKind.CONTEXT_TOO_LARGE
                        } else ProviderErrorKind.NETWORK_ERROR
                        val msg = if (kind == ProviderErrorKind.CONTEXT_TOO_LARGE) {
                            "Input context exceeded the selected free model limit."
                        } else {
                            "OpenRouter request failed (HTTP $code)."
                        }
                        quotaManager.recordOpenRouterError(kind, msg)
                        AiNewsResult.Failure(kind, msg, httpCode = code)
                    }
                }
            }
        } catch (_: Exception) {
            val msg = "Network error contacting OpenRouter. No paid fallback attempted."
            quotaManager.recordOpenRouterError(ProviderErrorKind.NETWORK_ERROR, msg)
            AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, msg)
        }
    }

    /**
     * Connectivity test using the currently selected free model.
     * Uses max_tokens=256 (NOT 32) so reasoning-capable free models don't exhaust tokens before returning "OK".
     */
    suspend fun testConnection(
        modelId: String = OpenRouterPolicy.REQUIRED_MODEL,
        verifiedFreeIds: Set<String> = emptySet()
    ): AiNewsResult<OpenRouterCompletion> = complete(
        systemPrompt = "You are a connectivity check. Reply concisely with: OK",
        messages = listOf("user" to "Respond with OK."),
        modelId = modelId,
        verifiedFreeIds = verifiedFreeIds,
        maxTokens = 256,
        temperature = 0.0
    )

    private fun parseRetryAfterMs(header: String?): Long? {
        val seconds = header?.trim()?.toLongOrNull() ?: return null
        if (seconds <= 0L) return null
        return seconds.coerceAtMost(21_600L) * 1000L
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    }
}
