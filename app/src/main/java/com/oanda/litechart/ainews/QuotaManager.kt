package com.oanda.litechart.ainews

import android.content.Context
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/**
 * Pure Kotlin contract for quota persistence so JVM unit tests run without Android framework.
 */
interface QuotaStore {
    fun getString(key: String, default: String): String
    fun getInt(key: String, default: Int): Int
    fun getLong(key: String, default: Long): Long
    fun getBoolean(key: String, default: Boolean): Boolean
    fun update(block: QuotaStoreEditor.() -> Unit)
}

interface QuotaStoreEditor {
    fun putString(key: String, value: String)
    fun putInt(key: String, value: Int)
    fun putLong(key: String, value: Long)
    fun putBoolean(key: String, value: Boolean)
}

class SharedPrefsQuotaStore(context: Context, prefsName: String) : QuotaStore {
    private val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    override fun getString(key: String, default: String): String =
        prefs.getString(key, default) ?: default

    override fun getInt(key: String, default: Int): Int = prefs.getInt(key, default)
    override fun getLong(key: String, default: Long): Long = prefs.getLong(key, default)
    override fun getBoolean(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)

    override fun update(block: QuotaStoreEditor.() -> Unit) {
        val edit = prefs.edit()
        val editor = object : QuotaStoreEditor {
            override fun putString(key: String, value: String) { edit.putString(key, value) }
            override fun putInt(key: String, value: Int) { edit.putInt(key, value) }
            override fun putLong(key: String, value: Long) { edit.putLong(key, value) }
            override fun putBoolean(key: String, value: Boolean) { edit.putBoolean(key, value) }
        }
        editor.block()
        edit.commit()
    }
}

enum class ApiHubProvider(val prefix: String, val displayName: String) {
    INVESTING("inv_", "Investing.com"),
    TRADINGVIEW("tv_", "TradingView")
}

data class LegacyQuotaSnapshot(
    val monthKey: String,
    val usedCount: Int,
    val limit: Int
)

data class ApiHubQuotaState(
    val monthKey: String,
    val usedCount: Int,
    val hardLimit: Int,
    val lastRequestMs: Long,
    val lastSuccessMs: Long,
    val lastError: String?,
    val lastQuotaError: String?,
    val limitReached: Boolean,
    val paymentBlocked402: Boolean,
    val cooldownUntilMs: Long,
    val stateCorrupted: Boolean
) {
    val remaining: Int get() = (hardLimit - usedCount).coerceAtLeast(0)
}

data class GeminiQuotaState(
    val dayKey: String,
    val usedCount: Int,
    val configuredLimit: Int,
    val hardMax: Int,
    val lastRequestMs: Long,
    val lastSuccessMs: Long,
    val lastModelId: String?,
    val lastError: String?,
    val cooldownUntilMs: Long,
    val stateCorrupted: Boolean,
    val providerEnforced: Boolean = false
) {
    val remaining: Int get() = (configuredLimit - usedCount).coerceAtLeast(0)
}

sealed class QuotaReservation {
    data object Allowed : QuotaReservation()
    data class Denied(val kind: ProviderErrorKind, val message: String, val retryAfterMs: Long? = null) : QuotaReservation()
}

/**
 * Single centralized authority for ALL outbound requests across THREE independent providers:
 * 1. Investing.com (APIHub): monthly cap (default 80 / provider max 100), IST rollover
 * 2. TradingView (APIHub): monthly cap (default 80 / provider max 100), IST rollover
 * 3. Google Gemini API (Free Tier): daily cap (default 40 / IST rollover) or provider-enforced
 *
 * Guarantees:
 * - Investing.com and TradingView counters are strictly independent (never combined).
 * - Historical Forex Factory quota keys (`ah_*`) are preserved read-only and never assigned
 *   to Investing.com or TradingView.
 * - Counters increment synchronously BEFORE every outbound request.
 * - Failed requests stay counted unless DNS/connect failed before leaving the device.
 * - Changing API keys never resets quota counters.
 * - HTTP 402 triggers a permanent hard stop until explicit user review.
 * - Corrupted or unparseable month/day keys fail closed without throwing.
 */
class QuotaManager(
    private val store: QuotaStore,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val zoneIdProvider: () -> ZoneId = { ZoneId.of("Asia/Kolkata") }
) {
    private val lock = Any()

    private fun currentMonthKey(): String =
        YearMonth.from(Instant.ofEpochMilli(clockMs()).atZone(zoneIdProvider())).toString()

    private fun currentDayKey(): String =
        LocalDate.from(Instant.ofEpochMilli(clockMs()).atZone(zoneIdProvider())).toString()

    private fun parseMonthKeyOrNull(key: String): YearMonth? {
        if (!MONTH_KEY_REGEX.matches(key)) return null
        return try { YearMonth.parse(key) } catch (_: Exception) { null }
    }

    private fun parseDayKeyOrNull(key: String): LocalDate? {
        if (!DAY_KEY_REGEX.matches(key)) return null
        return try { LocalDate.parse(key) } catch (_: Exception) { null }
    }

    private fun k(provider: ApiHubProvider, suffix: String): String = provider.prefix + suffix

    private fun readProviderLocked(provider: ApiHubProvider): ApiHubQuotaState {
        val nowMonth = currentMonthKey()
        val storedMonth = store.getString(k(provider, "month"), "")
        val rawUsed = store.getInt(k(provider, "count"), -1)
        val userLimit = store.getInt(k(provider, "user_limit"), APIHUB_MONTHLY_LIMIT)
            .coerceIn(1, APIHUB_MONTHLY_PROVIDER_MAX)
        val storedYm = if (storedMonth.isNotEmpty()) parseMonthKeyOrNull(storedMonth) else null
        val corrupted = (storedMonth.isNotEmpty() && storedYm == null) ||
            (storedMonth.isNotEmpty() && rawUsed < 0)
        if (corrupted) {
            return ApiHubQuotaState(
                monthKey = storedMonth.ifEmpty { nowMonth },
                usedCount = userLimit,
                hardLimit = userLimit,
                lastRequestMs = store.getLong(k(provider, "last_req"), 0L),
                lastSuccessMs = store.getLong(k(provider, "last_ok"), 0L),
                lastError = "Quota state corrupted; failing safely until reviewed",
                lastQuotaError = store.getString(k(provider, "quota_err"), "").takeIf { it.isNotBlank() },
                limitReached = true,
                paymentBlocked402 = store.getBoolean(k(provider, "402_blocked"), false),
                cooldownUntilMs = store.getLong(k(provider, "cooldown_until"), 0L),
                stateCorrupted = true
            )
        }
        val monthRolled = if (storedYm == null) {
            true
        } else {
            val nowYm = YearMonth.parse(nowMonth)
            nowYm.isAfter(storedYm)
        }
        if (monthRolled) {
            val keep402 = store.getBoolean(k(provider, "402_blocked"), false)
            store.update {
                putString(k(provider, "month"), nowMonth)
                putInt(k(provider, "count"), 0)
                putBoolean(k(provider, "limit_reached"), false)
                putString(k(provider, "quota_err"), "")
                putLong(k(provider, "cooldown_until"), 0L)
                putBoolean(k(provider, "402_blocked"), keep402)
            }
            return ApiHubQuotaState(
                monthKey = nowMonth,
                usedCount = 0,
                hardLimit = userLimit,
                lastRequestMs = store.getLong(k(provider, "last_req"), 0L),
                lastSuccessMs = store.getLong(k(provider, "last_ok"), 0L),
                lastError = store.getString(k(provider, "last_err"), "").takeIf { it.isNotBlank() },
                lastQuotaError = null,
                limitReached = false,
                paymentBlocked402 = keep402,
                cooldownUntilMs = 0L,
                stateCorrupted = false
            )
        }
        val safeUsed = rawUsed.coerceAtLeast(0)
        val quotaErr = store.getString(k(provider, "quota_err"), "").takeIf { it.isNotBlank() }
        val serverQuotaReached = store.getBoolean(k(provider, "limit_reached"), false) &&
            quotaErr != null && !store.getBoolean(k(provider, "402_blocked"), false)
        return ApiHubQuotaState(
            monthKey = storedMonth,
            usedCount = safeUsed,
            hardLimit = userLimit,
            lastRequestMs = store.getLong(k(provider, "last_req"), 0L),
            lastSuccessMs = store.getLong(k(provider, "last_ok"), 0L),
            lastError = store.getString(k(provider, "last_err"), "").takeIf { it.isNotBlank() },
            lastQuotaError = quotaErr,
            limitReached = safeUsed >= userLimit || serverQuotaReached,
            paymentBlocked402 = store.getBoolean(k(provider, "402_blocked"), false),
            cooldownUntilMs = store.getLong(k(provider, "cooldown_until"), 0L),
            stateCorrupted = false
        )
    }

    private fun readGeminiLocked(): GeminiQuotaState {
        val nowDay = currentDayKey()
        val storedDay = store.getString(KEY_GM_DAY, "")
        val rawUsed = store.getInt(KEY_GM_COUNT, -1)
        val userLimit = store.getInt(KEY_GM_USER_LIMIT, GEMINI_DAILY_HARD_MAX)
            .coerceIn(1, GEMINI_DAILY_HARD_MAX)
        val providerEnforced = store.getBoolean(KEY_GM_PROVIDER_ENFORCED, false)
        val storedLd = if (storedDay.isNotEmpty()) parseDayKeyOrNull(storedDay) else null
        val corrupted = (storedDay.isNotEmpty() && storedLd == null) ||
            (storedDay.isNotEmpty() && rawUsed < 0)
        if (corrupted) {
            return GeminiQuotaState(
                dayKey = storedDay.ifEmpty { nowDay },
                usedCount = GEMINI_DAILY_HARD_MAX,
                configuredLimit = userLimit,
                hardMax = GEMINI_DAILY_HARD_MAX,
                lastRequestMs = store.getLong(KEY_GM_LAST_REQ, 0L),
                lastSuccessMs = store.getLong(KEY_GM_LAST_OK, 0L),
                lastModelId = store.getString(KEY_GM_LAST_MODEL, "").takeIf { it.isNotBlank() },
                lastError = "AI quota state corrupted; failing safely until reviewed",
                cooldownUntilMs = 0L,
                stateCorrupted = true,
                providerEnforced = providerEnforced
            )
        }
        val dayRolled = if (storedLd == null) {
            true
        } else {
            val nowLd = LocalDate.parse(nowDay)
            nowLd.isAfter(storedLd)
        }
        if (dayRolled) {
            store.update {
                putString(KEY_GM_DAY, nowDay)
                putInt(KEY_GM_COUNT, 0)
            }
            return GeminiQuotaState(
                dayKey = nowDay,
                usedCount = 0,
                configuredLimit = userLimit,
                hardMax = GEMINI_DAILY_HARD_MAX,
                lastRequestMs = store.getLong(KEY_GM_LAST_REQ, 0L),
                lastSuccessMs = store.getLong(KEY_GM_LAST_OK, 0L),
                lastModelId = store.getString(KEY_GM_LAST_MODEL, "").takeIf { it.isNotBlank() },
                lastError = store.getString(KEY_GM_LAST_ERR, "").takeIf { it.isNotBlank() },
                cooldownUntilMs = 0L,
                stateCorrupted = false,
                providerEnforced = providerEnforced
            )
        }
        val safeUsed = rawUsed.coerceAtLeast(0)
        return GeminiQuotaState(
            dayKey = storedDay,
            usedCount = safeUsed,
            configuredLimit = userLimit,
            hardMax = GEMINI_DAILY_HARD_MAX,
            lastRequestMs = store.getLong(KEY_GM_LAST_REQ, 0L),
            lastSuccessMs = store.getLong(KEY_GM_LAST_OK, 0L),
            lastModelId = store.getString(KEY_GM_LAST_MODEL, "").takeIf { it.isNotBlank() },
            lastError = store.getString(KEY_GM_LAST_ERR, "").takeIf { it.isNotBlank() },
            cooldownUntilMs = 0L,
            stateCorrupted = false,
            providerEnforced = providerEnforced
        )
    }

    // ---------------- Independent Provider Accessors ----------------

    fun getProviderState(provider: ApiHubProvider): ApiHubQuotaState = synchronized(lock) { readProviderLocked(provider) }
    fun getInvestingState(): ApiHubQuotaState = getProviderState(ApiHubProvider.INVESTING)
    fun getTradingViewState(): ApiHubQuotaState = getProviderState(ApiHubProvider.TRADINGVIEW)
    fun getGeminiState(): GeminiQuotaState = synchronized(lock) { readGeminiLocked() }

    /**
     * Read-only view of historical Forex Factory quota before migration (if any).
     * Never assigned to Investing.com or TradingView.
     */
    fun getLegacyForexFactorySummary(): LegacyQuotaSnapshot? = synchronized(lock) {
        val month = store.getString("ah_month", "")
        val count = store.getInt("ah_count", -1)
        if (month.isBlank() || count < 0) return@synchronized null
        val lim = store.getInt("ah_user_limit", APIHUB_MONTHLY_LIMIT).coerceIn(1, APIHUB_MONTHLY_PROVIDER_MAX)
        LegacyQuotaSnapshot(month, count, lim)
    }

    fun setProviderMonthlyLimit(provider: ApiHubProvider, limit: Int): Int = synchronized(lock) {
        val clamped = limit.coerceIn(1, APIHUB_MONTHLY_PROVIDER_MAX)
        val curUsed = store.getInt(k(provider, "count"), 0).coerceAtLeast(0)
        val serverQuotaReached = store.getBoolean(k(provider, "limit_reached"), false) &&
            store.getString(k(provider, "quota_err"), "").isNotBlank() &&
            !store.getBoolean(k(provider, "402_blocked"), false)
        store.update {
            putInt(k(provider, "user_limit"), clamped)
            putBoolean(k(provider, "limit_reached"), serverQuotaReached || curUsed >= clamped)
        }
        clamped
    }

    fun setInvestingMonthlyLimit(limit: Int): Int = setProviderMonthlyLimit(ApiHubProvider.INVESTING, limit)
    fun setTradingViewMonthlyLimit(limit: Int): Int = setProviderMonthlyLimit(ApiHubProvider.TRADINGVIEW, limit)

    fun setGeminiDailyLimit(limit: Int): Int = synchronized(lock) {
        val clamped = limit.coerceIn(1, GEMINI_DAILY_HARD_MAX)
        store.update { putInt(KEY_GM_USER_LIMIT, clamped) }
        clamped
    }

    fun setGeminiProviderEnforced(enabled: Boolean) = synchronized(lock) {
        store.update { putBoolean(KEY_GM_PROVIDER_ENFORCED, enabled) }
    }

    fun isGeminiProviderEnforced(): Boolean = synchronized(lock) {
        store.getBoolean(KEY_GM_PROVIDER_ENFORCED, false)
    }

    fun getGeminiModelCooldownUntilMs(modelId: String): Long = synchronized(lock) {
        store.getLong(modelCooldownKey(modelId), 0L)
    }

    fun clearAllGeminiModelCooldowns() = synchronized(lock) {
        store.update {
            for (spec in GeminiModelEligibility.VERIFIED_FREE_TIER_SPECS) {
                putLong(modelCooldownKey(spec.id), 0L)
            }
        }
    }

    private fun modelCooldownKey(modelId: String): String =
        KEY_GM_MODEL_COOLDOWN_PREFIX + GeminiModelEligibility.normalizeModelId(modelId)

    fun reserveProviderCall(provider: ApiHubProvider): QuotaReservation = synchronized(lock) {
        val state = readProviderLocked(provider)
        val now = clockMs()
        val name = provider.displayName
        if (state.stateCorrupted) {
            return QuotaReservation.Denied(
                ProviderErrorKind.QUOTA_EXHAUSTED,
                "$name quota state could not be verified. Requests are paused to prevent accidental charges."
            )
        }
        if (state.paymentBlocked402) {
            return QuotaReservation.Denied(
                ProviderErrorKind.PAYMENT_REQUIRED_402,
                "$name returned HTTP 402 (payment required). All outbound requests are blocked until you review your account in AI Settings."
            )
        }
        if (state.limitReached || state.usedCount >= state.hardLimit) {
            val bufferNote = if (state.hardLimit < APIHUB_MONTHLY_PROVIDER_MAX) {
                " Keeping ${APIHUB_MONTHLY_PROVIDER_MAX - state.hardLimit} requests as safety buffer until next month."
            } else ""
            return QuotaReservation.Denied(
                ProviderErrorKind.QUOTA_EXHAUSTED,
                "Local $name monthly cap reached (${state.usedCount}/${state.hardLimit}).$bufferNote"
            )
        }
        if (state.cooldownUntilMs > now) {
            val remain = state.cooldownUntilMs - now
            val mins = ((remain + 59_999L) / 60_000L).coerceAtLeast(1L)
            return QuotaReservation.Denied(
                ProviderErrorKind.COOLDOWN_ACTIVE,
                "$name cooldown active after rate limit. Please wait ~${mins} min before retrying.",
                retryAfterMs = remain
            )
        }
        val nextCount = state.usedCount + 1
        store.update {
            putString(k(provider, "month"), state.monthKey)
            putInt(k(provider, "count"), nextCount)
            putLong(k(provider, "last_req"), now)
            putBoolean(k(provider, "limit_reached"), nextCount >= state.hardLimit)
        }
        return QuotaReservation.Allowed
    }

    fun reserveInvestingCall(): QuotaReservation = reserveProviderCall(ApiHubProvider.INVESTING)
    fun reserveTradingViewCall(): QuotaReservation = reserveProviderCall(ApiHubProvider.TRADINGVIEW)

    fun refundProviderCallOffline(provider: ApiHubProvider) = synchronized(lock) {
        val state = readProviderLocked(provider)
        if (state.stateCorrupted || state.usedCount <= 0) return
        val nextCount = (state.usedCount - 1).coerceAtLeast(0)
        val serverQuotaReached = store.getBoolean(k(provider, "limit_reached"), false) &&
            store.getString(k(provider, "quota_err"), "").isNotBlank() &&
            !store.getBoolean(k(provider, "402_blocked"), false)
        store.update {
            putInt(k(provider, "count"), nextCount)
            putBoolean(k(provider, "limit_reached"), serverQuotaReached || nextCount >= state.hardLimit)
        }
    }

    fun refundInvestingCallOffline() = refundProviderCallOffline(ApiHubProvider.INVESTING)
    fun refundTradingViewCallOffline() = refundProviderCallOffline(ApiHubProvider.TRADINGVIEW)

    fun recordProviderSuccess(provider: ApiHubProvider) = synchronized(lock) {
        store.update {
            putLong(k(provider, "last_ok"), clockMs())
            putString(k(provider, "last_err"), "")
            putLong(k(provider, "cooldown_until"), 0L)
        }
    }

    fun recordInvestingSuccess() = recordProviderSuccess(ApiHubProvider.INVESTING)
    fun recordTradingViewSuccess() = recordProviderSuccess(ApiHubProvider.TRADINGVIEW)

    fun recordProviderError(
        provider: ApiHubProvider,
        kind: ProviderErrorKind,
        message: String,
        retryAfterMs: Long? = null
    ) = synchronized(lock) {
        val now = clockMs()
        val safeMsg = message.take(240)
        store.update {
            putString(k(provider, "last_err"), safeMsg)
            when (kind) {
                ProviderErrorKind.PAYMENT_REQUIRED_402 -> {
                    putBoolean(k(provider, "402_blocked"), true)
                    putString(k(provider, "quota_err"), "HTTP 402 payment required — hard stop active")
                }
                ProviderErrorKind.QUOTA_EXHAUSTED -> {
                    putBoolean(k(provider, "limit_reached"), true)
                    putString(k(provider, "quota_err"), safeMsg)
                }
                ProviderErrorKind.RATE_LIMITED_429 -> {
                    val cooldown = (retryAfterMs ?: DEFAULT_RATE_LIMIT_COOLDOWN_MS)
                        .coerceIn(60_000L, MAX_COOLDOWN_MS)
                    putLong(k(provider, "cooldown_until"), now + cooldown)
                }
                else -> {}
            }
        }
    }

    fun recordInvestingError(kind: ProviderErrorKind, message: String, retryAfterMs: Long? = null) =
        recordProviderError(ApiHubProvider.INVESTING, kind, message, retryAfterMs)

    fun recordTradingViewError(kind: ProviderErrorKind, message: String, retryAfterMs: Long? = null) =
        recordProviderError(ApiHubProvider.TRADINGVIEW, kind, message, retryAfterMs)

    fun acknowledgeProvider402Block(provider: ApiHubProvider) = synchronized(lock) {
        store.update {
            putBoolean(k(provider, "402_blocked"), false)
            putString(k(provider, "quota_err"), "")
        }
    }

    fun acknowledgeInvesting402Block() = acknowledgeProvider402Block(ApiHubProvider.INVESTING)
    fun acknowledgeTradingView402Block() = acknowledgeProvider402Block(ApiHubProvider.TRADINGVIEW)

    // ---------------- Gemini Quota ----------------

    fun reserveGeminiCall(requestedModel: String): QuotaReservation = synchronized(lock) {
        val normalized = GeminiModelEligibility.normalizeModelId(requestedModel)
        if (!GeminiModelEligibility.isVerifiedFreeModelId(normalized)) {
            return QuotaReservation.Denied(
                ProviderErrorKind.BLOCKED_POLICY,
                "Model '$normalized' is not enabled in this app configuration."
            )
        }
        val state = readGeminiLocked()
        val now = clockMs()
        if (state.stateCorrupted) {
            return QuotaReservation.Denied(
                ProviderErrorKind.QUOTA_EXHAUSTED,
                "AI quota state could not be verified. Requests are paused to prevent unintended usage."
            )
        }
        if (!state.providerEnforced && state.usedCount >= state.configuredLimit) {
            return QuotaReservation.Denied(
                ProviderErrorKind.QUOTA_EXHAUSTED,
                "Daily AI request cap reached (${state.usedCount}/${state.configuredLimit} IST). Resets tomorrow or enable Auto (provider-enforced) in Settings."
            )
        }
        val modelCd = store.getLong(modelCooldownKey(normalized), 0L)
        if (modelCd > now) {
            val remain = modelCd - now
            val secs = ((remain + 999L) / 1_000L).coerceAtLeast(1L)
            return QuotaReservation.Denied(
                ProviderErrorKind.COOLDOWN_ACTIVE,
                "Rate-limit cooldown active for $normalized. Wait ~${secs}s or pick another working model.",
                retryAfterMs = remain
            )
        }
        val nextCount = state.usedCount + 1
        store.update {
            putString(KEY_GM_DAY, state.dayKey)
            putInt(KEY_GM_COUNT, nextCount)
            putLong(KEY_GM_LAST_REQ, now)
        }
        return QuotaReservation.Allowed
    }

    fun refundGeminiCallOffline() = synchronized(lock) {
        val state = readGeminiLocked()
        if (state.stateCorrupted || state.usedCount <= 0) return
        val nextCount = (state.usedCount - 1).coerceAtLeast(0)
        store.update { putInt(KEY_GM_COUNT, nextCount) }
    }

    fun recordGeminiSuccess(returnedModelId: String?) = synchronized(lock) {
        store.update {
            putLong(KEY_GM_LAST_OK, clockMs())
            putString(KEY_GM_LAST_ERR, "")
            if (!returnedModelId.isNullOrBlank()) {
                putString(KEY_GM_LAST_MODEL, returnedModelId.take(120))
                putLong(modelCooldownKey(returnedModelId), 0L)
            }
        }
    }

    fun recordGeminiError(
        kind: ProviderErrorKind,
        message: String,
        retryAfterMs: Long? = null,
        modelId: String? = null
    ) = synchronized(lock) {
        val now = clockMs()
        store.update {
            putString(KEY_GM_LAST_ERR, message.take(240))
            if (kind == ProviderErrorKind.RATE_LIMITED_429) {
                val cooldown = (retryAfterMs ?: DEFAULT_AI_COOLDOWN_MS)
                    .coerceIn(10_000L, MAX_COOLDOWN_MS)
                if (!modelId.isNullOrBlank()) {
                    putLong(modelCooldownKey(modelId), now + cooldown)
                }
            }
        }
    }

    companion object {
        const val PREFS_NAME = "dcc_ai_quota_prefs"
        const val APIHUB_MONTHLY_LIMIT = 80
        const val APIHUB_MONTHLY_PROVIDER_MAX = 100
        const val GEMINI_DAILY_HARD_MAX = 40
        val IST_ZONE: ZoneId = ZoneId.of("Asia/Kolkata")

        private const val DEFAULT_RATE_LIMIT_COOLDOWN_MS = 15L * 60L * 1000L
        private const val DEFAULT_AI_COOLDOWN_MS = 60L * 1000L
        private const val MAX_COOLDOWN_MS = 6L * 60L * 60L * 1000L

        private val MONTH_KEY_REGEX = Regex("^\\d{4}-\\d{2}$")
        private val DAY_KEY_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")

        private const val KEY_GM_DAY = "gm_day"
        private const val KEY_GM_COUNT = "gm_count"
        private const val KEY_GM_USER_LIMIT = "gm_user_limit"
        private const val KEY_GM_PROVIDER_ENFORCED = "gm_provider_enforced"
        private const val KEY_GM_MODEL_COOLDOWN_PREFIX = "gm_cd_"
        private const val KEY_GM_LAST_REQ = "gm_last_req"
        private const val KEY_GM_LAST_OK = "gm_last_ok"
        private const val KEY_GM_LAST_MODEL = "gm_last_model"
        private const val KEY_GM_LAST_ERR = "gm_last_err"

        @Volatile
        private var instance: QuotaManager? = null

        fun getInstance(context: Context): QuotaManager {
            return instance ?: synchronized(this) {
                instance ?: QuotaManager(
                    store = SharedPrefsQuotaStore(context, PREFS_NAME)
                ).also { instance = it }
            }
        }
    }
}
