package com.oanda.litechart.ainews

import com.oanda.litechart.ainews.AiNetworkHelper.awaitExecute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import javax.net.ssl.SSLException

enum class GroqStructuredMode {
    NONE,
    JSON_SCHEMA,
    JSON_OBJECT
}

data class GroqEffortDecision(
    val reasoningEffort: String,
    val maxCompletionTokens: Int,
    val maxInputTokens: Int
)

data class GroqCompletion(
    val text: String,
    val modelId: String,
    val finishReason: String? = null,
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    val totalTokens: Int? = null,
    val elapsedMs: Long = 0L,
    val reservationId: Long? = null
)

sealed class GroqParseResult {
    data class Ok(val completion: GroqCompletion) : GroqParseResult()
    data class Err(val kind: ProviderErrorKind, val message: String) : GroqParseResult()
}

data class GroqModelsCheckResult(
    val availableTargetModels: Set<String>,
    val allReturnedCount: Int,
    val elapsedMs: Long
)

/**
 * Pure-Kotlin prompt compactor for Groq's tight free-tier TPM budget (~8,000 TPM).
 * Preserves <chart_data> (prices, indicators, VP/levels), system prompt, and user question verbatim
 * while trimming verbose news bodies inside <untrusted_evidence> when needed.
 */
object AiPromptCompactor {
    private const val DEFAULT_MAX_GROQ_INPUT_TOKENS = 3_500
    // Matches intraday "28 14:35,...", Daily/Weekly "2026-12-28,...", and MTF "28 Dec 14:35,..."
    private val OHLCV_ROW_REGEX = Regex(
        "^(?:\\d{2}[ \\-]\\d{2}[:\\-]\\d{2}|\\d{4}-\\d{2}-\\d{2}|\\d{2} [A-Za-z]{3} \\d{2}:\\d{2}).*,"
    )

    fun compactForGroq(
        systemPrompt: String,
        messages: List<Pair<String, String>>,
        maxEstimatedInputTokens: Int = DEFAULT_MAX_GROQ_INPUT_TOKENS
    ): List<Pair<String, String>> {
        val sysTokens = AiGatewayModels.estimateTokens(systemPrompt)
        fun totalTokens(list: List<Pair<String, String>>): Int =
            sysTokens + list.sumOf { AiGatewayModels.estimateTokens(it.second) }

        if (totalTokens(messages) <= maxEstimatedInputTokens || messages.isEmpty()) return messages

        val out = messages.toMutableList()

        // Step 1: trim older history turns first (keep latest turn intact)
        if (out.size > 1) {
            for (i in 0 until out.lastIndex) {
                if (totalTokens(out) <= maxEstimatedInputTokens) return out
                val (role, text) = out[i]
                if (text.length > 260) {
                    out[i] = role to (text.take(240).trimEnd() + "…")
                }
            }
        }
        if (totalTokens(out) <= maxEstimatedInputTokens) return out

        // Step 2: trim verbose <untrusted_evidence> inside the latest user message (preserving High-impact events)
        val lastIdx = out.lastIndex
        val (lastRole, lastText0) = out[lastIdx]
        var working = lastText0
        val evStart = working.indexOf("<untrusted_evidence>")
        val evEnd = working.indexOf("</untrusted_evidence>")
        if (evStart >= 0 && evEnd > evStart) {
            val before = working.substring(0, evStart + "<untrusted_evidence>".length)
            val evidence = working.substring(evStart + "<untrusted_evidence>".length, evEnd)
            val after = working.substring(evEnd)
            val otherTokens = sysTokens + out.dropLast(1).sumOf { AiGatewayModels.estimateTokens(it.second) } +
                AiGatewayModels.estimateTokens(before) + AiGatewayModels.estimateTokens(after) + 25
            val allowedEvTokens = (maxEstimatedInputTokens - otherTokens).coerceAtLeast(180)
            if (AiGatewayModels.estimateTokens(evidence) > allowedEvTokens) {
                val trimmed = trimEvidencePreservingHighImpact(evidence, allowedEvTokens)
                working = "$before\n$trimmed\n$after"
                out[lastIdx] = lastRole to working
            }
        }
        if (totalTokens(out) <= maxEstimatedInputTokens) return out

        // Step 3: trim oldest raw OHLCV bar rows inside <chart_data> (keeping indicators, VP, levels, summary & recent bars)
        val chartStart = working.indexOf("<chart_data>")
        val chartEnd = working.indexOf("</chart_data>")
        if (chartStart >= 0 && chartEnd > chartStart) {
            val before = working.substring(0, chartStart)
            val chartBlock = working.substring(chartStart, chartEnd + "</chart_data>".length)
            val after = working.substring(chartEnd + "</chart_data>".length)
            val otherTokens = sysTokens + out.dropLast(1).sumOf { AiGatewayModels.estimateTokens(it.second) } +
                AiGatewayModels.estimateTokens(before) + AiGatewayModels.estimateTokens(after) + 20
            val allowedChartTokens = (maxEstimatedInputTokens - otherTokens).coerceAtLeast(350)
            val compactedChart = trimChartDataPreservingSummary(chartBlock, allowedChartTokens)
            working = "$before$compactedChart$after"
            out[lastIdx] = lastRole to working
        }
        if (totalTokens(out) <= maxEstimatedInputTokens) return out

        // Step 4: final hard guard — preserve trailing "User question:" block so the user's query is never chopped off.
        val questionMarker = "\n\nUser question:\n"
        val qIdx = working.lastIndexOf(questionMarker)
        val preservedTail = if (qIdx >= 0) working.substring(qIdx) else ""
        val headBody = if (qIdx >= 0) working.substring(0, qIdx) else working
        val tailTok = AiGatewayModels.estimateTokens(preservedTail)
        val remainingTokens = (maxEstimatedInputTokens - sysTokens - out.dropLast(1).sumOf { AiGatewayModels.estimateTokens(it.second) } - tailTok - 15)
            .coerceAtLeast(200)
        var cutChars = (headBody.length * (remainingTokens.toDouble() / AiGatewayModels.estimateTokens(headBody).coerceAtLeast(1))).toInt()
            .coerceIn(200.coerceAtMost(headBody.length), headBody.length)
        while (cutChars > 200 && AiGatewayModels.estimateTokens(headBody.take(cutChars)) > remainingTokens) {
            cutChars = (cutChars * 0.85).toInt().coerceAtLeast(200)
        }
        if (cutChars < headBody.length) {
            val truncated = headBody.take(cutChars) + "\n[trimmed for Groq free-tier TPM budget]" + preservedTail
            out[lastIdx] = lastRole to truncated
        }
        return out
    }

    private fun trimEvidencePreservingHighImpact(evidence: String, maxTokens: Int): String {
        val lines = evidence.lineSequence().toList()
        // Keep single-story header lines intact in original order (never hoist prose containing "high" above Headline:).
        val isMultiItemFeed = lines.any { it.startsWith("- [ID:") || it.startsWith("NEWS STORIES") || it.startsWith("CALENDAR EVENTS") }
        if (!isMultiItemFeed) {
            val kept = ArrayList<String>()
            var usedTok = 0
            for (line in lines) {
                if (line.isBlank()) continue
                val clipped = if (line.length > 320) line.take(317) + "…" else line
                val t = AiGatewayModels.estimateTokens(clipped) + 1
                if (usedTok + t > maxTokens) break
                kept.add(clipped)
                usedTok += t
            }
            return if (kept.isEmpty()) evidence.take((maxTokens * 2).coerceAtLeast(120))
            else kept.joinToString("\n") + "\n[verbose evidence trimmed for Groq free-tier TPM budget]"
        }

        // Group lines into intact blocks per story/event so body lines stay attached to their headline.
        val blocks = ArrayList<Pair<Boolean, List<String>>>()
        var current = ArrayList<String>()
        var currentPriority = false
        fun flush() {
            if (current.isNotEmpty()) {
                blocks.add(currentPriority to current.toList())
                current = ArrayList()
                currentPriority = false
            }
        }
        for (line in lines) {
            if (line.isBlank()) continue
            val startsNew = line.startsWith("- [ID:") || line.startsWith("NEWS STORIES") || line.startsWith("CALENDAR EVENTS")
            if (startsNew) {
                flush()
                currentPriority = line.startsWith("NEWS STORIES") || line.startsWith("CALENDAR EVENTS") ||
                    line.contains("| High |", ignoreCase = true)
            }
            current.add(line)
        }
        flush()

        val ordered = blocks.filter { it.first } + blocks.filter { !it.first }
        val kept = ArrayList<String>()
        var usedTok = 0
        for ((_, blk) in ordered) {
            val remaining = maxTokens - usedTok
            if (remaining <= 0) break
            val joined = blk.joinToString("\n") { if (it.length > 260) it.take(257) + "…" else it }
            val t = AiGatewayModels.estimateTokens(joined) + 1
            if (t <= remaining) {
                kept.add(joined)
                usedTok += t
            } else {
                // Keep the block headline + as many body lines as fit instead of dropping the whole high-impact event.
                val partial = ArrayList<String>()
                var pTok = 0
                for (ln in blk) {
                    val clipped = if (ln.length > 240) ln.take(237) + "…" else ln
                    val lt = AiGatewayModels.estimateTokens(clipped) + 1
                    if (partial.isNotEmpty() && pTok + lt > remaining) break
                    if (partial.isEmpty() && lt > remaining) break
                    partial.add(clipped)
                    pTok += lt
                }
                if (partial.isNotEmpty()) {
                    kept.add(partial.joinToString("\n"))
                    usedTok += pTok
                }
            }
        }
        if (kept.isEmpty()) return evidence.take((maxTokens * 2).coerceAtLeast(120))
        return kept.joinToString("\n") + "\n[older/verbose evidence trimmed for Groq free-tier TPM budget]"
    }

    private fun trimChartDataPreservingSummary(chartBlock: String, maxTokens: Int): String {
        if (AiGatewayModels.estimateTokens(chartBlock) <= maxTokens) return chartBlock
        val lines = chartBlock.lineSequence().toMutableList()
        val csvIndices = lines.indices.filter { OHLCV_ROW_REGEX.containsMatchIn(lines[it]) }
        if (csvIndices.isEmpty()) return chartBlock

        // Drop oldest OHLCV CSV rows while keeping the last 16 bars if budget allows
        val toDrop = ArrayList<Int>()
        val protectedCount = 16.coerceAtMost(csvIndices.size)
        val droppable = csvIndices.dropLast(protectedCount) + csvIndices.takeLast(protectedCount)
        var currentTok = AiGatewayModels.estimateTokens(chartBlock)
        for (idx in droppable) {
            if (currentTok <= maxTokens) break
            currentTok -= AiGatewayModels.estimateTokens(lines[idx]) + 1
            toDrop.add(idx)
        }
        val dropSet = toDrop.toHashSet()
        val kept = lines.filterIndexed { i, _ -> i !in dropSet }
        val note = "[${dropSet.size} older OHLCV bar(s) omitted for Groq free-tier TPM budget]"
        return if (kept.lastOrNull() == "</chart_data>") {
            (kept.dropLast(1) + note + "</chart_data>").joinToString("\n")
        } else {
            (kept + note).joinToString("\n")
        }
    }
}

/**
 * Pure policy, request builder, header parser, and response parser for Groq OpenAI-compatible API.
 */
object GroqPolicy {
    const val BASE_URL = "https://api.groq.com/openai/v1"
    const val CHAT_COMPLETIONS_URL = "$BASE_URL/chat/completions"
    const val MODELS_URL = "$BASE_URL/models"

    private val DURATION_PART_REGEX = Regex("(\\d+(?:\\.\\d+)?)(ms|h|m|s)")
    private val THINK_TAG_REGEX = Regex("(?is)<think>.*?</think>\\s*")

    fun validateRequest(url: String, modelId: String): String? {
        val norm = AiGatewayModels.normalizeModelId(modelId)
        if (!AiGatewayModels.isGroqModel(norm)) {
            return "Model '$norm' is not an enabled Groq model."
        }
        if (url != CHAT_COMPLETIONS_URL) {
            return "Blocked unexpected endpoint outside Groq API v1."
        }
        return null
    }

    fun buildAnalysisJsonSchema(): JSONObject {
        val stringArr = JSONObject()
            .put("type", "array")
            .put("items", JSONObject().put("type", "string"))
        val nullableString = JSONObject()
            .put("type", JSONArray().put("string").put("null"))
        val properties = JSONObject()
            .put("summary", JSONObject().put("type", "string"))
            .put("detailed_summary", nullableString)
            .put("facts", stringArr)
            .put("sentiment", JSONObject().put("type", "string").put("enum", JSONArray(listOf("bullish", "bearish", "neutral", "mixed", "unclear"))))
            .put("sentiment_basis", nullableString)
            .put("evidence_level", JSONObject().put("type", "string"))
            .put("relevant_instruments", stringArr)
            .put("market_implications", stringArr)
            .put("uncertainties", stringArr)
            .put("conflicts", stringArr)
            .put("source_ids", stringArr)
        val required = JSONArray(
            listOf(
                "summary", "detailed_summary", "facts", "sentiment", "sentiment_basis",
                "evidence_level", "relevant_instruments", "market_implications",
                "uncertainties", "conflicts", "source_ids"
            )
        )
        return JSONObject()
            .put("type", "object")
            .put("properties", properties)
            .put("required", required)
            .put("additionalProperties", false)
    }

    fun normalizeOpenAiMessages(
        systemPrompt: String,
        messages: List<Pair<String, String>>,
        forceJsonReminder: Boolean = false
    ): JSONArray {
        val arr = JSONArray()
        val sys = buildString {
            append(systemPrompt.trim())
            if (forceJsonReminder) {
                if (isNotEmpty()) append("\n\n")
                append("Respond strictly with a single valid JSON object matching the requested schema.")
            }
        }
        if (sys.isNotEmpty()) {
            arr.put(JSONObject().put("role", "system").put("content", sys))
        }
        for ((rawRole, rawText) in messages) {
            val txt = rawText.trim()
            if (txt.isEmpty()) continue
            val role = when (rawRole.lowercase(Locale.US)) {
                "assistant", "model" -> "assistant"
                "system" -> "system"
                else -> "user"
            }
            arr.put(JSONObject().put("role", role).put("content", txt))
        }
        return arr
    }

    /**
     * Task-aware reasoning effort selection with automatic TPM & latency step-down (high → medium → low):
     * - PING: low (GPT-OSS) / none (Qwen), max 64 tokens
     * - ORDINARY (Assistant chat, chart overview): target medium, max 2,200 tokens, input <= 2,800
     * - COMPLEX (Story analysis, calendar event explain): target high, max 3,200 tokens, input <= 2,500
     */
    fun selectReasoningEffortAndBudget(
        modelId: String,
        complexity: AiTaskComplexity,
        limits: GroqRateLimits,
        estimatedInputTokens: Int,
        remainingTpmTokens: Long,
        remainingBudgetMs: Long = Long.MAX_VALUE
    ): GroqEffortDecision {
        val norm = AiGatewayModels.normalizeModelId(modelId)
        if (complexity == AiTaskComplexity.PING) {
            val effort = if (norm == AiGatewayModels.GROQ_QWEN_3_8_27B_ID) "none" else "low"
            return GroqEffortDecision(effort, 64, 500)
        }
        var effort = when (complexity) {
            AiTaskComplexity.COMPLEX -> "high"
            AiTaskComplexity.ORDINARY -> "medium"
            AiTaskComplexity.PING -> "low"
        }
        var maxOut = if (effort == "high") 3_200 else 2_200
        var inputBudget = if (effort == "high") 2_500 else 2_800
        inputBudget = minOf(inputBudget.toLong(), (limits.tpm - 1_200L).coerceAtLeast(800L)).toInt()

        val estIn = estimatedInputTokens.coerceAtLeast(1).toLong()
        if (effort == "high") {
            val tightTpm = remainingTpmTokens < (estIn + maxOut) || remainingTpmTokens < 4_500L || (estIn + maxOut) > limits.tpm
            val tightTime = remainingBudgetMs < 18_000L
            if (tightTpm || tightTime) {
                effort = "medium"
                maxOut = 2_200
            }
        }
        if (effort == "medium") {
            val tightTpm = remainingTpmTokens < (estIn + maxOut) || remainingTpmTokens < 3_000L || (estIn + maxOut) > limits.tpm
            val tightTime = remainingBudgetMs < 12_000L
            if (tightTpm || tightTime) {
                effort = "low"
                maxOut = 1_400
            }
        }
        val safeMaxOut = maxOut.coerceAtMost((limits.tpm - estIn).coerceAtLeast(512L).toInt()).coerceIn(256, 3_200)
        return GroqEffortDecision(effort, safeMaxOut, inputBudget)
    }

    fun buildChatPayload(
        modelId: String,
        systemPrompt: String,
        messages: List<Pair<String, String>>,
        maxCompletionTokens: Int = 1800,
        temperature: Double = 0.2,
        structuredMode: GroqStructuredMode = GroqStructuredMode.NONE,
        isAssistantChat: Boolean = false,
        reasoningEffortOverride: String? = null
    ): JSONObject {
        val norm = AiGatewayModels.normalizeModelId(modelId)
        val reasoningEffort = reasoningEffortOverride?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
            ?: when (norm) {
                AiGatewayModels.GROQ_GPT_OSS_120B_ID -> "medium"
                AiGatewayModels.GROQ_QWEN_3_8_27B_ID -> if (isAssistantChat) "medium" else "none"
                else -> "low"
            }
        return JSONObject().apply {
            put("model", norm)
            put("messages", normalizeOpenAiMessages(systemPrompt, messages, forceJsonReminder = structuredMode == GroqStructuredMode.JSON_OBJECT))
            put("max_completion_tokens", maxCompletionTokens.coerceIn(64, 4096))
            put("temperature", temperature.coerceIn(0.0, 1.0))
            put("reasoning_effort", reasoningEffort)
            // Always use "parsed" (never "raw") when reasoning is enabled to prevent HTTP 400 with JSON outputs.
            if (reasoningEffort != "none") {
                put("reasoning_format", "parsed")
            }
            when (structuredMode) {
                GroqStructuredMode.JSON_SCHEMA -> {
                    if (norm == AiGatewayModels.GROQ_GPT_OSS_120B_ID) {
                        put("response_format", JSONObject()
                            .put("type", "json_schema")
                            .put("json_schema", JSONObject()
                                .put("name", "dcc_ai_analysis")
                                .put("strict", true)
                                .put("schema", buildAnalysisJsonSchema())
                            )
                        )
                    } else {
                        // Qwen 3.8 27B does not support strict constrained json_schema decoding on Groq.
                        put("response_format", JSONObject().put("type", "json_object"))
                    }
                }
                GroqStructuredMode.JSON_OBJECT -> {
                    put("response_format", JSONObject().put("type", "json_object"))
                }
                GroqStructuredMode.NONE -> {}
            }
        }
    }

    /**
     * Parses Groq duration strings like "2m59.56s", "7.66s", "120ms", "1h2m3s", or plain seconds.
     */
    fun parseDurationMs(raw: String?): Long? {
        val s = raw?.trim()?.lowercase(Locale.US).orEmpty()
        if (s.isEmpty()) return null
        s.toDoubleOrNull()?.let { sec ->
            if (sec <= 0.0) return null
            return (sec * 1000.0).toLong().coerceIn(500L, 21_600_000L)
        }
        var totalMs = 0.0
        var matched = false
        for (m in DURATION_PART_REGEX.findAll(s)) {
            matched = true
            val v = m.groupValues[1].toDoubleOrNull() ?: continue
            totalMs += when (m.groupValues[2]) {
                "ms" -> v
                "s" -> v * 1000.0
                "m" -> v * 60_000.0
                "h" -> v * 3_600_000.0
                else -> 0.0
            }
        }
        if (!matched || totalMs <= 0.0) return null
        return totalMs.toLong().coerceIn(500L, 21_600_000L)
    }

    fun extractHeaderSnapshot(modelId: String, headers: Headers, nowMs: Long = System.currentTimeMillis()): GroqHeaderSnapshot? {
        val remReq = headers["x-ratelimit-remaining-requests"]?.trim()?.toIntOrNull()
        val limReq = headers["x-ratelimit-limit-requests"]?.trim()?.toIntOrNull()
        val rstReqMs = parseDurationMs(headers["x-ratelimit-reset-requests"])?.let { nowMs + it }
        val remTok = headers["x-ratelimit-remaining-tokens"]?.trim()?.toLongOrNull()
        val limTok = headers["x-ratelimit-limit-tokens"]?.trim()?.toLongOrNull()
        val rstTokMs = parseDurationMs(headers["x-ratelimit-reset-tokens"])?.let { nowMs + it }
        if (remReq == null && limReq == null && remTok == null && limTok == null) return null
        return GroqHeaderSnapshot(
            modelId = AiGatewayModels.normalizeModelId(modelId),
            remainingRequests = remReq,
            limitRequests = limReq,
            resetRequestsAtMs = rstReqMs,
            remainingTokens = remTok,
            limitTokens = limTok,
            resetTokensAtMs = rstTokMs,
            capturedAtMs = nowMs
        )
    }

    fun parseRetryAfterOrResetMs(headers: Headers): Long? {
        MarketTextUtils.parseRetryAfterMs(headers["Retry-After"])?.let { return it }
        val rstTok = parseDurationMs(headers["x-ratelimit-reset-tokens"])
        val rstReq = parseDurationMs(headers["x-ratelimit-reset-requests"])
        return listOfNotNull(rstTok, rstReq).maxOrNull()
    }

    fun isSchemaRejection(httpCode: Int, rawBody: String): Boolean {
        if (httpCode != 400 && httpCode != 422) return false
        val lower = rawBody.lowercase(Locale.US)
        return lower.contains("json_schema") ||
            lower.contains("response_format") ||
            lower.contains("structured") ||
            lower.contains("schema") ||
            lower.contains("reasoning_format")
    }

    fun extractGroqErrorMessage(rawBody: String): String? {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return null
        return try {
            val errObj = JSONObject(trimmed).optJSONObject("error") ?: return null
            val msg = errObj.optString("message", "").trim()
            if (msg.isEmpty()) null else MarketTextUtils.sanitizeText(msg).take(220)
        } catch (_: Exception) {
            null
        }
    }

    fun stripThinkTags(raw: String): String =
        raw.replace(THINK_TAG_REGEX, "").trim()

    fun parseChatResponse(rawBody: String, requestedModelId: String): GroqParseResult {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) {
            return GroqParseResult.Err(ProviderErrorKind.EMPTY_RESPONSE, "Groq returned an empty response body.")
        }
        val root = try {
            JSONObject(trimmed)
        } catch (_: Exception) {
            return GroqParseResult.Err(ProviderErrorKind.PARSE_ERROR, "Groq returned invalid JSON instead of a readable response.")
        }
        val errObj = root.optJSONObject("error")
        if (errObj != null) {
            val msg = MarketTextUtils.sanitizeText(errObj.optString("message", "")).take(200)
                .ifBlank { "Groq returned an error." }
            val lower = msg.lowercase(Locale.US)
            val kind = when {
                lower.contains("api key") || lower.contains("auth") || lower.contains("invalid_api_key") -> ProviderErrorKind.INVALID_KEY
                lower.contains("rate") || lower.contains("limit") -> ProviderErrorKind.RATE_LIMITED_429
                lower.contains("model") && lower.contains("not found") -> ProviderErrorKind.MODEL_UNAVAILABLE
                lower.contains("too large") || lower.contains("context") -> ProviderErrorKind.CONTEXT_TOO_LARGE
                else -> ProviderErrorKind.NETWORK_ERROR
            }
            return GroqParseResult.Err(kind, "Groq error: $msg")
        }

        val model = root.optString("model", "").trim().ifBlank { requestedModelId }
        val usage = root.optJSONObject("usage")
        val promptTok = usage?.optInt("prompt_tokens", -1)?.takeIf { it >= 0 }
        val compTok = usage?.optInt("completion_tokens", -1)?.takeIf { it >= 0 }
        val totTok = usage?.optInt("total_tokens", -1)?.takeIf { it >= 0 }

        val choices = root.optJSONArray("choices")
            ?: return GroqParseResult.Err(ProviderErrorKind.EMPTY_RESPONSE, "Groq response contained no choices.")
        if (choices.length() == 0) {
            return GroqParseResult.Err(ProviderErrorKind.EMPTY_RESPONSE, "Groq returned zero choices.")
        }
        val first = choices.optJSONObject(0)
            ?: return GroqParseResult.Err(ProviderErrorKind.PARSE_ERROR, "Groq returned a malformed choice entry.")
        val finishReason = if (first.has("finish_reason") && !first.isNull("finish_reason")) {
            first.optString("finish_reason", "").trim().takeIf { it.isNotEmpty() }
        } else null
        val msgObj = first.optJSONObject("message")
        val rawContent = if (msgObj != null && msgObj.has("content") && !msgObj.isNull("content")) {
            msgObj.optString("content", "")
        } else ""
        val cleanText = stripThinkTags(rawContent)
        if (cleanText.isEmpty()) {
            return if (finishReason.equals("length", ignoreCase = true)) {
                GroqParseResult.Err(ProviderErrorKind.OUTPUT_TRUNCATED, "Groq reached the output token limit before producing readable text.")
            } else {
                GroqParseResult.Err(ProviderErrorKind.EMPTY_RESPONSE, "Groq returned an empty reply.")
            }
        }
        return GroqParseResult.Ok(
            GroqCompletion(
                text = cleanText,
                modelId = AiGatewayModels.normalizeModelId(model),
                finishReason = finishReason,
                promptTokens = promptTok,
                completionTokens = compTok,
                totalTokens = totTok
            )
        )
    }

    fun describeNetworkException(e: Exception, modelId: String, elapsedMs: Long = 0L): String {
        val label = AiGatewayModels.displayNameFor(modelId)
        val secs = if (elapsedMs > 0L) String.format(Locale.US, " after %.1fs", elapsedMs / 1000.0) else ""
        return when (e) {
            is SocketTimeoutException -> "Timed out waiting for Groq ($label$secs)."
            is UnknownHostException -> "No internet connection or DNS error contacting Groq API."
            is SSLException -> "TLS/SSL error contacting Groq API (${e.javaClass.simpleName}$secs)."
            is IOException -> "Connection interrupted contacting Groq API (${e.javaClass.simpleName}$secs)."
            else -> "Unexpected error contacting Groq API (${e.javaClass.simpleName}$secs)."
        }
    }
}

/**
 * Groq OpenAI-compatible client sharing ONE priority-ordered key pool (`ProviderKeyType.GROQ`)
 * across both `openai/gpt-oss-120b` and `qwen/qwen3.8-27b`.
 */
class GroqApiService(
    private val keyStore: SecureKeyStore,
    private val quotaManager: QuotaManager,
    private val httpClient: OkHttpClient = AiNetworkHelper.groqClient
) {
    suspend fun chatCompletion(
        modelId: String,
        systemPrompt: String,
        messages: List<Pair<String, String>>,
        maxCompletionTokens: Int = 1800,
        temperature: Double = 0.2,
        structuredMode: GroqStructuredMode = GroqStructuredMode.NONE,
        isAssistantChat: Boolean = false,
        taskComplexity: AiTaskComplexity = AiTaskComplexity.ORDINARY,
        remainingBudgetMs: Long = Long.MAX_VALUE,
        explicitApiKey: String? = null,
        clientOverride: OkHttpClient? = null
    ): AiNewsResult<GroqCompletion> = withContext(Dispatchers.IO) {
        val normModel = AiGatewayModels.normalizeModelId(modelId)
        val policyErr = GroqPolicy.validateRequest(GroqPolicy.CHAT_COMPLETIONS_URL, normModel)
        if (policyErr != null) {
            return@withContext AiNewsResult.Failure(ProviderErrorKind.BLOCKED_POLICY, policyErr)
        }

        val apiKey: String
        if (!explicitApiKey.isNullOrBlank()) {
            apiKey = explicitApiKey.trim()
        } else {
            val keys = keyStore.getKeyList(ProviderKeyType.GROQ)
            if (keys.isEmpty()) {
                return@withContext AiNewsResult.Failure(
                    ProviderErrorKind.MISSING_KEY,
                    "Groq API key is not configured. Add it in AI Settings."
                )
            }
            when (val keyRes = quotaManager.selectNextEligibleGatewayKey(GatewayProvider.GROQ, keys)) {
                is PoolKeyReservation.Denied -> {
                    return@withContext AiNewsResult.Failure(keyRes.kind, keyRes.message, retryAfterMs = keyRes.retryAfterMs)
                }
                is PoolKeyReservation.Allowed -> apiKey = keyRes.apiKey
            }
        }

        val limits = quotaManager.getGroqLimits(normModel)
        val nowMs = System.currentTimeMillis()
        val usage = quotaManager.getModelUsage(normModel)
        val localRemTpm = (limits.tpm - usage.tpmUsedLast60s).coerceAtLeast(0L)
        val snap = quotaManager.getGroqHeaderSnapshot(normModel)
        val headerRemTpm = if (snap != null && (snap.resetTokensAtMs ?: 0L) > nowMs) snap.remainingTokens else null
        val effectiveRemTpm = if (headerRemTpm != null) minOf(localRemTpm, headerRemTpm) else localRemTpm

        val initialInputBudget = when (taskComplexity) {
            AiTaskComplexity.PING -> 500
            AiTaskComplexity.COMPLEX -> minOf(2_500L, (limits.tpm - 1_200L).coerceAtLeast(800L)).toInt()
            AiTaskComplexity.ORDINARY -> minOf(2_800L, (limits.tpm - 1_200L).coerceAtLeast(800L)).toInt()
        }
        val compacted = AiPromptCompactor.compactForGroq(systemPrompt, messages, initialInputBudget)
        val estInputTokens = AiGatewayModels.estimateTokens(systemPrompt) +
            compacted.sumOf { AiGatewayModels.estimateTokens(it.second) }

        val decision = GroqPolicy.selectReasoningEffortAndBudget(
            modelId = normModel,
            complexity = taskComplexity,
            limits = limits,
            estimatedInputTokens = estInputTokens,
            remainingTpmTokens = effectiveRemTpm,
            remainingBudgetMs = remainingBudgetMs
        )
        val effectiveMaxOut = if (taskComplexity == AiTaskComplexity.PING) {
            maxCompletionTokens.coerceAtMost(64)
        } else {
            minOf(maxCompletionTokens, decision.maxCompletionTokens).coerceAtLeast(256)
        }

        val (res, reservationId) = quotaManager.checkAndReserveGroqCallTracked(
            modelId = normModel,
            estimatedInputTokens = estInputTokens,
            estimatedOutputTokens = effectiveMaxOut,
            skipModelCooldown = (taskComplexity == AiTaskComplexity.PING && !explicitApiKey.isNullOrBlank())
        )
        if (res is QuotaReservation.Denied) {
            return@withContext AiNewsResult.Failure(res.kind, res.message, retryAfterMs = res.retryAfterMs)
        }

        val activeClient = clientOverride ?: httpClient
        var attemptMode = if (structuredMode == GroqStructuredMode.JSON_SCHEMA && normModel != AiGatewayModels.GROQ_GPT_OSS_120B_ID) {
            GroqStructuredMode.JSON_OBJECT
        } else {
            structuredMode
        }
        var retriedSchema = false
        for (attempt in 0..1) {
            val payload = GroqPolicy.buildChatPayload(
                modelId = normModel,
                systemPrompt = systemPrompt,
                messages = compacted,
                maxCompletionTokens = effectiveMaxOut,
                temperature = temperature,
                structuredMode = attemptMode,
                isAssistantChat = isAssistantChat,
                reasoningEffortOverride = decision.reasoningEffort
            )
            val req = Request.Builder()
                .url(GroqPolicy.CHAT_COMPLETIONS_URL)
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .addHeader("Authorization", "Bearer $apiKey")
                .addHeader("Content-Type", "application/json")
                .addHeader("Accept", "application/json")
                .build()

            val startedMs = System.currentTimeMillis()
            val outcome = try {
                activeClient.awaitExecute(req).use { resp ->
                    val elapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
                    val code = resp.code
                    val respBody = resp.body?.string().orEmpty()
                    GroqPolicy.extractHeaderSnapshot(normModel, resp.headers, System.currentTimeMillis())?.let {
                        quotaManager.saveGroqHeaderSnapshot(it)
                    }
                    when {
                        code in 200..299 -> {
                            when (val parsed = GroqPolicy.parseChatResponse(respBody, normModel)) {
                                is GroqParseResult.Ok -> {
                                    quotaManager.recordGatewayKeySuccess(GatewayProvider.GROQ, apiKey)
                                    val c = parsed.completion.copy(elapsedMs = elapsedMs, reservationId = reservationId)
                                    AiNewsResult.Success(c, modelId = c.modelId)
                                }
                                is GroqParseResult.Err -> {
                                    AiNewsResult.Failure(parsed.kind, parsed.message, httpCode = code)
                                }
                            }
                        }
                        code == 401 || code == 403 -> {
                            val detail = GroqPolicy.extractGroqErrorMessage(respBody)
                            val lower = respBody.lowercase(Locale.US)
                            val isAuthErr = code == 401 || lower.contains("invalid_api_key") ||
                                lower.contains("api key") || lower.contains("unauthorized") || lower.contains("authentication")
                            val kind = if (isAuthErr) ProviderErrorKind.INVALID_KEY else ProviderErrorKind.ENDPOINT_UNAVAILABLE
                            val msg = if (detail != null) "Groq authentication failed (HTTP $code): $detail"
                            else "Groq denied access (HTTP $code). Check your shared Groq API key."
                            if (isAuthErr) {
                                quotaManager.recordGatewayKeyError(GatewayProvider.GROQ, apiKey, ProviderErrorKind.INVALID_KEY, msg)
                            }
                            AiNewsResult.Failure(kind, msg, httpCode = code)
                        }
                        code == 402 -> {
                            val msg = "Groq returned HTTP 402 (payment required). Stopped immediately — no paid fallback attempted."
                            quotaManager.recordGatewayKeyError(GatewayProvider.GROQ, apiKey, ProviderErrorKind.PAYMENT_REQUIRED_402, msg)
                            AiNewsResult.Failure(ProviderErrorKind.PAYMENT_REQUIRED_402, msg, httpCode = 402)
                        }
                        code == 429 -> {
                            val retryMs = GroqPolicy.parseRetryAfterOrResetMs(resp.headers)
                            val detail = GroqPolicy.extractGroqErrorMessage(respBody)
                            val msg = if (detail != null) "Groq rate limit on ${AiGatewayModels.displayNameFor(normModel)} (HTTP 429): $detail"
                            else "Groq rate limit reached on ${AiGatewayModels.displayNameFor(normModel)} (HTTP 429)."
                            if (keyStore.getKeyList(ProviderKeyType.GROQ).size > 1) {
                                quotaManager.recordGatewayKeyError(GatewayProvider.GROQ, apiKey, ProviderErrorKind.RATE_LIMITED_429, msg, retryMs)
                            }
                            AiNewsResult.Failure(ProviderErrorKind.RATE_LIMITED_429, msg, httpCode = 429, retryAfterMs = retryMs)
                        }
                        code == 400 || code == 422 -> {
                            if (!retriedSchema && attemptMode == GroqStructuredMode.JSON_SCHEMA && GroqPolicy.isSchemaRejection(code, respBody)) {
                                retriedSchema = true
                                attemptMode = GroqStructuredMode.JSON_OBJECT
                                null // Retry once with json_object
                            } else {
                                val detail = GroqPolicy.extractGroqErrorMessage(respBody)
                                val msg = if (detail != null) "Groq rejected request (HTTP $code): $detail"
                                else "Groq rejected request format (HTTP $code)."
                                AiNewsResult.Failure(ProviderErrorKind.PARSE_ERROR, msg, httpCode = code)
                            }
                        }
                        code == 404 -> {
                            val detail = GroqPolicy.extractGroqErrorMessage(respBody)
                            val msg = if (detail != null) "Groq model unavailable (HTTP 404): $detail"
                            else "Groq model '$normModel' is unavailable on your account (HTTP 404)."
                            AiNewsResult.Failure(ProviderErrorKind.MODEL_UNAVAILABLE, msg, httpCode = 404)
                        }
                        code == 413 -> {
                            val detail = GroqPolicy.extractGroqErrorMessage(respBody)
                            val msg = if (detail != null) "Prompt exceeded Groq's token limit (HTTP 413): $detail"
                            else "Prompt exceeded Groq's request token limit (HTTP 413)."
                            AiNewsResult.Failure(
                                ProviderErrorKind.CONTEXT_TOO_LARGE,
                                msg,
                                httpCode = 413
                            )
                        }
                        else -> {
                            val detail = GroqPolicy.extractGroqErrorMessage(respBody)
                            val msg = if (detail != null) "Groq server error (HTTP $code): $detail"
                            else "Groq server error (HTTP $code)."
                            AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, msg, httpCode = code)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                val elapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
                AiNewsResult.Failure(
                    ProviderErrorKind.NETWORK_ERROR,
                    GroqPolicy.describeNetworkException(e, normModel, elapsedMs)
                )
            }
            if (outcome != null) return@withContext outcome
        }
        return@withContext AiNewsResult.Failure(
            ProviderErrorKind.PARSE_ERROR,
            "Groq schema retry failed without producing a response."
        )
    }

    /**
     * Zero-token model availability probe via GET /openai/v1/models.
     * Verifies authentication and checks which of the two configured Groq models are active.
     */
    suspend fun checkModelsAvailability(explicitApiKey: String? = null): AiNewsResult<GroqModelsCheckResult> =
        withContext(Dispatchers.IO) {
            val apiKey = explicitApiKey?.trim()?.takeIf { it.isNotEmpty() }
                ?: keyStore.getKeyList(ProviderKeyType.GROQ).firstOrNull()
                ?: return@withContext AiNewsResult.Failure(
                    ProviderErrorKind.MISSING_KEY,
                    "Groq API key is not configured. Add it in AI Settings."
                )
            val req = Request.Builder()
                .url(GroqPolicy.MODELS_URL)
                .get()
                .addHeader("Authorization", "Bearer $apiKey")
                .addHeader("Accept", "application/json")
                .build()
            val startedMs = System.currentTimeMillis()
            try {
                httpClient.awaitExecute(req).use { resp ->
                    val elapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
                    val code = resp.code
                    val body = resp.body?.string().orEmpty()
                    when {
                        code in 200..299 -> {
                            val data = try {
                                JSONObject(body).optJSONArray("data")
                            } catch (_: Exception) { null }
                            val found = LinkedHashSet<String>()
                            var total = 0
                            if (data != null) {
                                total = data.length()
                                for (i in 0 until data.length()) {
                                    val id = data.optJSONObject(i)?.optString("id", "").orEmpty()
                                    val norm = AiGatewayModels.normalizeModelId(id)
                                    if (AiGatewayModels.isGroqModel(norm)) found.add(norm)
                                }
                            }
                            quotaManager.recordGatewayKeySuccess(GatewayProvider.GROQ, apiKey)
                            AiNewsResult.Success(GroqModelsCheckResult(found, total, elapsedMs))
                        }
                        code == 401 || code == 403 -> {
                            val detail = GroqPolicy.extractGroqErrorMessage(body)
                            val msg = if (detail != null) "Groq authentication failed (HTTP $code): $detail"
                            else "Groq authentication failed (HTTP $code)."
                            quotaManager.recordGatewayKeyError(GatewayProvider.GROQ, apiKey, ProviderErrorKind.INVALID_KEY, msg)
                            AiNewsResult.Failure(ProviderErrorKind.INVALID_KEY, msg, httpCode = code)
                        }
                        code == 402 -> {
                            val msg = "Groq returned HTTP 402 (payment required). Stopped immediately."
                            quotaManager.recordGatewayKeyError(GatewayProvider.GROQ, apiKey, ProviderErrorKind.PAYMENT_REQUIRED_402, msg)
                            AiNewsResult.Failure(ProviderErrorKind.PAYMENT_REQUIRED_402, msg, httpCode = 402)
                        }
                        else -> {
                            val detail = GroqPolicy.extractGroqErrorMessage(body)
                            AiNewsResult.Failure(
                                if (code == 429) ProviderErrorKind.RATE_LIMITED_429 else ProviderErrorKind.NETWORK_ERROR,
                                detail?.let { "Groq models check failed (HTTP $code): $it" } ?: "Groq models check failed (HTTP $code).",
                                httpCode = code
                            )
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                AiNewsResult.Failure(
                    ProviderErrorKind.NETWORK_ERROR,
                    GroqPolicy.describeNetworkException(e, AiGatewayModels.GROQ_GPT_OSS_120B_ID)
                )
            }
        }

    suspend fun testCompletion(
        modelId: String = AiGatewayModels.GROQ_GPT_OSS_120B_ID,
        explicitApiKey: String? = null
    ): AiNewsResult<GroqCompletion> = chatCompletion(
        modelId = modelId,
        systemPrompt = "You are a connectivity check. Reply strictly with: OK",
        messages = listOf("user" to "Respond with OK."),
        maxCompletionTokens = 64,
        temperature = 0.0,
        structuredMode = GroqStructuredMode.NONE,
        isAssistantChat = false,
        taskComplexity = AiTaskComplexity.PING,
        explicitApiKey = explicitApiKey
    )

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
