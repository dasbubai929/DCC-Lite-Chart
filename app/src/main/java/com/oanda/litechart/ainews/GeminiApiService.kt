package com.oanda.litechart.ainews

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import com.oanda.litechart.ainews.AiNetworkHelper.awaitExecute
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.UUID
import javax.net.ssl.SSLException

enum class GeminiThinkingMode {
    MINIMAL, // Fast: connectivity test & short summaries
    LOW      // Balanced: detailed analysis, event explanations, insights, assistant
}

data class GeminiCompletion(
    val text: String,
    val modelId: String,
    val finishReason: String? = null,
    val promptTokens: Int? = null,
    val candidateTokens: Int? = null,
    val totalTokens: Int? = null,
    val thoughtTokens: Int? = null,
    val elapsedMs: Long = 0L
)

sealed class GeminiParseResult {
    data class Ok(val completion: GeminiCompletion) : GeminiParseResult()
    data class Err(val kind: ProviderErrorKind, val message: String) : GeminiParseResult()
}

/**
 * Pure policy gate, request builder, and robust response parser for Google Gemini Developer API (v1beta).
 *
 * Guarantees:
 * - Official endpoint ONLY: https://generativelanguage.googleapis.com/v1beta/models/{MODEL_ID}:generateContent
 * - API key sent ONLY via x-goog-api-key header (never query param, never logged).
 * - Model ID MUST exist in GeminiModelEligibility.VERIFIED_FREE_TIER_SPECS (and project catalogue if supplied).
 * - Zero paid model fallbacks, zero billing actions, zero automatic provider switching.
 */
object GeminiPolicy {
    const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta"

    fun generateEndpointUrl(modelId: String): String {
        val normalized = GeminiModelEligibility.normalizeModelId(modelId)
        return "$BASE_URL/models/$normalized:generateContent"
    }

    fun validateOutgoingRequest(
        endpointUrl: String,
        modelId: String,
        projectAvailableIds: Set<String> = emptySet()
    ): String? {
        val normalized = GeminiModelEligibility.normalizeModelId(modelId)
        if (!GeminiModelEligibility.isVerifiedFreeModelId(normalized)) {
            return "Model '$normalized' is not permitted in this app configuration."
        }
        val expectedUrl = "$BASE_URL/models/$normalized:generateContent"
        if (endpointUrl != expectedUrl) {
            return "Blocked request to unexpected endpoint outside Google Gemini API v1beta."
        }
        if (projectAvailableIds.isNotEmpty() && !projectAvailableIds.contains(normalized)) {
            return "Model '$normalized' is not available on your Google AI Studio project. Select another active model in AI Settings."
        }
        return null
    }

    /**
     * Normalizes conversation history for Gemini generateContent:
     * - Maps roles to strictly "user" or "model".
     * - Drops leading "model" turns (Gemini requires contents to start with "user").
     * - Merges consecutive same-role turns (prevents HTTP 400 after a failed prior turn).
     */
    fun normalizeContentsRoles(messages: List<Pair<String, String>>): List<Pair<String, String>> {
        val merged = ArrayList<Pair<String, String>>()
        for ((rawRole, rawText) in messages) {
            val text = rawText.trim()
            if (text.isEmpty()) continue
            val role = if (rawRole == "assistant" || rawRole == "model") "model" else "user"
            if (merged.isEmpty() && role == "model") continue
            val prev = merged.lastOrNull()
            if (prev != null && prev.first == role) {
                merged[merged.lastIndex] = role to "${prev.second}\n\n$text"
            } else {
                merged.add(role to text)
            }
        }
        return merged
    }

    /**
     * Builds the official Gemini generateContent JSON request payload:
     * system_instruction + contents (normalized alternating user/model roles) + generationConfig.
     */
    fun buildGeneratePayload(
        systemPrompt: String,
        messages: List<Pair<String, String>>,
        maxOutputTokens: Int = 1500,
        temperature: Double = 0.2,
        modelId: String? = null,
        thinkingMode: GeminiThinkingMode? = null
    ): JSONObject {
        val normalizedTurns = normalizeContentsRoles(messages)
        val contents = JSONArray()
        for ((role, content) in normalizedTurns) {
            contents.put(JSONObject().apply {
                put("role", role)
                put("parts", JSONArray().put(JSONObject().put("text", content)))
            })
        }
        val normalizedModel = modelId?.let { GeminiModelEligibility.normalizeModelId(it) }.orEmpty()
        val genCfg = JSONObject().apply {
            put("maxOutputTokens", maxOutputTokens.coerceIn(128, 8192))
            // gemini-3.5-flash-lite and gemini-3.8-flash deprecate/ignore custom temperature per official docs.
            if (normalizedModel != "gemini-3.5-flash-lite" && normalizedModel != "gemini-3.8-flash") {
                put("temperature", temperature.coerceIn(0.0, 1.0))
            }
            if (thinkingMode != null && normalizedModel.isNotEmpty()) {
                when {
                    normalizedModel.startsWith("gemini-3") -> {
                        // gemini-3.8-flash does not support MINIMAL thinkingLevel (only LOW/MEDIUM/HIGH).
                        // Use uppercase REST enum names per generativelanguage v1beta schema.
                        val supportsMinimal = !normalizedModel.contains("3.8-flash")
                        val level = if (thinkingMode == GeminiThinkingMode.MINIMAL && supportsMinimal) "MINIMAL" else "LOW"
                        put("thinkingConfig", JSONObject().put("thinkingLevel", level))
                    }
                    normalizedModel.startsWith("gemini-2.5") -> {
                        val budget = if (thinkingMode == GeminiThinkingMode.MINIMAL) 0 else 512
                        put("thinkingConfig", JSONObject().put("thinkingBudget", budget))
                    }
                }
            }
        }
        return JSONObject().apply {
            if (systemPrompt.isNotBlank()) {
                put("system_instruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                })
            }
            put("contents", contents)
            put("generationConfig", genCfg)
        }
    }

    /**
     * Extracts a safe, sanitized human-readable error message from a Google API JSON error body.
     */
    fun extractGoogleErrorMessage(rawBody: String): String? {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return null
        return try {
            val errObj = JSONObject(trimmed).optJSONObject("error") ?: return null
            val msg = MarketTextUtils.sanitizeText(optClean(errObj, "message").orEmpty()).take(220)
            msg.ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Produces a safe user-facing network diagnostic WITHOUT leaking API keys, headers, or URLs.
     */
    fun describeNetworkException(e: Exception, normalizedModel: String, elapsedMs: Long = 0L): String {
        val secs = if (elapsedMs > 0L) String.format(Locale.US, " after %.1fs", elapsedMs / 1000.0) else ""
        return when (e) {
            is SocketTimeoutException ->
                "Timed out waiting for Google Gemini ($normalizedModel$secs). Retry or switch to Flash-Lite in AI Settings."
            is UnknownHostException ->
                "No internet connection or DNS lookup failed for Google Gemini API."
            is SSLException ->
                "TLS/SSL error contacting Google Gemini API (${e.javaClass.simpleName}$secs). Check device date/time or network."
            is IOException ->
                "Connection interrupted contacting Google Gemini API (${e.javaClass.simpleName}$secs)."
            else ->
                "Unexpected error contacting Google Gemini API (${e.javaClass.simpleName}$secs)."
        }
    }

    /**
     * Deeply parses Gemini generateContent responses handling every edge case:
     * valid text (skipping thought-only parts), missing/empty candidates, empty/null text,
     * promptFeedback.blockReason, SAFETY / RECITATION / MAX_TOKENS finishReason,
     * top-level error object, and invalid JSON.
     */
    fun parseGenerateResponseDetailed(rawBody: String, requestedModelId: String): GeminiParseResult {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) {
            return GeminiParseResult.Err(
                ProviderErrorKind.EMPTY_RESPONSE,
                "Google Gemini returned an empty body. Please retry or select another model."
            )
        }
        val root = try {
            JSONObject(trimmed)
        } catch (_: Exception) {
            return GeminiParseResult.Err(
                ProviderErrorKind.PARSE_ERROR,
                "Google Gemini returned invalid JSON instead of a readable response."
            )
        }

        // Top-level Google API error envelope
        val errObj = root.optJSONObject("error")
        if (errObj != null) {
            val code = errObj.optInt("code", 0)
            val status = optClean(errObj, "status").orEmpty()
            val msg = MarketTextUtils.sanitizeText(optClean(errObj, "message").orEmpty()).take(200)
            val lower = "$status $msg".lowercase(Locale.US)
            val kind = when {
                code == 401 || lower.contains("api_key_invalid") || lower.contains("api key not valid") -> ProviderErrorKind.INVALID_KEY
                code == 403 || lower.contains("billing") || lower.contains("permission_denied") -> ProviderErrorKind.INVALID_KEY
                code == 404 || lower.contains("not_found") -> ProviderErrorKind.MODEL_UNAVAILABLE
                code == 429 || lower.contains("resource_exhausted") || lower.contains("quota") -> ProviderErrorKind.RATE_LIMITED_429
                lower.contains("context") || lower.contains("token") -> ProviderErrorKind.CONTEXT_TOO_LARGE
                else -> ProviderErrorKind.NETWORK_ERROR
            }
            val safeMsg = when {
                lower.contains("billing") ->
                    "Google Gemini rejected the request due to billing/tier rules. Check your Google AI Studio project settings."
                msg.isNotEmpty() -> "Gemini error${if (code > 0) " ($code)" else ""}: $msg"
                else -> "Google Gemini returned an error."
            }
            return GeminiParseResult.Err(kind, safeMsg)
        }

        val modelVersion = optClean(root, "modelVersion") ?: GeminiModelEligibility.normalizeModelId(requestedModelId)
        val usage = root.optJSONObject("usageMetadata")
        val promptTok = usage?.optInt("promptTokenCount", -1)?.takeIf { it >= 0 }
        val candTok = usage?.optInt("candidatesTokenCount", -1)?.takeIf { it >= 0 }
        val totalTok = usage?.optInt("totalTokenCount", -1)?.takeIf { it >= 0 }
        val thoughtTok = usage?.optInt("thoughtsTokenCount", -1)?.takeIf { it >= 0 }

        // Check prompt-level safety block before inspecting candidates
        val promptFeedback = root.optJSONObject("promptFeedback")
        val blockReason = optClean(promptFeedback, "blockReason")
        if (!blockReason.isNullOrBlank()) {
            return GeminiParseResult.Err(
                ProviderErrorKind.EMPTY_RESPONSE,
                "Google Gemini blocked this prompt (reason: $blockReason). Try rephrasing or selecting fewer headlines."
            )
        }

        val candidates = root.optJSONArray("candidates")
            ?: return GeminiParseResult.Err(
                ProviderErrorKind.EMPTY_RESPONSE,
                "Google Gemini response contained no 'candidates'. Please retry or select another model."
            )
        if (candidates.length() == 0) {
            return GeminiParseResult.Err(
                ProviderErrorKind.EMPTY_RESPONSE,
                "Google Gemini returned zero candidates for this request."
            )
        }

        val first = candidates.optJSONObject(0)
            ?: return GeminiParseResult.Err(
                ProviderErrorKind.PARSE_ERROR,
                "Google Gemini returned a malformed candidate entry."
            )
        val finishReason = optClean(first, "finishReason")

        // Extract visible text parts, intentionally excluding internal thought parts (thought == true)
        val contentObj = first.optJSONObject("content")
        val partsArr = contentObj?.optJSONArray("parts")
        val textBuilder = StringBuilder()
        var sawThoughtOnly = false
        if (partsArr != null) {
            for (i in 0 until partsArr.length()) {
                val p = partsArr.optJSONObject(i) ?: continue
                val isThought = p.optBoolean("thought", false)
                val txt = optClean(p, "text")
                if (isThought) {
                    if (!txt.isNullOrBlank()) sawThoughtOnly = true
                    continue
                }
                if (!txt.isNullOrBlank()) {
                    if (textBuilder.isNotEmpty()) textBuilder.append('\n')
                    textBuilder.append(txt)
                }
            }
        }
        val finalText = textBuilder.toString().trim()
        if (finalText.isNotEmpty()) {
            return GeminiParseResult.Ok(
                GeminiCompletion(
                    text = finalText,
                    modelId = modelVersion,
                    finishReason = finishReason,
                    promptTokens = promptTok,
                    candidateTokens = candTok,
                    totalTokens = totalTok,
                    thoughtTokens = thoughtTok
                )
            )
        }

        // Empty or null text — report exact actionable reason
        return when {
            finishReason.equals("SAFETY", ignoreCase = true) ||
                finishReason.equals("PROHIBITED_CONTENT", ignoreCase = true) ||
                finishReason.equals("BLOCKLIST", ignoreCase = true) ||
                finishReason.equals("SPII", ignoreCase = true) ->
                GeminiParseResult.Err(
                    ProviderErrorKind.EMPTY_RESPONSE,
                    "Google Gemini stopped the reply due to safety/content filtering ($finishReason)."
                )
            finishReason.equals("RECITATION", ignoreCase = true) ->
                GeminiParseResult.Err(
                    ProviderErrorKind.EMPTY_RESPONSE,
                    "Google Gemini stopped the reply due to recitation filtering."
                )
            finishReason.equals("MAX_TOKENS", ignoreCase = true) || sawThoughtOnly ->
                GeminiParseResult.Err(
                    ProviderErrorKind.OUTPUT_TRUNCATED,
                    if (sawThoughtOnly) {
                        "$modelVersion used its output budget on internal thinking before emitting text. Retry or pick Flash-Lite in Settings."
                    } else {
                        "$modelVersion reached the output token limit before emitting readable text. Try a shorter request."
                    }
                )
            else ->
                GeminiParseResult.Err(
                    ProviderErrorKind.EMPTY_RESPONSE,
                    "$modelVersion returned an empty answer${finishReason?.let { " (finish: $it)" } ?: ""}. Try again or switch models."
                )
        }
    }

    /**
     * Converts a Gemini plain-text or JSON response into an AiAnalysis safely without crashing.
     */
    fun parseAnalysis(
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
                        summary = MarketTextUtils.sanitizeText(summary),
                        detailedSummary = detailed?.let { MarketTextUtils.sanitizeText(it) },
                        facts = facts.map { MarketTextUtils.sanitizeText(it) },
                        sentiment = sentiment,
                        sentimentBasis = sentimentBasis?.let { MarketTextUtils.sanitizeText(it) },
                        evidenceLabel = evidence,
                        relevantInstruments = instruments.map { MarketTextUtils.sanitizeText(it) },
                        marketImplications = implications.map { MarketTextUtils.sanitizeText(it) },
                        uncertainties = uncertainties.map { MarketTextUtils.sanitizeText(it) },
                        conflicts = conflicts.map { MarketTextUtils.sanitizeText(it) },
                        sourceIds = verifiedSources.distinct(),
                        modelId = modelId,
                        createdAtMs = createdAtMs,
                        contextVersion = contextVersion,
                        isStructured = true
                    )
                }
            } catch (_: Exception) {
                // Fall through to plain-text parsing below.
            }
        }
        val plain = MarketTextUtils.sanitizeText(cleaned).ifBlank { "No analysis returned." }
        val sections = parsePlainTextSections(plain)
        val summaryText = sections["summary"]?.firstOrNull()?.takeIf { it.isNotBlank() }
        val facts = parseBulletItems(sections["key facts"] ?: sections["facts"])
        val sentimentRaw = sections["sentiment"]?.joinToString(" ").orEmpty()
        val detectedSentiment = if (sentimentRaw.isNotBlank()) {
            NewsSentiment.fromRaw(sentimentRaw)
        } else {
            Regex("(?im)^\\s*(?:\\*\\*)?sentiment(?:\\*\\*)?\\s*[:\\-]\\s*([a-z /]+)")
                .find(plain)?.groupValues?.getOrNull(1)?.let { NewsSentiment.fromRaw(it) } ?: NewsSentiment.UNCLEAR
        }
        val sentimentBasis = when {
            sentimentRaw.contains("—") -> sentimentRaw.substringAfter("—").trim()
            sentimentRaw.contains(" – ") -> sentimentRaw.substringAfter(" – ").trim()
            sentimentRaw.contains(" - ") -> sentimentRaw.substringAfter(" - ").trim()
            Regex("\\(([^)]+)\\)").containsMatchIn(sentimentRaw) ->
                Regex("\\(([^)]+)\\)").find(sentimentRaw)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            else -> ""
        }.ifBlank { "Based on supplied evidence." }
        val evidenceRaw = sections["evidence level"]?.joinToString(" ").orEmpty()
        val evidenceLabel = if (evidenceRaw.isNotBlank()) {
            normalizeEvidenceLabel(evidenceRaw)
        } else {
            "Limited evidence"
        }
        val instruments = sections["relevant instruments"]
            ?.joinToString(",")
            ?.split(",")
            ?.map { it.trim().trim('•', '-', '*') }
            ?.filter { it.isNotBlank() && !it.equals("none", ignoreCase = true) }
            ?.distinct()
            .orEmpty()
        val implications = parseBulletItems(sections["market implications"] ?: sections["implications"])
        val conflicts = parseBulletItems(sections["conflicts"])
            .filterNot { it.equals("none noted", ignoreCase = true) || it.equals("none", ignoreCase = true) }
        val uncertainties = parseBulletItems(sections["uncertainties"])
        val matchedSources = AiContextBuilder.matchCitedSourceIds(plain, allowedSourceIds)
        val hasStructuredHeadings = sections.keys.any {
            it in setOf("summary", "key facts", "sentiment", "evidence level", "market implications")
        }
        val firstBlock = plain.lineSequence().firstOrNull { it.isNotBlank() }?.take(420) ?: plain.take(420)
        return AiAnalysis(
            analysisId = UUID.randomUUID().toString(),
            targetId = targetId,
            targetType = targetType,
            analysisType = analysisType,
            summary = if (summaryText != null) summaryText else if (plain.length <= 500) plain else firstBlock,
            detailedSummary = when {
                sections["summary"] != null && (sections["summary"]?.size ?: 0) > 1 ->
                    sections["summary"]!!.drop(1).joinToString("\n")
                summaryText != null -> null
                plain.length > 500 -> plain
                else -> null
            },
            facts = facts,
            sentiment = detectedSentiment,
            sentimentBasis = sentimentBasis,
            evidenceLabel = evidenceLabel,
            relevantInstruments = instruments,
            marketImplications = implications,
            uncertainties = uncertainties,
            conflicts = conflicts,
            sourceIds = matchedSources,
            modelId = modelId,
            createdAtMs = createdAtMs,
            contextVersion = contextVersion,
            isStructured = hasStructuredHeadings
        )
    }

    private fun parsePlainTextSections(text: String): Map<String, List<String>> {
        val knownHeadings = setOf(
            "summary", "key facts", "facts", "sentiment", "evidence level",
            "relevant instruments", "market implications", "implications",
            "conflicts", "uncertainties", "sources"
        )
        val out = LinkedHashMap<String, MutableList<String>>()
        var currentKey: String? = null
        val headingRegex = Regex("^\\s*(?:[#*]+\\s*)?([A-Za-z ]+?)(?:\\*\\*)?\\s*:\\s*(?:\\*\\*)?\\s*(.*)$")
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val m = headingRegex.matchEntire(line)
            val candidate = m?.groupValues?.getOrNull(1)?.trim()?.lowercase(Locale.US)
            if (m != null && candidate != null && candidate in knownHeadings) {
                currentKey = candidate
                val list = out.getOrPut(candidate) { ArrayList() }
                val rest = m.groupValues[2].trim().trimEnd('*')
                if (rest.isNotEmpty()) list.add(rest)
            } else if (currentKey != null) {
                out.getOrPut(currentKey) { ArrayList() }.add(line)
            }
        }
        return out
    }

    private fun parseBulletItems(lines: List<String>?): List<String> {
        if (lines.isNullOrEmpty()) return emptyList()
        return lines.map { line ->
            line.trim()
                .removePrefix("•")
                .removePrefix("-")
                .removePrefix("*")
                .trim()
        }.filter { it.isNotBlank() }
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
 * Provider 2: Google Gemini Developer API (Free Tier ONLY).
 *
 * Uses official v1beta generateContent with x-goog-api-key header.
 * Zero paid model fallbacks, zero billing actions, zero silent model switching, zero retries.
 */
class GeminiApiService(
    private val keyStore: SecureKeyStore,
    private val quotaManager: QuotaManager,
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    suspend fun generate(
        systemPrompt: String,
        messages: List<Pair<String, String>>,
        modelId: String = GeminiModelEligibility.DEFAULT_RECOMMENDED_MODEL_ID,
        projectAvailableIds: Set<String> = emptySet(),
        maxOutputTokens: Int = 1500,
        temperature: Double = 0.2,
        thinkingMode: GeminiThinkingMode = GeminiThinkingMode.LOW,
        explicitApiKey: String? = null,
        clientOverride: OkHttpClient? = null,
        suppressModelCooldownOn429: Boolean = false
    ): AiNewsResult<GeminiCompletion> = withContext(Dispatchers.IO) {
        val normalizedModel = GeminiModelEligibility.normalizeModelId(modelId)
        val endpointUrl = GeminiPolicy.generateEndpointUrl(normalizedModel)

        val policyError = GeminiPolicy.validateOutgoingRequest(endpointUrl, normalizedModel, projectAvailableIds)
        if (policyError != null) {
            return@withContext AiNewsResult.Failure(ProviderErrorKind.BLOCKED_POLICY, policyError)
        }

        val apiKey: String
        if (!explicitApiKey.isNullOrBlank()) {
            apiKey = explicitApiKey.trim()
        } else {
            val keys = keyStore.getKeyList(ProviderKeyType.GEMINI)
            if (keys.isEmpty()) {
                return@withContext AiNewsResult.Failure(
                    ProviderErrorKind.MISSING_KEY,
                    "Google Gemini API key is not configured. Add your Google AI Studio key in AI Settings."
                )
            }
            when (val keyRes = quotaManager.selectNextEligibleGatewayKey(GatewayProvider.GEMINI, keys)) {
                is PoolKeyReservation.Denied -> {
                    return@withContext AiNewsResult.Failure(keyRes.kind, keyRes.message, retryAfterMs = keyRes.retryAfterMs)
                }
                is PoolKeyReservation.Allowed -> apiKey = keyRes.apiKey
            }
        }

        when (val reservation = quotaManager.reserveGeminiCall(normalizedModel)) {
            is QuotaReservation.Denied -> {
                return@withContext AiNewsResult.Failure(
                    reservation.kind,
                    reservation.message,
                    retryAfterMs = reservation.retryAfterMs
                )
            }
            QuotaReservation.Allowed -> {}
        }

        val payload = GeminiPolicy.buildGeneratePayload(
            systemPrompt = systemPrompt,
            messages = messages,
            maxOutputTokens = maxOutputTokens,
            temperature = temperature,
            modelId = normalizedModel,
            thinkingMode = thinkingMode
        )
        val req = Request.Builder()
            .url(endpointUrl)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .addHeader("Accept", "application/json")
            .build()

        val activeClient = clientOverride ?: httpClient
        val startedMs = System.currentTimeMillis()
        return@withContext try {
            activeClient.awaitExecute(req).use { resp ->
                val elapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
                val code = resp.code
                val respBody = resp.body?.string().orEmpty()
                when {
                    code in 200..299 -> {
                        when (val parsed = GeminiPolicy.parseGenerateResponseDetailed(respBody, normalizedModel)) {
                            is GeminiParseResult.Ok -> {
                                val enriched = parsed.completion.copy(elapsedMs = elapsedMs)
                                quotaManager.recordGeminiSuccess(normalizedModel)
                                quotaManager.recordGatewayKeySuccess(GatewayProvider.GEMINI, apiKey)
                                AiNewsResult.Success(enriched, modelId = enriched.modelId)
                            }
                            is GeminiParseResult.Err -> {
                                quotaManager.recordGeminiError(parsed.kind, parsed.message, modelId = normalizedModel)
                                AiNewsResult.Failure(parsed.kind, parsed.message, httpCode = code)
                            }
                        }
                    }
                    code == 400 -> {
                        val parsedErr = (GeminiPolicy.parseGenerateResponseDetailed(respBody, normalizedModel) as? GeminiParseResult.Err)
                        val msg = parsedErr?.message ?: "Google Gemini rejected the request format (HTTP 400)."
                        val kind = parsedErr?.kind ?: ProviderErrorKind.PARSE_ERROR
                        quotaManager.recordGeminiError(kind, msg, modelId = normalizedModel)
                        if (kind == ProviderErrorKind.INVALID_KEY) {
                            quotaManager.recordGatewayKeyError(GatewayProvider.GEMINI, apiKey, ProviderErrorKind.INVALID_KEY, msg)
                        }
                        AiNewsResult.Failure(kind, msg, httpCode = 400)
                    }
                    code == 401 -> {
                        val msg = "Google Gemini authentication failed (HTTP 401). Check your Google AI Studio API key."
                        quotaManager.recordGeminiError(ProviderErrorKind.INVALID_KEY, msg, modelId = normalizedModel)
                        quotaManager.recordGatewayKeyError(GatewayProvider.GEMINI, apiKey, ProviderErrorKind.INVALID_KEY, msg)
                        AiNewsResult.Failure(ProviderErrorKind.INVALID_KEY, msg, httpCode = 401)
                    }
                    code == 402 -> {
                        val msg = "Google Gemini returned HTTP 402 (payment required). Stopped immediately — no paid fallback attempted."
                        quotaManager.recordGeminiError(ProviderErrorKind.PAYMENT_REQUIRED_402, msg, modelId = normalizedModel)
                        quotaManager.recordGatewayKeyError(GatewayProvider.GEMINI, apiKey, ProviderErrorKind.PAYMENT_REQUIRED_402, msg)
                        AiNewsResult.Failure(ProviderErrorKind.PAYMENT_REQUIRED_402, msg, httpCode = 402)
                    }
                    code == 403 -> {
                        val detail = GeminiPolicy.extractGoogleErrorMessage(respBody)
                        val lower = respBody.lowercase(Locale.US)
                        val isAuthErr = lower.contains("api_key") || lower.contains("api key") ||
                            lower.contains("unauthenticated") || lower.contains("permission_denied") ||
                            lower.contains("billing")
                        val kind = if (isAuthErr) ProviderErrorKind.INVALID_KEY else ProviderErrorKind.ENDPOINT_UNAVAILABLE
                        val msg = when {
                            detail != null -> "Google Gemini denied access (HTTP 403): $detail"
                            lower.contains("billing") -> "Google Gemini blocked this request due to billing/tier rules (HTTP 403)."
                            else -> "Google Gemini denied access (HTTP 403). Check your API key restrictions."
                        }
                        quotaManager.recordGeminiError(kind, msg, modelId = normalizedModel)
                        if (isAuthErr) {
                            quotaManager.recordGatewayKeyError(GatewayProvider.GEMINI, apiKey, ProviderErrorKind.INVALID_KEY, msg)
                        }
                        AiNewsResult.Failure(kind, msg, httpCode = 403)
                    }
                    code == 404 -> {
                        val detail = GeminiPolicy.extractGoogleErrorMessage(respBody)
                        val msg = if (detail != null) {
                            "Gemini model '$normalizedModel' unavailable (HTTP 404): $detail"
                        } else {
                            "Gemini model '$normalizedModel' is unavailable on your project (HTTP 404). Refresh models in AI Settings."
                        }
                        quotaManager.recordGeminiError(ProviderErrorKind.MODEL_UNAVAILABLE, msg, modelId = normalizedModel)
                        AiNewsResult.Failure(ProviderErrorKind.MODEL_UNAVAILABLE, msg, httpCode = 404)
                    }
                    code == 429 -> {
                        val retryMs = parseRetryAfterMs(resp.header("Retry-After"))
                        val detail = GeminiPolicy.extractGoogleErrorMessage(respBody)
                        val msg = if (detail != null) {
                            "Rate limit on $normalizedModel (HTTP 429): $detail"
                        } else {
                            "Rate limit reached on $normalizedModel (HTTP 429). Per-model cooldown started — other active models stay available."
                        }
                        if (!suppressModelCooldownOn429) {
                            quotaManager.recordGeminiError(ProviderErrorKind.RATE_LIMITED_429, msg, retryMs, modelId = normalizedModel)
                        }
                        if (keyStore.getKeyList(ProviderKeyType.GEMINI).size > 1) {
                            quotaManager.recordGatewayKeyError(GatewayProvider.GEMINI, apiKey, ProviderErrorKind.RATE_LIMITED_429, msg, retryMs)
                        }
                        AiNewsResult.Failure(ProviderErrorKind.RATE_LIMITED_429, msg, httpCode = 429, retryAfterMs = retryMs)
                    }
                    else -> {
                        val detail = GeminiPolicy.extractGoogleErrorMessage(respBody)
                        val msg = if (detail != null) {
                            "Google Gemini server error (HTTP $code): $detail"
                        } else {
                            "Google Gemini server error (HTTP $code). Please retry later."
                        }
                        quotaManager.recordGeminiError(ProviderErrorKind.NETWORK_ERROR, msg, modelId = normalizedModel)
                        AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, msg, httpCode = code)
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            // Refund local quota ONLY when request never reached Google (DNS/connect failure).
            val refunded = e is UnknownHostException || e is java.net.ConnectException
            if (refunded) quotaManager.refundGeminiCallOffline()
            val elapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
            val baseMsg = GeminiPolicy.describeNetworkException(e, normalizedModel, elapsedMs)
            val msg = if (refunded) "$baseMsg (quota refunded)" else baseMsg
            quotaManager.recordGeminiError(ProviderErrorKind.NETWORK_ERROR, msg, modelId = normalizedModel)
            AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, msg)
        }
    }

    suspend fun testConnection(
        modelId: String = GeminiModelEligibility.DEFAULT_RECOMMENDED_MODEL_ID,
        projectAvailableIds: Set<String> = emptySet(),
        explicitApiKey: String? = null
    ): AiNewsResult<GeminiCompletion> = generate(
        systemPrompt = "You are a connectivity check. Reply strictly with: OK",
        messages = listOf("user" to "Respond with OK."),
        modelId = modelId,
        projectAvailableIds = projectAvailableIds,
        maxOutputTokens = 2048,
        temperature = 0.0,
        thinkingMode = if (GeminiModelEligibility.normalizeModelId(modelId).contains("3.8-flash")) {
            GeminiThinkingMode.LOW
        } else {
            GeminiThinkingMode.MINIMAL
        },
        explicitApiKey = explicitApiKey
    )

    private fun parseRetryAfterMs(header: String?): Long? {
        val seconds = header?.trim()?.toLongOrNull() ?: return null
        if (seconds <= 0L) return null
        return seconds.coerceAtMost(21_600L) * 1000L
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient = AiNetworkHelper.geminiClient
    }
}
