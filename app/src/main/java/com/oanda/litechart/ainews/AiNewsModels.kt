package com.oanda.litechart.ainews

import java.util.Locale

/**
 * Pure Kotlin models for the DCC Lite Chart Market AI module.
 * Kept isolated from existing chart, indicator, Volume Profile, FRVP, and OANDA models.
 */
enum class CalendarImpact(val displayLabel: String) {
    HIGH("High"),
    MEDIUM("Medium"),
    LOW("Low"),
    HOLIDAY("Holiday"),
    UNKNOWN("Unknown");

    companion object {
        fun fromRaw(raw: String?): CalendarImpact {
            val normalized = raw?.trim()?.lowercase(Locale.US).orEmpty()
            return when {
                normalized.isEmpty() -> UNKNOWN
                normalized.contains("high") || normalized == "red" -> HIGH
                normalized.contains("med") || normalized.contains("orange") || normalized.contains("mod") -> MEDIUM
                normalized.contains("low") || normalized.contains("yellow") -> LOW
                normalized.contains("holiday") || normalized.contains("non-economic") || normalized.contains("bank") -> HOLIDAY
                else -> UNKNOWN
            }
        }
    }
}

data class CalendarEvent(
    val eventId: String,
    val indicatorId: String?,
    val name: String,
    val title: String,
    val currency: String,
    val impact: CalendarImpact,
    val rawImpact: String,
    val date: String,
    val time: String?,
    val datetimeIso: String?,
    val epochMs: Long?,
    val timeLabel: String,
    val isAllDay: Boolean,
    val actual: String?,
    val forecast: String?,
    val previous: String?,
    val revisedPrevious: String?,
    val actualVsForecast: String?,
    val revisionDirection: String?,
    val notice: String?,
    val historyAvailable: Boolean?,
    val cacheDate: String,
    val retrievedAtMs: Long,
    val countryId: Int? = null,
    val country: String? = null,
    val category: String? = null,
    val source: String? = null,
    val sourceUrl: String? = null,
    val eventUrl: String? = null,
    val referencePeriod: String? = null,
    val cycle: String? = null,
    val description: String? = null,
    val provider: String = "investing"
) {
    fun displayActual(): String = actual?.takeIf { it.isNotBlank() } ?: "Pending"
    fun displayForecast(): String = forecast?.takeIf { it.isNotBlank() } ?: "Not provided"
    fun displayPrevious(): String = previous?.takeIf { it.isNotBlank() } ?: "Not provided"
}

data class CalendarEventDetail(
    val eventId: String,
    val name: String,
    val longName: String?,
    val cycle: String?,
    val countryId: Int?,
    val currency: String?,
    val importance: String?,
    val category: String?,
    val type: String?,
    val source: String?,
    val sourceUrl: String?,
    val url: String?,
    val description: String?,
    val fetchedAtMs: Long
)

data class CalendarEventOccurrence(
    val timeIso: String?,
    val epochMs: Long?,
    val referencePeriod: String?,
    val actual: String?,
    val forecast: String?,
    val previous: String?,
    val revisedPrevious: String?
)

data class CalendarEventHistoryPage(
    val eventId: String,
    val occurrences: List<CalendarEventOccurrence>,
    val nextCursor: String?,
    val fetchedAtMs: Long
)

data class NewsStory(
    val storyId: String,
    val headline: String,
    val summary: String?,
    val body: String?,
    val source: String?,
    val publishedAtIso: String?,
    val publishedAtMs: Long?,
    val articleUrl: String?,
    val currency: String?,
    val categories: List<String>,
    val impact: String?,
    val commentCount: Int?,
    val retrievedAtMs: Long,
    val isBookmarked: Boolean = false,
    val detailFetchedAtMs: Long? = null,
    val provider: String = "investing",
    val imageUrl: String? = null,
    val relatedSymbols: List<String> = emptyList(),
    val author: String? = null,
    val isAnalysis: Boolean = false,
    val isVideo: Boolean = false
)

data class TradingViewIdea(
    val ideaId: String,
    val dccSymbol: String,
    val tvSymbol: String,
    val title: String,
    val description: String?,
    val fullText: String?,
    val imageUrl: String?,
    val url: String?,
    val timeframe: String?,
    val direction: String?, // "long", "short", or null
    val author: String?,
    val likes: Int?,
    val comments: Int?,
    val views: Int?,
    val createdAtIso: String?,
    val createdAtMs: Long?,
    val isVideo: Boolean = false,
    val isEducation: Boolean = false,
    val isEditorsPick: Boolean = false,
    val isHot: Boolean = false,
    val tags: List<String> = emptyList(),
    val retrievedAtMs: Long,
    val detailFetchedAtMs: Long? = null
)

enum class NewsSentiment(val label: String) {
    BULLISH("Bullish"),
    BEARISH("Bearish"),
    NEUTRAL("Neutral"),
    MIXED("Mixed"),
    UNCLEAR("Unclear");

    companion object {
        fun fromRaw(raw: String?): NewsSentiment {
            val n = raw?.trim()?.lowercase(Locale.US).orEmpty()
            return when {
                n.contains("bull") -> BULLISH
                n.contains("bear") -> BEARISH
                n.contains("unclear") || n.contains("unknown") -> UNCLEAR
                n.contains("mix") || n.contains("conflict") -> MIXED
                else -> NEUTRAL
            }
        }
    }
}

data class AiAnalysis(
    val analysisId: String,
    val targetId: String,
    val targetType: String, // "story", "event", "batch"
    val analysisType: String, // "short_summary", "detailed_summary", "sentiment", "event_explain", "instrument"
    val summary: String,
    val detailedSummary: String?,
    val facts: List<String>,
    val sentiment: NewsSentiment,
    val sentimentBasis: String?,
    val evidenceLabel: String,
    val relevantInstruments: List<String>,
    val marketImplications: List<String>,
    val uncertainties: List<String>,
    val conflicts: List<String>,
    val sourceIds: List<String>,
    val modelId: String?,
    val createdAtMs: Long,
    val contextVersion: String,
    val isStructured: Boolean,
    val fallbackNotice: String? = null
) {
    fun displayModel(): String = modelId?.takeIf { it.isNotBlank() } ?: "Free model (unspecified)"
    fun displayModelLabel(): String = AiGatewayModels.displayNameFor(modelId)
}

data class AiChatConversation(
    val conversationId: String,
    val title: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val chartSymbol: String?,
    val chartTimeframe: String?
)

data class AiChatMessage(
    val conversationId: String,
    val messageId: String,
    val role: String, // "user" or "assistant"
    val content: String,
    val timestampMs: Long,
    val modelId: String?,
    val sourceIds: List<String>,
    val fallbackNotice: String? = null
)

data class ChartContext(
    val symbol: String,
    val displayName: String,
    val category: String,
    val timeframe: String,
    val relevantTopics: List<String>,
    val relevantCurrencies: List<String>
)

data class ChartOhlcvBar(
    val timeSec: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double
)

data class ChartMaValue(
    val slot: String,
    val type: String,
    val length: Int,
    val timeframe: String,
    val value: Double
)

data class ChartVpLevels(
    val poc: Double?,
    val vah: Double?,
    val valueAreaLow: Double?,
    val mode: String?
)

data class ChartSnapshot(
    val symbol: String,
    val displayName: String,
    val timeframe: String,
    val lastPrice: Double?,
    val spread: Double?,
    val updatedAtMs: Long?,
    val dailyChangePct: Double?,
    val decimals: Int,
    val bars: List<ChartOhlcvBar>,
    val adxLabel: String?,
    val adx: String?,
    val maBias: String?,
    val vwapBias: String?,
    val tsm: String?,
    val sqz: String?,
    val mas: List<ChartMaValue>,
    val hourlyBars: List<ChartOhlcvBar> = emptyList(),
    val vpLevels: ChartVpLevels? = null,
    val keyLevels: Map<String, Double> = emptyMap(),
    val indicatorTimeframe: String? = null,
    val htfTimeframe: String? = null,
    val htfBars: List<ChartOhlcvBar> = emptyList()
)

object ChartSnapshotConfig {
    val ALLOWED_OPTIONS = listOf("AUTO", "MTF", "M5", "M15", "M30", "H1", "H4", "D", "W")

    fun normalize(raw: String?): String {
        val up = raw?.trim()?.uppercase(Locale.US).orEmpty()
        return if (up in ALLOWED_OPTIONS) up else "AUTO"
    }

    fun smartBarCount(tf: String): Int = when (tf.trim().uppercase(Locale.US)) {
        "M1" -> 240
        "M5" -> 120
        "M15" -> 96
        "M30" -> 96
        "H1" -> 72
        "H4" -> 60
        "D" -> 60
        "W" -> 52
        else -> 60
    }

    fun higherTimeframeFor(activeTf: String): Pair<String, Int>? = when (activeTf.trim().uppercase(Locale.US)) {
        "M1", "M5", "M15", "M30", "H1" -> "H4" to 24
        "H4" -> "D" to 20
        "D" -> "W" to 20
        else -> null
    }

    fun displayLabel(option: String): String = when (normalize(option)) {
        "AUTO" -> "Auto"
        "MTF" -> "MTF"
        else -> normalize(option)
    }

    fun describe(option: String, activeTf: String? = null): String = when (normalize(option)) {
        "AUTO" -> "Matches open chart (${activeTf?.uppercase(Locale.US)?.ifBlank { "M5" } ?: "active TF"}) with adaptive candle depth"
        "MTF" -> {
            val base = activeTf?.uppercase(Locale.US)?.ifBlank { "M5" } ?: "M5"
            val htf = higherTimeframeFor(base)
            if (htf != null) "Open $base (last 40 bars) + ${htf.first} (${htf.second} bars) macro trend"
            else "Open $base (last ${smartBarCount(base)} bars)"
        }
        "M5" -> "M5 · Last 120 bars (~10 hours)"
        "M15" -> "M15 · Last 96 bars (~24 hours)"
        "M30" -> "M30 · Last 96 bars (~48 hours)"
        "H1" -> "H1 · Last 72 bars (~3 days)"
        "H4" -> "H4 · Last 60 bars (~10 trading days)"
        "D" -> "Daily · Last 60 bars (~2.5 months)"
        "W" -> "Weekly · Last 52 bars (~1 year)"
        else -> "Matches open chart"
    }
}

enum class ProviderErrorKind {
    MISSING_KEY,
    INVALID_KEY,
    PAYMENT_REQUIRED_402,
    QUOTA_EXHAUSTED,
    RATE_LIMITED_429,
    COOLDOWN_ACTIVE,
    REQUEST_IN_FLIGHT,
    MODEL_UNAVAILABLE,
    EMPTY_RESPONSE,
    OUTPUT_TRUNCATED,
    ENDPOINT_UNAVAILABLE,
    CONTEXT_TOO_LARGE,
    NETWORK_ERROR,
    PARSE_ERROR,
    BLOCKED_POLICY,
    UNKNOWN
}

sealed class AiNewsResult<out T> {
    data class Success<T>(val data: T, val fromCache: Boolean = false, val modelId: String? = null) : AiNewsResult<T>()
    data class Failure(
        val kind: ProviderErrorKind,
        val message: String,
        val httpCode: Int? = null,
        val retryAfterMs: Long? = null
    ) : AiNewsResult<Nothing>()
}

enum class GatewayProvider(val displayName: String) {
    GEMINI("Gemini"),
    GROQ("Groq")
}

enum class GatewaySelectionMode(val label: String, val shortLabel: String) {
    AUTO("Auto (Recommended)", "Auto"),
    GEMINI("Gemini 3.5 Flash-Lite", "Gemini 3.5 Flash-Lite"),
    GPT_OSS_120B("GPT-OSS 120B", "GPT-OSS 120B"),
    QWEN_3_8_27B("Qwen 3.8 27B", "Qwen 3.8 27B");

    companion object {
        fun fromRaw(raw: String?): GatewaySelectionMode =
            values().firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: AUTO
    }
}

object AiGatewayModels {
    const val GEMINI_DEFAULT_ID = "gemini-3.5-flash-lite"
    const val GROQ_GPT_OSS_120B_ID = "openai/gpt-oss-120b"
    const val GROQ_QWEN_3_8_27B_ID = "qwen/qwen3.8-27b"

    val GROQ_MODEL_IDS: List<String> = listOf(GROQ_GPT_OSS_120B_ID, GROQ_QWEN_3_8_27B_ID)
    val ALL_PRIMARY_MODEL_IDS: List<String> = listOf(GEMINI_DEFAULT_ID, GROQ_GPT_OSS_120B_ID, GROQ_QWEN_3_8_27B_ID)

    fun normalizeModelId(raw: String): String =
        raw.trim().removePrefix("models/").lowercase(Locale.US)

    fun isGroqModel(modelId: String?): Boolean {
        val id = normalizeModelId(modelId.orEmpty())
        return id == GROQ_GPT_OSS_120B_ID || id == GROQ_QWEN_3_8_27B_ID
    }

    fun providerForModel(modelId: String?): GatewayProvider =
        if (isGroqModel(modelId)) GatewayProvider.GROQ else GatewayProvider.GEMINI

    fun displayNameFor(modelId: String?): String {
        val raw = modelId?.trim().orEmpty()
        if (raw.isEmpty()) return "AI Model"
        return when (normalizeModelId(raw)) {
            "gemini-3.5-flash-lite" -> "Gemini 3.5 Flash-Lite"
            "gemini-3.8-flash" -> "Gemini 3.8 Flash"
            "gemini-3.1-flash-lite" -> "Gemini 3.1 Flash-Lite"
            "gemini-2.5-flash-lite" -> "Gemini 2.5 Flash-Lite"
            GROQ_GPT_OSS_120B_ID -> "GPT-OSS 120B"
            GROQ_QWEN_3_8_27B_ID -> "Qwen 3.8 27B"
            else -> raw
        }
    }

    fun shortBadgeFor(modelId: String?): String {
        val raw = modelId?.trim().orEmpty()
        if (raw.isEmpty()) return "AI"
        return when (normalizeModelId(raw)) {
            "gemini-3.5-flash-lite" -> "Gemini 3.5 Flash-Lite"
            "gemini-3.8-flash" -> "Gemini 3.8 Flash"
            "gemini-3.1-flash-lite" -> "Gemini 3.1 Flash-Lite"
            "gemini-2.5-flash-lite" -> "Gemini 2.5 Flash-Lite"
            GROQ_GPT_OSS_120B_ID -> "GPT-OSS 120B"
            GROQ_QWEN_3_8_27B_ID -> "Qwen 3.8 27B"
            else -> raw
        }
    }

    fun formatFallbackNotice(
        failedModelId: String,
        actualModelId: String,
        shortReason: String? = null
    ): String {
        val failedLabel = if (failedModelId == GEMINI_DEFAULT_ID) "Gemini" else displayNameFor(failedModelId)
        val reasonPart = shortReason?.trim()?.takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()
        return "$failedLabel unavailable$reasonPart — response generated using ${displayNameFor(actualModelId)}."
    }

    /**
     * Produces a short, key-free user-facing reason tag for fallback notices.
     */
    fun formatShortFailureTag(kind: ProviderErrorKind, httpCode: Int?, message: String): String {
        val lower = message.lowercase(Locale.US)
        return when {
            httpCode == 413 || kind == ProviderErrorKind.CONTEXT_TOO_LARGE -> "HTTP 413: too large"
            lower.contains("local tpm") -> "local TPM limit"
            lower.contains("local rpm") -> "local RPM limit"
            httpCode == 429 || kind == ProviderErrorKind.RATE_LIMITED_429 -> "HTTP 429: rate limit"
            kind == ProviderErrorKind.COOLDOWN_ACTIVE -> "cooldown"
            kind == ProviderErrorKind.QUOTA_EXHAUSTED -> "quota cap"
            httpCode == 401 || httpCode == 403 || kind == ProviderErrorKind.INVALID_KEY -> "auth error"
            kind == ProviderErrorKind.MISSING_KEY -> "no key"
            kind == ProviderErrorKind.MODEL_UNAVAILABLE -> httpCode?.let { "HTTP $it: model" } ?: "model unavailable"
            kind == ProviderErrorKind.OUTPUT_TRUNCATED -> "output truncated"
            kind == ProviderErrorKind.EMPTY_RESPONSE -> "empty reply"
            kind == ProviderErrorKind.PARSE_ERROR -> when {
                httpCode == 400 || httpCode == 422 -> "HTTP $httpCode"
                lower.contains("json") -> "malformed JSON"
                else -> "invalid response"
            }
            lower.contains("timed out") || lower.contains("timeout") -> "timeout"
            httpCode != null && httpCode >= 500 -> "HTTP $httpCode"
            kind == ProviderErrorKind.NETWORK_ERROR -> "network error"
            else -> httpCode?.let { "HTTP $it" } ?: "error"
        }
    }

    /**
     * Digit/punctuation-aware token estimator.
     * Numeric OHLCV CSV rows tokenize at ~1.8–2.2 chars/token on modern BPE tokenizers,
     * while prose averages ~3.5–4 chars/token.
     */
    fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        var numericPunct = 0
        var other = 0
        for (ch in text) {
            if (ch.isDigit() || ch == ',' || ch == '.' || ch == ':' || ch == '-' || ch == '+') {
                numericPunct++
            } else {
                other++
            }
        }
        val est = (numericPunct * 0.52) + (other * 0.29)
        return kotlin.math.ceil(est).toInt().coerceAtLeast(1)
    }
}
