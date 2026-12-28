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
        // Use commit() so counter increments are synchronously durable before outbound network calls.
        edit.commit()
    }
}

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
 * Single centralized authority for ALL outbound APIHub and Google Gemini requests.
 *
 * Guarantees:
 * - APIHub shared monthly hard cap: 80 requests / calendar month (20 buffer out of 100).
 * - Gemini daily hard cap: 40 requests / calendar day IST (user may lower, never exceed 40).
 * - Gemini model strictly limited to verified Google AI Studio Free-Tier Flash/Flash-Lite IDs.
 * - Counter increments synchronously BEFORE every real outbound request.
 * - Failed requests stay counted because they may have consumed provider quota.
 * - Replacing an API key never resets quota counters.
 * - HTTP 402 triggers a permanent hard stop until explicit user review.
 * - HTTP 429 triggers a cooldown period.
 * - Corrupted/uncertain persisted state fails closed.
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

    private fun isValidMonthKey(key: String): Boolean =
        MONTH_KEY_REGEX.matches(key)

    private fun isValidDayKey(key: String): Boolean =
        DAY_KEY_REGEX.matches(key)

    private fun readApiHubLocked(): ApiHubQuotaState {
        val nowMonth = currentMonthKey()
        val storedMonth = store.getString(KEY_AH_MONTH, "")
        val rawUsed = store.getInt(KEY_AH_COUNT, -1)
        val userLimit = store.getInt(KEY_AH_USER_LIMIT, APIHUB_MONTHLY_LIMIT)
            .coerceIn(1, APIHUB_MONTHLY_PROVIDER_MAX)
        val corrupted = (storedMonth.isNotEmpty() && !isValidMonthKey(storedMonth)) ||
            (storedMonth.isNotEmpty() && rawUsed < 0)
        if (corrupted) {
            return ApiHubQuotaState(
                monthKey = storedMonth.ifEmpty { nowMonth },
                usedCount = userLimit,
                hardLimit = userLimit,
                lastRequestMs = store.getLong(KEY_AH_LAST_REQ, 0L),
                lastSuccessMs = store.getLong(KEY_AH_LAST_OK, 0L),
                lastError = "Quota state corrupted; failing safely until reviewed",
                lastQuotaError = store.getString(KEY_AH_QUOTA_ERR, "").takeIf { it.isNotBlank() },
                limitReached = true,
                paymentBlocked402 = store.getBoolean(KEY_AH_402_BLOCKED, false),
                cooldownUntilMs = store.getLong(KEY_AH_COOLDOWN_UNTIL, 0L),
                stateCorrupted = true
            )
        }
        val monthRolled = if (storedMonth.isEmpty()) {
            true
        } else {
            val storedYm = YearMonth.parse(storedMonth)
            val nowYm = YearMonth.parse(nowMonth)
            nowYm.isAfter(storedYm)
        }
        if (monthRolled) {
            // Only reset monthly counter on calendar month rollover — NEVER on key replacement.
            val keep402 = store.getBoolean(KEY_AH_402_BLOCKED, false)
            store.update {
                putString(KEY_AH_MONTH, nowMonth)
                putInt(KEY_AH_COUNT, 0)
                putBoolean(KEY_AH_LIMIT_REACHED, false)
                putString(KEY_AH_QUOTA_ERR, "")
                putLong(KEY_AH_COOLDOWN_UNTIL, 0L)
                // Intentionally preserve 402 permanent block until user explicitly reviews!
                putBoolean(KEY_AH_402_BLOCKED, keep402)
            }
            return ApiHubQuotaState(
                monthKey = nowMonth,
                usedCount = 0,
                hardLimit = userLimit,
                lastRequestMs = store.getLong(KEY_AH_LAST_REQ, 0L),
                lastSuccessMs = store.getLong(KEY_AH_LAST_OK, 0L),
                lastError = store.getString(KEY_AH_LAST_ERR, "").takeIf { it.isNotBlank() },
                lastQuotaError = null,
                limitReached = false,
                paymentBlocked402 = keep402,
                cooldownUntilMs = 0L,
                stateCorrupted = false
            )
        }
        val safeUsed = rawUsed.coerceAtLeast(0)
        val quotaErr = store.getString(KEY_AH_QUOTA_ERR, "").takeIf { it.isNotBlank() }
        val serverQuotaReached = store.getBoolean(KEY_AH_LIMIT_REACHED, false) &&
            quotaErr != null && !store.getBoolean(KEY_AH_402_BLOCKED, false)
        return ApiHubQuotaState(
            monthKey = storedMonth,
            usedCount = safeUsed,
            hardLimit = userLimit,
            lastRequestMs = store.getLong(KEY_AH_LAST_REQ, 0L),
            lastSuccessMs = store.getLong(KEY_AH_LAST_OK, 0L),
            lastError = store.getString(KEY_AH_LAST_ERR, "").takeIf { it.isNotBlank() },
            lastQuotaError = quotaErr,
            limitReached = safeUsed >= userLimit || serverQuotaReached,
            paymentBlocked402 = store.getBoolean(KEY_AH_402_BLOCKED, false),
            cooldownUntilMs = store.getLong(KEY_AH_COOLDOWN_UNTIL, 0L),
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
        val corrupted = (storedDay.isNotEmpty() && !isValidDayKey(storedDay)) ||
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
                cooldownUntilMs = store.getLong(KEY_GM_COOLDOWN_UNTIL, 0L),
                stateCorrupted = true,
                providerEnforced = providerEnforced
            )
        }
        val dayRolled = if (storedDay.isEmpty()) {
            true
        } else {
            val storedLd = LocalDate.parse(storedDay)
            val nowLd = LocalDate.parse(nowDay)
            nowLd.isAfter(storedLd)
        }
        if (dayRolled) {
            store.update {
                putString(KEY_GM_DAY, nowDay)
                putInt(KEY_GM_COUNT, 0)
                putLong(KEY_GM_COOLDOWN_UNTIL, 0L)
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
            cooldownUntilMs = store.getLong(KEY_GM_COOLDOWN_UNTIL, 0L),
            stateCorrupted = false,
            providerEnforced = providerEnforced
        )
    }

    fun getApiHubState(): ApiHubQuotaState = synchronized(lock) { readApiHubLocked() }

    fun getGeminiState(): GeminiQuotaState = synchronized(lock) { readGeminiLocked() }

    /**
     * Allows user to adjust APIHub monthly cap within free plan range (1..100).
     */
    fun setApiHubMonthlyLimit(limit: Int): Int = synchronized(lock) {
        val clamped = limit.coerceIn(1, APIHUB_MONTHLY_PROVIDER_MAX)
        val curUsed = store.getInt(KEY_AH_COUNT, 0).coerceAtLeast(0)
        val serverQuotaReached = store.getBoolean(KEY_AH_LIMIT_REACHED, false) &&
            store.getString(KEY_AH_QUOTA_ERR, "").isNotBlank() &&
            !store.getBoolean(KEY_AH_402_BLOCKED, false)
        store.update {
            putInt(KEY_AH_USER_LIMIT, clamped)
            putBoolean(KEY_AH_LIMIT_REACHED, serverQuotaReached || curUsed >= clamped)
        }
        clamped
    }

    /**
     * Allows user to lower Gemini daily cap, NEVER raise above GEMINI_DAILY_HARD_MAX (40).
     */
    fun setGeminiDailyLimit(limit: Int): Int = synchronized(lock) {
        val clamped = limit.coerceIn(1, GEMINI_DAILY_HARD_MAX)
        store.update { putInt(KEY_GM_USER_LIMIT, clamped) }
        clamped
    }

    /**
     * When enabled, local Gemini daily cap is bypassed and Google's per-model HTTP 429 limits govern usage.
     */
    fun setGeminiProviderEnforced(enabled: Boolean) = synchronized(lock) {
        store.update { putBoolean(KEY_GM_PROVIDER_ENFORCED, enabled) }
    }

    fun isGeminiProviderEnforced(): Boolean = synchronized(lock) {
        store.getBoolean(KEY_GM_PROVIDER_ENFORCED, false)
    }

    fun getGeminiModelCooldownUntilMs(modelId: String): Long = synchronized(lock) {
        val key = modelCooldownKey(modelId)
        store.getLong(key, 0L)
    }

    private fun modelCooldownKey(modelId: String): String =
        KEY_GM_MODEL_COOLDOWN_PREFIX + GeminiModelEligibility.normalizeModelId(modelId)

    /**
     * Atomically reserves one APIHub request slot across ALL endpoints (calendar, news, story, tests).
     */
    fun reserveApiHubCall(): QuotaReservation = synchronized(lock) {
        val state = readApiHubLocked()
        val now = clockMs()
        if (state.stateCorrupted) {
            return QuotaReservation.Denied(
                ProviderErrorKind.QUOTA_EXHAUSTED,
                "APIHub quota state could not be verified. Requests are paused to prevent accidental charges."
            )
        }
        if (state.paymentBlocked402) {
            return QuotaReservation.Denied(
                ProviderErrorKind.PAYMENT_REQUIRED_402,
                "APIHub returned HTTP 402 (payment required). All outbound requests are blocked until you review your account in AI & Data Providers settings."
            )
        }
        if (state.limitReached || state.usedCount >= state.hardLimit) {
            val bufferNote = if (state.hardLimit < APIHUB_MONTHLY_PROVIDER_MAX) {
                " Keeping ${APIHUB_MONTHLY_PROVIDER_MAX - state.hardLimit} requests as safety buffer until next month."
            } else {
                ""
            }
            return QuotaReservation.Denied(
                ProviderErrorKind.QUOTA_EXHAUSTED,
                "Local APIHub monthly cap reached (${state.usedCount}/${state.hardLimit}).$bufferNote"
            )
        }
        if (state.cooldownUntilMs > now) {
            val remain = state.cooldownUntilMs - now
            val mins = ((remain + 59_999L) / 60_000L).coerceAtLeast(1L)
            return QuotaReservation.Denied(
                ProviderErrorKind.COOLDOWN_ACTIVE,
                "APIHub cooldown active after rate limit. Please wait ~${mins} min before retrying.",
                retryAfterMs = remain
            )
        }
        val nextCount = state.usedCount + 1
        store.update {
            putString(KEY_AH_MONTH, state.monthKey)
            putInt(KEY_AH_COUNT, nextCount)
            putLong(KEY_AH_LAST_REQ, now)
            putBoolean(KEY_AH_LIMIT_REACHED, nextCount >= state.hardLimit)
        }
        return QuotaReservation.Allowed
    }

    /**
     * Refunds one reserved APIHub call ONLY when the request never left the device (e.g. offline/DNS failure).
     */
    fun refundApiHubCallOffline() = synchronized(lock) {
        val state = readApiHubLocked()
        if (state.stateCorrupted || state.usedCount <= 0) return
        val nextCount = (state.usedCount - 1).coerceAtLeast(0)
        val serverQuotaReached = store.getBoolean(KEY_AH_LIMIT_REACHED, false) &&
            store.getString(KEY_AH_QUOTA_ERR, "").isNotBlank() &&
            !store.getBoolean(KEY_AH_402_BLOCKED, false)
        store.update {
            putInt(KEY_AH_COUNT, nextCount)
            putBoolean(KEY_AH_LIMIT_REACHED, serverQuotaReached || nextCount >= state.hardLimit)
        }
    }

    fun recordApiHubSuccess() = synchronized(lock) {
        store.update {
            putLong(KEY_AH_LAST_OK, clockMs())
            putString(KEY_AH_LAST_ERR, "")
            putLong(KEY_AH_COOLDOWN_UNTIL, 0L)
        }
    }

    fun recordApiHubError(kind: ProviderErrorKind, message: String, retryAfterMs: Long? = null) = synchronized(lock) {
        val now = clockMs()
        val safeMsg = message.take(240)
        store.update {
            putString(KEY_AH_LAST_ERR, safeMsg)
            when (kind) {
                ProviderErrorKind.PAYMENT_REQUIRED_402 -> {
                    putBoolean(KEY_AH_402_BLOCKED, true)
                    putString(KEY_AH_QUOTA_ERR, "HTTP 402 payment required — hard stop active")
                }
                ProviderErrorKind.QUOTA_EXHAUSTED -> {
                    putBoolean(KEY_AH_LIMIT_REACHED, true)
                    putString(KEY_AH_QUOTA_ERR, safeMsg)
                }
                ProviderErrorKind.RATE_LIMITED_429 -> {
                    val cooldown = (retryAfterMs ?: DEFAULT_RATE_LIMIT_COOLDOWN_MS)
                        .coerceIn(60_000L, MAX_COOLDOWN_MS)
                    putLong(KEY_AH_COOLDOWN_UNTIL, now + cooldown)
                }
                else -> {}
            }
        }
    }

    /**
     * Only callable by explicit user action inside AI & Data Providers settings
     * after they review their APIHub account. Does NOT reset the monthly counter.
     */
    fun acknowledgeApiHub402Block() = synchronized(lock) {
        store.update {
            putBoolean(KEY_AH_402_BLOCKED, false)
            putString(KEY_AH_QUOTA_ERR, "")
        }
    }

    /**
     * Atomically reserves one Google Gemini Free-Tier inference request slot.
     * Rejects any model ID not present in GeminiModelEligibility.VERIFIED_FREE_TIER_SPECS.
     */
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
        // Per-model HTTP 429 cooldown so a rate-limited model never locks out other working free models.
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

    /**
     * Refunds one reserved Gemini call ONLY when the request never left the device (e.g. offline/DNS failure).
     */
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
            putLong(KEY_GM_COOLDOWN_UNTIL, 0L)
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
                } else {
                    putLong(KEY_GM_COOLDOWN_UNTIL, now + cooldown)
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

        private const val KEY_AH_MONTH = "ah_month"
        private const val KEY_AH_COUNT = "ah_count"
        private const val KEY_AH_USER_LIMIT = "ah_user_limit"
        private const val KEY_AH_LAST_REQ = "ah_last_req"
        private const val KEY_AH_LAST_OK = "ah_last_ok"
        private const val KEY_AH_LAST_ERR = "ah_last_err"
        private const val KEY_AH_QUOTA_ERR = "ah_quota_err"
        private const val KEY_AH_LIMIT_REACHED = "ah_limit_reached"
        private const val KEY_AH_402_BLOCKED = "ah_402_blocked"
        private const val KEY_AH_COOLDOWN_UNTIL = "ah_cooldown_until"

        private const val KEY_GM_DAY = "gm_day"
        private const val KEY_GM_COUNT = "gm_count"
        private const val KEY_GM_USER_LIMIT = "gm_user_limit"
        private const val KEY_GM_PROVIDER_ENFORCED = "gm_provider_enforced"
        private const val KEY_GM_MODEL_COOLDOWN_PREFIX = "gm_cd_"
        private const val KEY_GM_LAST_REQ = "gm_last_req"
        private const val KEY_GM_LAST_OK = "gm_last_ok"
        private const val KEY_GM_LAST_MODEL = "gm_last_model"
        private const val KEY_GM_LAST_ERR = "gm_last_err"
        private const val KEY_GM_COOLDOWN_UNTIL = "gm_cooldown_until"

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
