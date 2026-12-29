package com.oanda.litechart.ainews

import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

data class AiGatewayCompletion(
    val text: String,
    val provider: GatewayProvider,
    val modelId: String,
    val requestedSelection: GatewaySelectionMode,
    val fallbackUsed: Boolean,
    val fallbackNotice: String?,
    val fallbackFromModel: String?,
    val finishReason: String? = null,
    val promptTokens: Int? = null,
    val outputTokens: Int? = null,
    val totalTokens: Int? = null,
    val thoughtTokens: Int? = null,
    val elapsedMs: Long = 0L
)

data class AiGatewayRequest(
    val requestKey: String,
    val systemPrompt: String,
    val messages: List<Pair<String, String>>,
    val maxOutputTokens: Int = 2400,
    val temperature: Double = 0.2,
    val thinkingMode: GeminiThinkingMode = GeminiThinkingMode.LOW,
    val requireStructuredJson: Boolean = false,
    val isAssistantChat: Boolean = false,
    val geminiProjectAvailableIds: Set<String> = emptySet(),
    val activeGeminiModelId: String = AiGatewayModels.GEMINI_DEFAULT_ID,
    val taskComplexity: AiTaskComplexity = AiTaskComplexity.ORDINARY
)

/**
 * Unified three-model Smart AI Gateway:
 *   1. GPT-OSS 120B (Groq)
 *   2. Qwen 3.8 27B (Groq)
 *   3. Gemini 3.5 Flash-Lite (Google AI Studio)
 *
 * Handles:
 * - Auto mode priority order & manual selection with optional fallback
 * - Multi-key priority pool failover (comma-separated keys) inside each provider
 * - Shared Groq auth circuit-breaker: if all Groq keys fail 401/403, Qwen is skipped automatically
 * - Immediate hard stop on HTTP 402 (never rotates keys or falls back to paid paths)
 * - Tighter per-attempt timeouts during fallback chains + total wall-clock budget
 * - Controlled single retry on malformed structured JSON response
 * - Concurrent duplicate request protection & cancellation safety
 * - Independent per-model usage tracking (never reset by API-key changes)
 */
class AiGateway(
    private val keyStore: SecureKeyStore,
    private val quotaManager: QuotaManager,
    private val geminiApi: GeminiApiService,
    private val groqApi: GroqApiService,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val useTimeoutOverrides: Boolean = true
) {
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    fun buildAttemptPlan(
        selection: GatewaySelectionMode,
        autoFallbackEnabled: Boolean,
        activeGeminiModelId: String = AiGatewayModels.GEMINI_DEFAULT_ID
    ): List<Pair<GatewayProvider, String>> {
        val geminiId = activeGeminiModelId.trim()
            .takeIf { it.isNotEmpty() && !it.equals("None selected", ignoreCase = true) }
            ?.let { GeminiModelEligibility.normalizeModelId(it) }
            ?.takeIf { GeminiModelEligibility.isVerifiedFreeModelId(it) }
            ?: AiGatewayModels.GEMINI_DEFAULT_ID
        val fullOrder = listOf(
            GatewayProvider.GROQ to AiGatewayModels.GROQ_GPT_OSS_120B_ID,
            GatewayProvider.GROQ to AiGatewayModels.GROQ_QWEN_3_8_27B_ID,
            GatewayProvider.GEMINI to geminiId
        )
        val primary = when (selection) {
            GatewaySelectionMode.AUTO -> return fullOrder
            GatewaySelectionMode.GEMINI -> GatewayProvider.GEMINI to geminiId
            GatewaySelectionMode.GPT_OSS_120B -> GatewayProvider.GROQ to AiGatewayModels.GROQ_GPT_OSS_120B_ID
            GatewaySelectionMode.QWEN_3_8_27B -> GatewayProvider.GROQ to AiGatewayModels.GROQ_QWEN_3_8_27B_ID
        }
        if (!autoFallbackEnabled) return listOf(primary)
        return listOf(primary) + fullOrder.filterNot { it.second == primary.second }
    }

    suspend fun execute(
        request: AiGatewayRequest,
        selection: GatewaySelectionMode,
        autoFallbackEnabled: Boolean
    ): AiNewsResult<AiGatewayCompletion> {
        if (!inFlight.add(request.requestKey)) {
            return AiNewsResult.Failure(
                ProviderErrorKind.REQUEST_IN_FLIGHT,
                "An identical AI request is already in progress. Please wait."
            )
        }
        try {
            val plan = buildAttemptPlan(selection, autoFallbackEnabled, request.activeGeminiModelId)
            val isChain = plan.size > 1
            val deadlineMs = clockMs() + if (isChain) TOTAL_CHAIN_BUDGET_MS else SINGLE_CALL_BUDGET_MS
            val failures = ArrayList<String>()
            var firstFailedModelId: String? = null
            var firstFailedReasonTag: String? = null
            var lastFailure: AiNewsResult.Failure? = null
            var groqAuthFailedThisCall = false

            for ((provider, modelId) in plan) {
                val remainingBudgetMs = deadlineMs - clockMs()
                if (isChain && remainingBudgetMs < MIN_ATTEMPT_BUDGET_MS && lastFailure != null) {
                    failures.add("${AiGatewayModels.displayNameFor(modelId)}: skipped (request deadline reached)")
                    break
                }
                if (provider == GatewayProvider.GROQ && groqAuthFailedThisCall) {
                    failures.add("${AiGatewayModels.displayNameFor(modelId)}: skipped (Groq auth failed)")
                    continue
                }

                // Multi-key failover check for the provider pool
                val keyType = if (provider == GatewayProvider.GEMINI) ProviderKeyType.GEMINI else ProviderKeyType.GROQ
                val keys = keyStore.getKeyList(keyType)
                if (keys.isEmpty()) {
                    val msg = "${provider.displayName} API key not configured"
                    failures.add("${AiGatewayModels.displayNameFor(modelId)}: $msg")
                    if (firstFailedModelId == null) {
                        firstFailedModelId = modelId
                        firstFailedReasonTag = "no key"
                    }
                    lastFailure = AiNewsResult.Failure(ProviderErrorKind.MISSING_KEY, msg)
                    continue
                }

                val remainingSec = (remainingBudgetMs / 1000L).coerceAtLeast(5L)
                val clientOverride = if (useTimeoutOverrides) {
                    buildClientOverride(provider, isChain, remainingSec)
                } else null

                val res = executeModelWithKeyPool(
                    provider = provider,
                    modelId = modelId,
                    keys = keys,
                    request = request,
                    clientOverride = clientOverride,
                    remainingBudgetMs = remainingBudgetMs
                )

                when (res) {
                    is AiNewsResult.Success -> {
                        val completion = res.data
                        val fallbackUsed = firstFailedModelId != null && firstFailedModelId != completion.modelId
                        val notice = if (fallbackUsed) {
                            AiGatewayModels.formatFallbackNotice(firstFailedModelId!!, completion.modelId, firstFailedReasonTag)
                        } else null
                        return AiNewsResult.Success(
                            data = completion.copy(
                                requestedSelection = selection,
                                fallbackUsed = fallbackUsed,
                                fallbackNotice = notice,
                                fallbackFromModel = if (fallbackUsed) firstFailedModelId else null
                            ),
                            fromCache = false,
                            modelId = completion.modelId
                        )
                    }
                    is AiNewsResult.Failure -> {
                        lastFailure = res
                        failures.add("${AiGatewayModels.displayNameFor(modelId)}: ${res.message}")
                        if (firstFailedModelId == null) {
                            firstFailedModelId = modelId
                            firstFailedReasonTag = AiGatewayModels.formatShortFailureTag(res.kind, res.httpCode, res.message)
                        }

                        // HTTP 402: HARD STOP immediately across ALL models and keys.
                        if (res.kind == ProviderErrorKind.PAYMENT_REQUIRED_402) {
                            return res
                        }

                        // HTTP 400/422 bad request (non-recoverable): stop only if manual mode with fallback OFF.
                        if ((res.httpCode == 400 || res.httpCode == 422) &&
                            selection != GatewaySelectionMode.AUTO &&
                            !autoFallbackEnabled
                        ) {
                            return res
                        }

                        // Shared Groq auth circuit-breaker: do NOT attempt Qwen with the same invalid Groq key pool.
                        if (provider == GatewayProvider.GROQ && res.kind == ProviderErrorKind.INVALID_KEY) {
                            groqAuthFailedThisCall = true
                        }

                        if (!isEligibleForModelFallback(res)) {
                            return res
                        }
                    }
                }
            }

            return if (plan.size == 1 && lastFailure != null) {
                lastFailure
            } else {
                val summary = if (failures.isNotEmpty()) {
                    "All configured AI models failed:\n• " + failures.distinct().joinToString("\n• ")
                } else {
                    "No AI models are available. Check your API keys in AI Settings."
                }
                AiNewsResult.Failure(
                    kind = lastFailure?.kind ?: ProviderErrorKind.UNKNOWN,
                    message = summary,
                    httpCode = lastFailure?.httpCode,
                    retryAfterMs = lastFailure?.retryAfterMs
                )
            }
        } finally {
            inFlight.remove(request.requestKey)
        }
    }

    private suspend fun executeModelWithKeyPool(
        provider: GatewayProvider,
        modelId: String,
        keys: List<String>,
        request: AiGatewayRequest,
        clientOverride: OkHttpClient?,
        remainingBudgetMs: Long
    ): AiNewsResult<AiGatewayCompletion> {
        val triedFps = HashSet<String>()
        var lastFailure: AiNewsResult.Failure? = null

        while (true) {
            val keyRes = quotaManager.selectNextEligibleGatewayKey(provider, keys, triedFps)
            val allowedKey = when (keyRes) {
                is PoolKeyReservation.Denied -> {
                    return lastFailure ?: AiNewsResult.Failure(keyRes.kind, keyRes.message, retryAfterMs = keyRes.retryAfterMs)
                }
                is PoolKeyReservation.Allowed -> keyRes
            }
            triedFps.add(allowedKey.fingerprint)

            val hasAnotherUntriedKey = keys.size > triedFps.size && triedFps.size < MAX_KEYS_PER_PROVIDER
            val singleRes = invokeSingleModel(
                provider = provider,
                modelId = modelId,
                apiKey = allowedKey.apiKey,
                request = request,
                clientOverride = clientOverride,
                hasBackupKey = hasAnotherUntriedKey,
                remainingBudgetMs = remainingBudgetMs
            )
            when (singleRes) {
                is AiNewsResult.Success -> return singleRes
                is AiNewsResult.Failure -> {
                    lastFailure = singleRes
                    // HTTP 402 ALWAYS stops immediately (never rotate keys!).
                    if (singleRes.kind == ProviderErrorKind.PAYMENT_REQUIRED_402) {
                        return singleRes
                    }
                    // Allow rotating to the next configured key in the same provider pool on auth fail or 429.
                    val canTryNextKey = (singleRes.kind == ProviderErrorKind.INVALID_KEY ||
                        singleRes.kind == ProviderErrorKind.RATE_LIMITED_429) &&
                        hasAnotherUntriedKey
                    if (canTryNextKey) continue
                    return singleRes
                }
            }
        }
    }

    private suspend fun invokeSingleModel(
        provider: GatewayProvider,
        modelId: String,
        apiKey: String,
        request: AiGatewayRequest,
        clientOverride: OkHttpClient?,
        hasBackupKey: Boolean,
        remainingBudgetMs: Long
    ): AiNewsResult<AiGatewayCompletion> {
        val estIn = AiGatewayModels.estimateTokens(request.systemPrompt) +
            request.messages.sumOf { AiGatewayModels.estimateTokens(it.second) }
        var attempts = 0
        val maxAttempts = if (request.requireStructuredJson) 2 else 1

        while (attempts < maxAttempts) {
            attempts++
            // Gemini tracks its own request start below; Groq's checkAndReserveGroqCallTracked increments req_d/req_all itself.
            val gemResId = if (provider == GatewayProvider.GEMINI) {
                quotaManager.recordModelRequestStart(modelId, estIn)
            } else null
            val sysPrompt = if (attempts > 1 && request.requireStructuredJson) {
                request.systemPrompt + "\n\nIMPORTANT: Output ONLY a single valid JSON object with a non-empty \"summary\" string."
            } else {
                request.systemPrompt
            }

            try {
                when (provider) {
                    GatewayProvider.GEMINI -> {
                        val res = geminiApi.generate(
                            systemPrompt = sysPrompt,
                            messages = request.messages,
                            modelId = modelId,
                            projectAvailableIds = request.geminiProjectAvailableIds,
                            maxOutputTokens = request.maxOutputTokens,
                            temperature = request.temperature,
                            thinkingMode = request.thinkingMode,
                            explicitApiKey = apiKey,
                            clientOverride = clientOverride,
                            suppressModelCooldownOn429 = hasBackupKey
                        )
                        when (res) {
                            is AiNewsResult.Success -> {
                                val c = res.data
                                if (request.requireStructuredJson && !hasValidStructuredSummary(c.text)) {
                                    quotaManager.recordModelFailure(
                                        modelId,
                                        ProviderErrorKind.PARSE_ERROR,
                                        "Malformed structured JSON response"
                                    )
                                    if (attempts < maxAttempts) continue
                                    return AiNewsResult.Failure(
                                        ProviderErrorKind.PARSE_ERROR,
                                        "${AiGatewayModels.displayNameFor(modelId)} returned malformed JSON after retry."
                                    )
                                }
                                quotaManager.recordModelSuccess(modelId, c.promptTokens, c.candidateTokens, c.totalTokens, gemResId)
                                return AiNewsResult.Success(
                                    AiGatewayCompletion(
                                        text = c.text,
                                        provider = GatewayProvider.GEMINI,
                                        modelId = c.modelId,
                                        requestedSelection = GatewaySelectionMode.AUTO,
                                        fallbackUsed = false,
                                        fallbackNotice = null,
                                        fallbackFromModel = null,
                                        finishReason = c.finishReason,
                                        promptTokens = c.promptTokens,
                                        outputTokens = c.candidateTokens,
                                        totalTokens = c.totalTokens,
                                        thoughtTokens = c.thoughtTokens,
                                        elapsedMs = c.elapsedMs
                                    ),
                                    modelId = c.modelId
                                )
                            }
                            is AiNewsResult.Failure -> {
                                quotaManager.recordModelFailure(
                                    modelId,
                                    res.kind,
                                    res.message,
                                    if (hasBackupKey) null else res.retryAfterMs,
                                    suppressCooldown = hasBackupKey
                                )
                                return res
                            }
                        }
                    }
                    GatewayProvider.GROQ -> {
                        val structuredMode = when {
                            !request.requireStructuredJson -> GroqStructuredMode.NONE
                            modelId != AiGatewayModels.GROQ_GPT_OSS_120B_ID -> GroqStructuredMode.JSON_OBJECT
                            attempts == 1 -> GroqStructuredMode.JSON_SCHEMA
                            else -> GroqStructuredMode.JSON_OBJECT
                        }
                        val groqMaxOut = when (request.taskComplexity) {
                            AiTaskComplexity.PING -> 64
                            AiTaskComplexity.COMPLEX -> 3_200
                            AiTaskComplexity.ORDINARY -> 2_200
                        }
                        val res = groqApi.chatCompletion(
                            modelId = modelId,
                            systemPrompt = sysPrompt,
                            messages = request.messages,
                            maxCompletionTokens = groqMaxOut,
                            temperature = request.temperature,
                            structuredMode = structuredMode,
                            isAssistantChat = request.isAssistantChat,
                            taskComplexity = request.taskComplexity,
                            remainingBudgetMs = remainingBudgetMs,
                            explicitApiKey = apiKey,
                            clientOverride = clientOverride
                        )
                        when (res) {
                            is AiNewsResult.Success -> {
                                val c = res.data
                                if (request.requireStructuredJson && !hasValidStructuredSummary(c.text)) {
                                    quotaManager.recordModelFailure(
                                        modelId,
                                        ProviderErrorKind.PARSE_ERROR,
                                        "Malformed structured JSON response"
                                    )
                                    if (attempts < maxAttempts) continue
                                    return AiNewsResult.Failure(
                                        ProviderErrorKind.PARSE_ERROR,
                                        "${AiGatewayModels.displayNameFor(modelId)} returned malformed JSON after retry."
                                    )
                                }
                                quotaManager.recordModelSuccess(modelId, c.promptTokens, c.completionTokens, c.totalTokens, c.reservationId)
                                return AiNewsResult.Success(
                                    AiGatewayCompletion(
                                        text = c.text,
                                        provider = GatewayProvider.GROQ,
                                        modelId = modelId,
                                        requestedSelection = GatewaySelectionMode.AUTO,
                                        fallbackUsed = false,
                                        fallbackNotice = null,
                                        fallbackFromModel = null,
                                        finishReason = c.finishReason,
                                        promptTokens = c.promptTokens,
                                        outputTokens = c.completionTokens,
                                        totalTokens = c.totalTokens,
                                        elapsedMs = c.elapsedMs
                                    ),
                                    modelId = modelId
                                )
                            }
                            is AiNewsResult.Failure -> {
                                quotaManager.recordModelFailure(
                                    modelId,
                                    res.kind,
                                    res.message,
                                    if (hasBackupKey) null else res.retryAfterMs,
                                    suppressCooldown = hasBackupKey
                                )
                                return res
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            }
        }
        return AiNewsResult.Failure(ProviderErrorKind.PARSE_ERROR, "Structured response validation failed.")
    }

    private fun buildClientOverride(provider: GatewayProvider, isChain: Boolean, remainingSec: Long): OkHttpClient {
        return when (provider) {
            GatewayProvider.GEMINI -> {
                val base = AiNetworkHelper.geminiClient
                val target = if (isChain) minOf(35L, remainingSec) else 55L
                AiNetworkHelper.clientWithTimeout(base, target, (target + 3L).coerceAtMost(60L))
            }
            GatewayProvider.GROQ -> {
                val base = AiNetworkHelper.groqClient
                val target = if (isChain) minOf(35L, remainingSec) else 45L
                AiNetworkHelper.clientWithTimeout(base, target, (target + 3L).coerceAtMost(50L))
            }
        }
    }

    private fun isEligibleForModelFallback(f: AiNewsResult.Failure): Boolean = when (f.kind) {
        ProviderErrorKind.PAYMENT_REQUIRED_402 -> false
        ProviderErrorKind.REQUEST_IN_FLIGHT -> false
        ProviderErrorKind.MISSING_KEY,
        ProviderErrorKind.INVALID_KEY,
        ProviderErrorKind.QUOTA_EXHAUSTED,
        ProviderErrorKind.RATE_LIMITED_429,
        ProviderErrorKind.COOLDOWN_ACTIVE,
        ProviderErrorKind.MODEL_UNAVAILABLE,
        ProviderErrorKind.ENDPOINT_UNAVAILABLE,
        ProviderErrorKind.NETWORK_ERROR,
        ProviderErrorKind.EMPTY_RESPONSE,
        ProviderErrorKind.OUTPUT_TRUNCATED,
        ProviderErrorKind.CONTEXT_TOO_LARGE,
        ProviderErrorKind.PARSE_ERROR,
        ProviderErrorKind.BLOCKED_POLICY,
        ProviderErrorKind.UNKNOWN -> true
    }

    companion object {
        private const val TOTAL_CHAIN_BUDGET_MS = 75_000L
        private const val SINGLE_CALL_BUDGET_MS = 60_000L
        private const val MIN_ATTEMPT_BUDGET_MS = 5_000L
        private const val MAX_KEYS_PER_PROVIDER = 5

        fun hasValidStructuredSummary(rawText: String): Boolean {
            var s = rawText.trim()
            if (s.startsWith("```")) {
                val firstNl = s.indexOf('\n')
                if (firstNl > 0) s = s.substring(firstNl + 1)
                val endFence = s.lastIndexOf("```")
                if (endFence > 0) s = s.substring(0, endFence)
                s = s.trim()
            }
            val start = s.indexOf('{')
            val end = s.lastIndexOf('}')
            if (start < 0 || end <= start) return false
            return try {
                val obj = JSONObject(s.substring(start, end + 1))
                obj.optString("summary", "").trim().isNotEmpty()
            } catch (_: Exception) {
                false
            }
        }
    }
}
