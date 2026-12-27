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
    val returnedModelId: String?
)

/**
 * Pure policy enforcement & payload validation for OpenRouter free-only access.
 * Shared by production calls and unit tests.
 */
object OpenRouterPolicy {
    const val ENDPOINT_URL = "https://openrouter.ai/api/v1/chat/completions"
    const val REQUIRED_MODEL = "openrouter/free"

    fun validateOutgoingRequest(endpointUrl: String, payload: JSONObject): String? {
        if (endpointUrl != ENDPOINT_URL) {
            return "Blocked request to non-OpenRouter endpoint."
        }
        val model = payload.optString("model", "").trim()
        if (model != REQUIRED_MODEL) {
            return "Blocked model '$model'. Only '$REQUIRED_MODEL' is permitted."
        }
        if (payload.has("models") || payload.has("route") || payload.has("fallback")) {
            return "Blocked fallback routing fields; only single '$REQUIRED_MODEL' route is allowed."
        }
        return null
    }

    fun buildChatPayload(
        systemPrompt: String,
        messages: List<Pair<String, String>>,
        maxTokens: Int = 900,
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
            put("model", REQUIRED_MODEL)
            put("messages", msgArr)
            put("max_tokens", maxTokens.coerceIn(32, 2000))
            put("temperature", temperature.coerceIn(0.0, 1.0))
        }
    }

    fun parseCompletionResponse(rawBody: String): OpenRouterCompletion? {
        return try {
            val root = JSONObject(rawBody)
            val returnedModel = if (root.has("model") && !root.isNull("model")) {
                root.optString("model", "").trim().takeIf { it.isNotEmpty() }
            } else null
            val choices = root.optJSONArray("choices") ?: return null
            if (choices.length() == 0) return null
            val first = choices.optJSONObject(0) ?: return null
            val msg = first.optJSONObject("message") ?: return null
            val content = if (msg.has("content") && !msg.isNull("content")) {
                msg.optString("content", "").trim()
            } else ""
            if (content.isEmpty()) return null
            OpenRouterCompletion(text = content, returnedModelId = returnedModel)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Parses a structured AI analysis JSON response safely.
     * Falls back to plain-text display without crashing if the model returns non-JSON.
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
                    val detailed = if (obj.has("detailed_summary") && !obj.isNull("detailed_summary")) {
                        obj.optString("detailed_summary", "").trim().takeIf { it.isNotEmpty() }
                    } else null
                    val facts = readStringArray(obj, "facts")
                    val sentiment = NewsSentiment.fromRaw(obj.optString("sentiment", "neutral"))
                    val sentimentBasis = if (obj.has("sentiment_basis") && !obj.isNull("sentiment_basis")) {
                        obj.optString("sentiment_basis", "").trim().takeIf { it.isNotEmpty() }
                    } else null
                    val evidence = normalizeEvidenceLabel(obj.optString("evidence_level", ""))
                    val instruments = readStringArray(obj, "relevant_instruments")
                    val implications = readStringArray(obj, "market_implications")
                    val uncertainties = readStringArray(obj, "uncertainties")
                    val conflicts = readStringArray(obj, "conflicts")
                    // Only allow source IDs that actually exist in our provided evidence when constrained.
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
                // Fall through to safe plain-text fallback below.
            }
        }
        val plain = ForexFactoryParser.sanitizeText(cleaned).ifBlank { "No analysis returned." }
        return AiAnalysis(
            analysisId = UUID.randomUUID().toString(),
            targetId = targetId,
            targetType = targetType,
            analysisType = analysisType,
            summary = plain.take(500),
            detailedSummary = if (plain.length > 500) plain else null,
            facts = emptyList(),
            sentiment = NewsSentiment.NEUTRAL,
            sentimentBasis = "Model returned unstructured text; sentiment was not fabricated.",
            evidenceLabel = "Limited evidence",
            relevantInstruments = emptyList(),
            marketImplications = emptyList(),
            uncertainties = listOf("Structured response could not be parsed; showing plain text as returned."),
            conflicts = emptyList(),
            sourceIds = allowedSourceIds.toList().take(8),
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
}

/**
 * Provider 2: OpenRouter ONLY, strictly pinned to "openrouter/free".
 *
 * Every call passes through:
 * 1. OpenRouterPolicy.validateOutgoingRequest()
 * 2. QuotaManager.reserveOpenRouterCall("openrouter/free")
 *
 * Zero paid model fallbacks, zero automatic retries, zero x402/wallet logic.
 */
class OpenRouterApiService(
    private val keyStore: SecureKeyStore,
    private val quotaManager: QuotaManager,
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    suspend fun complete(
        systemPrompt: String,
        messages: List<Pair<String, String>>,
        maxTokens: Int = 900,
        temperature: Double = 0.2
    ): AiNewsResult<OpenRouterCompletion> = withContext(Dispatchers.IO) {
        val payload = OpenRouterPolicy.buildChatPayload(
            systemPrompt = systemPrompt,
            messages = messages,
            maxTokens = maxTokens,
            temperature = temperature
        )

        val policyError = OpenRouterPolicy.validateOutgoingRequest(OpenRouterPolicy.ENDPOINT_URL, payload)
        if (policyError != null) {
            return@withContext AiNewsResult.Failure(ProviderErrorKind.BLOCKED_POLICY, policyError)
        }

        val apiKey = keyStore.getKey(ProviderKeyType.OPENROUTER)
            ?: return@withContext AiNewsResult.Failure(
                ProviderErrorKind.MISSING_KEY,
                "OpenRouter API key is not configured. Add it in Settings → AI & Data Providers."
            )

        when (val reservation = quotaManager.reserveOpenRouterCall(OpenRouterPolicy.REQUIRED_MODEL)) {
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
                        val parsed = OpenRouterPolicy.parseCompletionResponse(respBody)
                        if (parsed != null) {
                            quotaManager.recordOpenRouterSuccess(parsed.returnedModelId)
                            AiNewsResult.Success(parsed, modelId = parsed.returnedModelId)
                        } else {
                            val msg = "OpenRouter returned an empty or unreadable response."
                            quotaManager.recordOpenRouterError(ProviderErrorKind.PARSE_ERROR, msg)
                            AiNewsResult.Failure(ProviderErrorKind.PARSE_ERROR, msg, httpCode = code)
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
                        val msg = "Context was too large for the free model. Try narrowing the news selection."
                        quotaManager.recordOpenRouterError(ProviderErrorKind.CONTEXT_TOO_LARGE, msg)
                        AiNewsResult.Failure(ProviderErrorKind.CONTEXT_TOO_LARGE, msg, httpCode = 413)
                    }
                    code == 429 -> {
                        val retryMs = parseRetryAfterMs(resp.header("Retry-After"))
                        val msg = "OpenRouter free-tier rate limit reached (HTTP 429). Please wait before retrying."
                        quotaManager.recordOpenRouterError(ProviderErrorKind.RATE_LIMITED_429, msg, retryMs)
                        AiNewsResult.Failure(ProviderErrorKind.RATE_LIMITED_429, msg, httpCode = 429, retryAfterMs = retryMs)
                    }
                    code == 404 || code == 502 || code == 503 || code == 504 -> {
                        val msg = "OpenRouter free router is temporarily unavailable (HTTP $code). No paid fallback will be used — try again later."
                        quotaManager.recordOpenRouterError(ProviderErrorKind.FREE_ROUTER_UNAVAILABLE, msg, 60_000L)
                        AiNewsResult.Failure(ProviderErrorKind.FREE_ROUTER_UNAVAILABLE, msg, httpCode = code)
                    }
                    else -> {
                        val lower = respBody.lowercase(Locale.US)
                        val kind = if (lower.contains("context") || lower.contains("token")) {
                            ProviderErrorKind.CONTEXT_TOO_LARGE
                        } else ProviderErrorKind.NETWORK_ERROR
                        val msg = if (kind == ProviderErrorKind.CONTEXT_TOO_LARGE) {
                            "Input context exceeded the free model limit."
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
     * Minimal connectivity test using strictly "openrouter/free" (counts toward daily 40-request cap).
     */
    suspend fun testConnection(): AiNewsResult<OpenRouterCompletion> = complete(
        systemPrompt = "Reply strictly with the word OK.",
        messages = listOf("user" to "Connectivity test."),
        maxTokens = 32,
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
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    }
}
