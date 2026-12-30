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

data class KeyQuotaState(
    val fingerprint: String,
    val monthKey: String,
    val usedCount: Int,
    val hardLimit: Int,
    val lastRequestMs: Long,
    val lastSuccessMs: Long,
    val lastError: String?,
    val lastQuotaError: String?,
    val limitReached: Boolean,
    val paymentBlocked402: Boolean,
    val authInvalid: Boolean,
    val cooldownUntilMs: Long,
    val stateCorrupted: Boolean
) {
    val remaining: Int get() = (hardLimit - usedCount).coerceAtLeast(0)
    fun isEligible(nowMs: Long): Boolean =
        !stateCorrupted && !paymentBlocked402 && !authInvalid && !limitReached &&
            usedCount < hardLimit && cooldownUntilMs <= nowMs
}

data class ProviderPoolSummary(
    val totalKeys: Int,
    val eligibleKeys: Int,
    val activeKeyIndex: Int, // 0-based index of first eligible key, or -1 if none
    val totalUsed: Int,
    val totalLimit: Int,
    val any402: Boolean,
    val anyCooldown: Boolean,
    val perKeyLimit: Int
)

data class GeminiQuotaState(
    val dayKey: String,
    val usedCount: Int,
    val configuredLimit: Int,
    val hardMax: Int,
    val lastRequestMs: Long,
    val lastSuccessMs: Long,
    val lastModelId: String?,
    val lastError: String?,
    val stateCorrupted: Boolean,
    val providerEnforced: Boolean = false
) {
    val remaining: Int get() = (configuredLimit - usedCount).coerceAtLeast(0)
}

/**
 * Independent local usage counters tracked per canonical model ID.
 * Never reset when API keys change or are removed.
 */
data class ModelUsageStats(
    val modelId: String,
    val dayKey: String,
    val requestsToday: Int,
    val successToday: Int,
    val failedToday: Int,
    val rateLimitErrorsToday: Int,
    val inputTokensToday: Long,
    val outputTokensToday: Long,
    val totalTokensToday: Long,
    val totalRequests: Long,
    val totalSuccess: Long,
    val totalFailed: Long,
    val totalRateLimitErrors: Long,
    val totalInputTokens: Long,
    val totalOutputTokens: Long,
    val totalTokensAllTime: Long,
    val lastRequestMs: Long,
    val lastSuccessMs: Long,
    val lastError: String?,
    val rpmUsedLast60s: Int = 0,
    val tpmUsedLast60s: Long = 0L
)

/**
 * Configurable free-tier limits for a Groq model.
 */
data class GroqRateLimits(
    val rpm: Int = DEFAULT_GROQ_RPM,
    val rpd: Int = DEFAULT_GROQ_RPD,
    val tpm: Long = DEFAULT_GROQ_TPM,
    val tpd: Long = DEFAULT_GROQ_TPD
) {
    companion object {
        const val DEFAULT_GROQ_RPM = 15
        const val DEFAULT_GROQ_RPD = 500
        const val DEFAULT_GROQ_TPM = 8_000L
        const val DEFAULT_GROQ_TPD = 200_000L
    }
}

/**
 * Authoritative rate-limit snapshot reported by Groq HTTP response headers.
 * Stored and displayed SEPARATELY from local estimated usage counters.
 */
data class GroqHeaderSnapshot(
    val modelId: String,
    val remainingRequests: Int? = null,
    val limitRequests: Int? = null,
    val resetRequestsAtMs: Long? = null,
    val remainingTokens: Long? = null,
    val limitTokens: Long? = null,
    val resetTokensAtMs: Long? = null,
    val capturedAtMs: Long = 0L
)

/**
 * Per-key health state for Gemini and Groq multi-key pools (indexed by SHA-256 fingerprint).
 */
data class GatewayKeyState(
    val fingerprint: String,
    val authInvalid: Boolean,
    val paymentBlocked402: Boolean,
    val cooldownUntilMs: Long,
    val lastSuccessMs: Long,
    val lastError: String?
) {
    fun isEligible(nowMs: Long): Boolean =
        !authInvalid && !paymentBlocked402 && cooldownUntilMs <= nowMs
}

sealed class QuotaReservation {
    data object Allowed : QuotaReservation()
    data class Denied(val kind: ProviderErrorKind, val message: String, val retryAfterMs: Long? = null) : QuotaReservation()
}

sealed class PoolKeyReservation {
    data class Allowed(val apiKey: String, val fingerprint: String, val keyIndex: Int) : PoolKeyReservation()
    data class Denied(val kind: ProviderErrorKind, val message: String, val retryAfterMs: Long? = null) : PoolKeyReservation()
}

/**
 * Centralized quota authority for:
 * 1. Investing.com (APIHub): priority-ordered multi-key pool, per-key monthly counter
 * 2. TradingView (APIHub):   priority-ordered multi-key pool, per-key monthly counter
 * 3. Google Gemini API:      single-key daily cap (IST rollover) or provider-enforced
 *
 * Key quota state is indexed by a 12-char SHA-256 fingerprint — raw keys are never stored here.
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

    private fun parseMonthKeyOrNull(key: String): YearMonth? =
        if (!MONTH_KEY_REGEX.matches(key)) null else try { YearMonth.parse(key) } catch (_: Exception) { null }

    private fun parseDayKeyOrNull(key: String): LocalDate? =
        if (!DAY_KEY_REGEX.matches(key)) null else try { LocalDate.parse(key) } catch (_: Exception) { null }

    private fun pk(provider: ApiHubProvider, fp: String, suffix: String): String =
        "pk_${provider.prefix}${fp}_$suffix"

    private fun limitKey(provider: ApiHubProvider): String = "${provider.prefix}user_limit"

    fun getPerKeyMonthlyLimit(provider: ApiHubProvider): Int = synchronized(lock) {
        store.getInt(limitKey(provider), APIHUB_MONTHLY_LIMIT).coerceIn(1, APIHUB_MONTHLY_PROVIDER_MAX)
    }

    fun setProviderMonthlyLimit(provider: ApiHubProvider, limit: Int): Int = synchronized(lock) {
        val clamped = limit.coerceIn(1, APIHUB_MONTHLY_PROVIDER_MAX)
        store.update { putInt(limitKey(provider), clamped) }
        clamped
    }

    private fun readKeyLocked(provider: ApiHubProvider, fp: String, migrateLegacyIfEmpty: Boolean): KeyQuotaState {
        val nowMonth = currentMonthKey()
        val perKeyLimit = store.getInt(limitKey(provider), APIHUB_MONTHLY_LIMIT)
            .coerceIn(1, APIHUB_MONTHLY_PROVIDER_MAX)
        val monthKey = store.getString(pk(provider, fp, "month"), "")
        val rawUsed = store.getInt(pk(provider, fp, "count"), -1)

        // One-time seamless migration of prior single-counter state onto the first key in the pool.
        if (monthKey.isEmpty() && migrateLegacyIfEmpty) {
            val legMonth = store.getString("${provider.prefix}month", "")
            val legCount = store.getInt("${provider.prefix}count", -1)
            val legMigrated = store.getBoolean("${provider.prefix}migrated_pool", false)
            if (!legMigrated && legMonth.isNotEmpty() && legCount >= 0 && parseMonthKeyOrNull(legMonth) != null) {
                val leg402 = store.getBoolean("${provider.prefix}402_blocked", false)
                val legLimReached = store.getBoolean("${provider.prefix}limit_reached", false)
                val legQuotaErr = store.getString("${provider.prefix}quota_err", "")
                val legCd = store.getLong("${provider.prefix}cooldown_until", 0L)
                val legLastOk = store.getLong("${provider.prefix}last_ok", 0L)
                val legLastErr = store.getString("${provider.prefix}last_err", "")
                store.update {
                    putBoolean("${provider.prefix}migrated_pool", true)
                    putString(pk(provider, fp, "month"), legMonth)
                    putInt(pk(provider, fp, "count"), legCount)
                    putBoolean(pk(provider, fp, "402_blocked"), leg402)
                    putBoolean(pk(provider, fp, "limit_reached"), legLimReached)
                    putString(pk(provider, fp, "quota_err"), legQuotaErr)
                    putLong(pk(provider, fp, "cooldown_until"), legCd)
                    putLong(pk(provider, fp, "last_ok"), legLastOk)
                    putString(pk(provider, fp, "last_err"), legLastErr)
                }
                return readKeyLocked(provider, fp, migrateLegacyIfEmpty = false)
            }
        }

        val storedYm = if (monthKey.isNotEmpty()) parseMonthKeyOrNull(monthKey) else null
        val corrupted = (monthKey.isNotEmpty() && storedYm == null) || (monthKey.isNotEmpty() && rawUsed < 0)
        if (corrupted) {
            return KeyQuotaState(
                fingerprint = fp,
                monthKey = monthKey.ifEmpty { nowMonth },
                usedCount = perKeyLimit,
                hardLimit = perKeyLimit,
                lastRequestMs = store.getLong(pk(provider, fp, "last_req"), 0L),
                lastSuccessMs = store.getLong(pk(provider, fp, "last_ok"), 0L),
                lastError = "Quota state corrupted; failing safely",
                lastQuotaError = store.getString(pk(provider, fp, "quota_err"), "").takeIf { it.isNotBlank() },
                limitReached = true,
                paymentBlocked402 = store.getBoolean(pk(provider, fp, "402_blocked"), false),
                authInvalid = store.getBoolean(pk(provider, fp, "auth_invalid"), false),
                cooldownUntilMs = store.getLong(pk(provider, fp, "cooldown_until"), 0L),
                stateCorrupted = true
            )
        }

        val monthRolled = if (storedYm == null) true else YearMonth.parse(nowMonth).isAfter(storedYm)
        if (monthRolled) {
            val keep402 = store.getBoolean(pk(provider, fp, "402_blocked"), false)
            val keepInvalid = store.getBoolean(pk(provider, fp, "auth_invalid"), false)
            store.update {
                putString(pk(provider, fp, "month"), nowMonth)
                putInt(pk(provider, fp, "count"), 0)
                putBoolean(pk(provider, fp, "limit_reached"), false)
                putString(pk(provider, fp, "quota_err"), "")
                putLong(pk(provider, fp, "cooldown_until"), 0L)
                putBoolean(pk(provider, fp, "402_blocked"), keep402)
                putBoolean(pk(provider, fp, "auth_invalid"), keepInvalid)
            }
            return KeyQuotaState(
                fingerprint = fp,
                monthKey = nowMonth,
                usedCount = 0,
                hardLimit = perKeyLimit,
                lastRequestMs = store.getLong(pk(provider, fp, "last_req"), 0L),
                lastSuccessMs = store.getLong(pk(provider, fp, "last_ok"), 0L),
                lastError = store.getString(pk(provider, fp, "last_err"), "").takeIf { it.isNotBlank() },
                lastQuotaError = null,
                limitReached = false,
                paymentBlocked402 = keep402,
                authInvalid = keepInvalid,
                cooldownUntilMs = 0L,
                stateCorrupted = false
            )
        }

        val safeUsed = rawUsed.coerceAtLeast(0)
        val quotaErr = store.getString(pk(provider, fp, "quota_err"), "").takeIf { it.isNotBlank() }
        val serverQuotaReached = store.getBoolean(pk(provider, fp, "limit_reached"), false) &&
            quotaErr != null && !store.getBoolean(pk(provider, fp, "402_blocked"), false)
        return KeyQuotaState(
            fingerprint = fp,
            monthKey = monthKey,
            usedCount = safeUsed,
            hardLimit = perKeyLimit,
            lastRequestMs = store.getLong(pk(provider, fp, "last_req"), 0L),
            lastSuccessMs = store.getLong(pk(provider, fp, "last_ok"), 0L),
            lastError = store.getString(pk(provider, fp, "last_err"), "").takeIf { it.isNotBlank() },
            lastQuotaError = quotaErr,
            limitReached = safeUsed >= perKeyLimit || serverQuotaReached,
            paymentBlocked402 = store.getBoolean(pk(provider, fp, "402_blocked"), false),
            authInvalid = store.getBoolean(pk(provider, fp, "auth_invalid"), false),
            cooldownUntilMs = store.getLong(pk(provider, fp, "cooldown_until"), 0L),
            stateCorrupted = false
        )
    }

    fun getKeyState(provider: ApiHubProvider, rawKey: String, isFirstKey: Boolean = false): KeyQuotaState =
        synchronized(lock) {
            readKeyLocked(provider, SecureKeyStore.keyFingerprint(rawKey), migrateLegacyIfEmpty = isFirstKey)
        }

    fun getPoolSummary(provider: ApiHubProvider, keys: List<String>): ProviderPoolSummary = synchronized(lock) {
        val perKeyLimit = store.getInt(limitKey(provider), APIHUB_MONTHLY_LIMIT)
            .coerceIn(1, APIHUB_MONTHLY_PROVIDER_MAX)
        if (keys.isEmpty()) {
            return@synchronized ProviderPoolSummary(0, 0, -1, 0, perKeyLimit, false, false, perKeyLimit)
        }
        val now = clockMs()
        var eligible = 0
        var activeIdx = -1
        var totalUsed = 0
        var any402 = false
        var anyCd = false
        for (i in keys.indices) {
            val fp = SecureKeyStore.keyFingerprint(keys[i])
            val st = readKeyLocked(provider, fp, migrateLegacyIfEmpty = (i == 0))
            totalUsed += st.usedCount
            if (st.paymentBlocked402) any402 = true
            if (st.cooldownUntilMs > now) anyCd = true
            if (st.isEligible(now)) {
                eligible++
                if (activeIdx < 0) activeIdx = i
            }
        }
        ProviderPoolSummary(
            totalKeys = keys.size,
            eligibleKeys = eligible,
            activeKeyIndex = activeIdx,
            totalUsed = totalUsed,
            totalLimit = keys.size * perKeyLimit,
            any402 = any402,
            anyCooldown = anyCd,
            perKeyLimit = perKeyLimit
        )
    }

    /**
     * Strict priority selection: picks the FIRST key in [keys] not in [excludedFingerprints]
     * that is eligible, and synchronously increments its counter before the request leaves.
     */
    fun reserveNextEligibleKey(
        provider: ApiHubProvider,
        keys: List<String>,
        excludedFingerprints: Set<String> = emptySet()
    ): PoolKeyReservation = synchronized(lock) {
        if (keys.isEmpty()) {
            return@synchronized PoolKeyReservation.Denied(
                ProviderErrorKind.MISSING_KEY,
                "${provider.displayName} API key is not configured. Add it in AI Settings."
            )
        }
        val now = clockMs()
        var saw402 = false
        var sawCooldownRemain = Long.MAX_VALUE
        var sawInvalid = false
        var sawQuota = false

        for (i in keys.indices) {
            val rawKey = keys[i]
            val fp = SecureKeyStore.keyFingerprint(rawKey)
            if (excludedFingerprints.contains(fp)) continue
            val st = readKeyLocked(provider, fp, migrateLegacyIfEmpty = (i == 0))
            when {
                st.stateCorrupted -> sawQuota = true
                st.paymentBlocked402 -> saw402 = true
                st.authInvalid -> sawInvalid = true
                st.limitReached || st.usedCount >= st.hardLimit -> sawQuota = true
                st.cooldownUntilMs > now -> sawCooldownRemain = minOf(sawCooldownRemain, st.cooldownUntilMs - now)
                else -> {
                    val nextCount = st.usedCount + 1
                    store.update {
                        putString(pk(provider, fp, "month"), st.monthKey)
                        putInt(pk(provider, fp, "count"), nextCount)
                        putLong(pk(provider, fp, "last_req"), now)
                        putBoolean(pk(provider, fp, "limit_reached"), nextCount >= st.hardLimit)
                    }
                    return@synchronized PoolKeyReservation.Allowed(rawKey, fp, i)
                }
            }
        }

        return@synchronized when {
            sawCooldownRemain < Long.MAX_VALUE -> {
                val mins = ((sawCooldownRemain + 59_999L) / 60_000L).coerceAtLeast(1L)
                PoolKeyReservation.Denied(
                    ProviderErrorKind.COOLDOWN_ACTIVE,
                    "All available ${provider.displayName} keys are cooling down after HTTP 429 (~${mins}m).",
                    retryAfterMs = sawCooldownRemain
                )
            }
            saw402 && !sawQuota -> PoolKeyReservation.Denied(
                ProviderErrorKind.PAYMENT_REQUIRED_402,
                "All ${provider.displayName} keys returned HTTP 402 (payment required). Hard stop active."
            )
            sawInvalid && !sawQuota -> PoolKeyReservation.Denied(
                ProviderErrorKind.INVALID_KEY,
                "All ${provider.displayName} keys failed authentication (HTTP 401). Update them in AI Settings."
            )
            else -> PoolKeyReservation.Denied(
                ProviderErrorKind.QUOTA_EXHAUSTED,
                "All ${keys.size} ${provider.displayName} key(s) reached their monthly cap or are blocked."
            )
        }
    }

    /**
     * Reserves a single specific key (used by per-key Test button, ignoring pool failover).
     */
    fun reserveSpecificKey(provider: ApiHubProvider, rawKey: String, isFirstKey: Boolean = false): PoolKeyReservation =
        synchronized(lock) {
            val fp = SecureKeyStore.keyFingerprint(rawKey)
            val now = clockMs()
            val st = readKeyLocked(provider, fp, migrateLegacyIfEmpty = isFirstKey)
            when {
                st.stateCorrupted -> PoolKeyReservation.Denied(ProviderErrorKind.QUOTA_EXHAUSTED, "Key quota state corrupted.")
                st.paymentBlocked402 -> PoolKeyReservation.Denied(ProviderErrorKind.PAYMENT_REQUIRED_402, "This key is blocked (HTTP 402). Clear block after reviewing account.")
                st.limitReached || st.usedCount >= st.hardLimit -> PoolKeyReservation.Denied(ProviderErrorKind.QUOTA_EXHAUSTED, "This key reached its monthly cap (${st.usedCount}/${st.hardLimit}).")
                st.cooldownUntilMs > now -> {
                    val mins = ((st.cooldownUntilMs - now + 59_999L) / 60_000L).coerceAtLeast(1L)
                    PoolKeyReservation.Denied(ProviderErrorKind.COOLDOWN_ACTIVE, "This key is cooling down (~${mins}m).", st.cooldownUntilMs - now)
                }
                else -> {
                    val nextCount = st.usedCount + 1
                    store.update {
                        putString(pk(provider, fp, "month"), st.monthKey)
                        putInt(pk(provider, fp, "count"), nextCount)
                        putLong(pk(provider, fp, "last_req"), now)
                        putBoolean(pk(provider, fp, "limit_reached"), nextCount >= st.hardLimit)
                        // Testing explicitly clears a previous auth-invalid flag.
                        putBoolean(pk(provider, fp, "auth_invalid"), false)
                    }
                    PoolKeyReservation.Allowed(rawKey, fp, 0)
                }
            }
        }

    fun refundKeyCallOffline(provider: ApiHubProvider, fp: String) = synchronized(lock) {
        val st = readKeyLocked(provider, fp, migrateLegacyIfEmpty = false)
        if (st.stateCorrupted || st.usedCount <= 0) return
        val nextCount = (st.usedCount - 1).coerceAtLeast(0)
        val serverQuotaReached = store.getBoolean(pk(provider, fp, "limit_reached"), false) &&
            store.getString(pk(provider, fp, "quota_err"), "").isNotBlank() &&
            !store.getBoolean(pk(provider, fp, "402_blocked"), false)
        store.update {
            putInt(pk(provider, fp, "count"), nextCount)
            putBoolean(pk(provider, fp, "limit_reached"), serverQuotaReached || nextCount >= st.hardLimit)
        }
    }

    fun recordKeySuccess(provider: ApiHubProvider, fp: String) = synchronized(lock) {
        store.update {
            putLong(pk(provider, fp, "last_ok"), clockMs())
            putString(pk(provider, fp, "last_err"), "")
            putLong(pk(provider, fp, "cooldown_until"), 0L)
            putBoolean(pk(provider, fp, "auth_invalid"), false)
        }
    }

    fun recordKeyError(
        provider: ApiHubProvider,
        fp: String,
        kind: ProviderErrorKind,
        message: String,
        retryAfterMs: Long? = null
    ) = synchronized(lock) {
        val now = clockMs()
        val safeMsg = message.take(240)
        store.update {
            putString(pk(provider, fp, "last_err"), safeMsg)
            when (kind) {
                ProviderErrorKind.PAYMENT_REQUIRED_402 -> {
                    putBoolean(pk(provider, fp, "402_blocked"), true)
                    putString(pk(provider, fp, "quota_err"), "HTTP 402 payment required — hard stop active")
                }
                ProviderErrorKind.INVALID_KEY -> {
                    putBoolean(pk(provider, fp, "auth_invalid"), true)
                    putString(pk(provider, fp, "quota_err"), "HTTP 401 authentication failed")
                }
                ProviderErrorKind.QUOTA_EXHAUSTED -> {
                    putBoolean(pk(provider, fp, "limit_reached"), true)
                    putString(pk(provider, fp, "quota_err"), safeMsg)
                }
                ProviderErrorKind.RATE_LIMITED_429 -> {
                    val cooldown = (retryAfterMs ?: DEFAULT_RATE_LIMIT_COOLDOWN_MS)
                        .coerceIn(60_000L, MAX_COOLDOWN_MS)
                    putLong(pk(provider, fp, "cooldown_until"), now + cooldown)
                }
                else -> {}
            }
        }
    }

    fun acknowledgeKey402Block(provider: ApiHubProvider, fp: String) = synchronized(lock) {
        store.update {
            putBoolean(pk(provider, fp, "402_blocked"), false)
            putString(pk(provider, fp, "quota_err"), "")
        }
    }

    // ---------------- Gemini Quota (Single Key) ----------------

    private fun readGeminiLocked(): GeminiQuotaState {
        val nowDay = currentDayKey()
        val storedDay = store.getString(KEY_GM_DAY, "")
        val rawUsed = store.getInt(KEY_GM_COUNT, -1)
        val userLimit = store.getInt(KEY_GM_USER_LIMIT, GEMINI_DAILY_HARD_MAX)
            .coerceIn(1, GEMINI_DAILY_HARD_MAX)
        val providerEnforced = store.getBoolean(KEY_GM_PROVIDER_ENFORCED, false)
        val storedLd = if (storedDay.isNotEmpty()) parseDayKeyOrNull(storedDay) else null
        val corrupted = (storedDay.isNotEmpty() && storedLd == null) || (storedDay.isNotEmpty() && rawUsed < 0)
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
                stateCorrupted = true,
                providerEnforced = providerEnforced
            )
        }
        val dayRolled = if (storedLd == null) true else LocalDate.parse(nowDay).isAfter(storedLd)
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
                stateCorrupted = false,
                providerEnforced = providerEnforced
            )
        }
        return GeminiQuotaState(
            dayKey = storedDay,
            usedCount = rawUsed.coerceAtLeast(0),
            configuredLimit = userLimit,
            hardMax = GEMINI_DAILY_HARD_MAX,
            lastRequestMs = store.getLong(KEY_GM_LAST_REQ, 0L),
            lastSuccessMs = store.getLong(KEY_GM_LAST_OK, 0L),
            lastModelId = store.getString(KEY_GM_LAST_MODEL, "").takeIf { it.isNotBlank() },
            lastError = store.getString(KEY_GM_LAST_ERR, "").takeIf { it.isNotBlank() },
            stateCorrupted = false,
            providerEnforced = providerEnforced
        )
    }

    fun getGeminiState(): GeminiQuotaState = synchronized(lock) { readGeminiLocked() }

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
                putLong(mu(spec.id, "cooldown_until"), 0L)
            }
        }
    }

    private fun modelCooldownKey(modelId: String): String =
        KEY_GM_MODEL_COOLDOWN_PREFIX + GeminiModelEligibility.normalizeModelId(modelId)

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
                "AI quota state could not be verified. Requests are paused."
            )
        }
        if (!state.providerEnforced && state.usedCount >= state.configuredLimit) {
            return QuotaReservation.Denied(
                ProviderErrorKind.QUOTA_EXHAUSTED,
                "Daily AI request cap reached (${state.usedCount}/${state.configuredLimit} IST)."
            )
        }
        val modelCd = store.getLong(modelCooldownKey(normalized), 0L)
        if (modelCd > now) {
            val remain = modelCd - now
            val secs = ((remain + 999L) / 1_000L).coerceAtLeast(1L)
            return QuotaReservation.Denied(
                ProviderErrorKind.COOLDOWN_ACTIVE,
                "Rate-limit cooldown active for $normalized (~${secs}s).",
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

    // ---------------- Independent Per-Model Usage Tracking & Groq Limits ----------------

    private data class RollingTokenEntry(val reservationId: Long, val timestampMs: Long, var tokens: Long)
    private val rollingMinuteEvents = HashMap<String, ArrayDeque<RollingTokenEntry>>()
    private var nextReservationId = 1L

    private fun safeModelKey(modelId: String): String =
        AiGatewayModels.normalizeModelId(modelId).replace(Regex("[^a-z0-9]+"), "_")

    private fun mu(modelId: String, suffix: String): String = "mu_${safeModelKey(modelId)}_$suffix"
    private fun gk(provider: GatewayProvider, fp: String, suffix: String): String =
        "gk_${provider.name.lowercase(java.util.Locale.US)}_${fp}_$suffix"

    private fun pruneMinuteWindowLocked(normModel: String, nowMs: Long): ArrayDeque<RollingTokenEntry> {
        val q = rollingMinuteEvents.getOrPut(normModel) { ArrayDeque() }
        val cutoff = nowMs - 60_000L
        while (q.isNotEmpty() && q.first().timestampMs <= cutoff) {
            q.removeFirst()
        }
        return q
    }

    private fun ensureModelUsageDayLocked(modelId: String): String {
        val nowDay = currentDayKey()
        val storedDay = store.getString(mu(modelId, "day"), "")
        if (storedDay.isEmpty() || parseDayKeyOrNull(storedDay) == null || storedDay != nowDay) {
            val isNewer = storedDay.isEmpty() || parseDayKeyOrNull(storedDay)?.let {
                LocalDate.parse(nowDay).isAfter(it)
            } ?: true
            if (isNewer) {
                store.update {
                    putString(mu(modelId, "day"), nowDay)
                    putInt(mu(modelId, "req_d"), 0)
                    putInt(mu(modelId, "ok_d"), 0)
                    putInt(mu(modelId, "fail_d"), 0)
                    putInt(mu(modelId, "rl_d"), 0)
                    putLong(mu(modelId, "in_d"), 0L)
                    putLong(mu(modelId, "out_d"), 0L)
                    putLong(mu(modelId, "tot_d"), 0L)
                }
                return nowDay
            }
        }
        return storedDay.ifEmpty { nowDay }
    }

    fun getModelUsage(modelId: String): ModelUsageStats = synchronized(lock) {
        val norm = AiGatewayModels.normalizeModelId(modelId)
        val day = ensureModelUsageDayLocked(norm)
        val now = clockMs()
        val q = pruneMinuteWindowLocked(norm, now)
        val rpm60 = q.size
        val tpm60 = q.sumOf { it.tokens }
        ModelUsageStats(
            modelId = norm,
            dayKey = day,
            requestsToday = store.getInt(mu(norm, "req_d"), 0).coerceAtLeast(0),
            successToday = store.getInt(mu(norm, "ok_d"), 0).coerceAtLeast(0),
            failedToday = store.getInt(mu(norm, "fail_d"), 0).coerceAtLeast(0),
            rateLimitErrorsToday = store.getInt(mu(norm, "rl_d"), 0).coerceAtLeast(0),
            inputTokensToday = store.getLong(mu(norm, "in_d"), 0L).coerceAtLeast(0L),
            outputTokensToday = store.getLong(mu(norm, "out_d"), 0L).coerceAtLeast(0L),
            totalTokensToday = store.getLong(mu(norm, "tot_d"), 0L).coerceAtLeast(0L),
            totalRequests = store.getLong(mu(norm, "req_all"), 0L).coerceAtLeast(0L),
            totalSuccess = store.getLong(mu(norm, "ok_all"), 0L).coerceAtLeast(0L),
            totalFailed = store.getLong(mu(norm, "fail_all"), 0L).coerceAtLeast(0L),
            totalRateLimitErrors = store.getLong(mu(norm, "rl_all"), 0L).coerceAtLeast(0L),
            totalInputTokens = store.getLong(mu(norm, "in_all"), 0L).coerceAtLeast(0L),
            totalOutputTokens = store.getLong(mu(norm, "out_all"), 0L).coerceAtLeast(0L),
            totalTokensAllTime = store.getLong(mu(norm, "tot_all"), 0L).coerceAtLeast(0L),
            lastRequestMs = store.getLong(mu(norm, "last_req"), 0L),
            lastSuccessMs = store.getLong(mu(norm, "last_ok"), 0L),
            lastError = store.getString(mu(norm, "last_err"), "").takeIf { it.isNotBlank() },
            rpmUsedLast60s = rpm60,
            tpmUsedLast60s = tpm60
        )
    }

    fun recordModelRequestStart(modelId: String, estimatedInputTokens: Int = 0): Long = synchronized(lock) {
        val norm = AiGatewayModels.normalizeModelId(modelId)
        val day = ensureModelUsageDayLocked(norm)
        val now = clockMs()
        val resId = nextReservationId++
        val reqD = store.getInt(mu(norm, "req_d"), 0).coerceAtLeast(0) + 1
        val reqAll = store.getLong(mu(norm, "req_all"), 0L).coerceAtLeast(0L) + 1L
        pruneMinuteWindowLocked(norm, now).addLast(
            RollingTokenEntry(resId, now, estimatedInputTokens.coerceAtLeast(0).toLong())
        )
        store.update {
            putString(mu(norm, "day"), day)
            putInt(mu(norm, "req_d"), reqD)
            putLong(mu(norm, "req_all"), reqAll)
            putLong(mu(norm, "last_req"), now)
        }
        resId
    }

    fun recordModelSuccess(
        modelId: String,
        inputTokens: Int?,
        outputTokens: Int?,
        totalTokens: Int?,
        reservationId: Long? = null
    ) = synchronized(lock) {
        val norm = AiGatewayModels.normalizeModelId(modelId)
        val day = ensureModelUsageDayLocked(norm)
        val now = clockMs()
        val inTok = (inputTokens ?: 0).coerceAtLeast(0).toLong()
        val outTok = (outputTokens ?: 0).coerceAtLeast(0).toLong()
        val totTok = (totalTokens ?: (inTok + outTok).toInt()).coerceAtLeast(0).toLong()

        val okD = store.getInt(mu(norm, "ok_d"), 0).coerceAtLeast(0) + 1
        val okAll = store.getLong(mu(norm, "ok_all"), 0L).coerceAtLeast(0L) + 1L
        val inD = store.getLong(mu(norm, "in_d"), 0L).coerceAtLeast(0L) + inTok
        val outD = store.getLong(mu(norm, "out_d"), 0L).coerceAtLeast(0L) + outTok
        val totD = store.getLong(mu(norm, "tot_d"), 0L).coerceAtLeast(0L) + totTok
        val inAll = store.getLong(mu(norm, "in_all"), 0L).coerceAtLeast(0L) + inTok
        val outAll = store.getLong(mu(norm, "out_all"), 0L).coerceAtLeast(0L) + outTok
        val totAll = store.getLong(mu(norm, "tot_all"), 0L).coerceAtLeast(0L) + totTok

        // Update this request's own rolling-window entry with actual total tokens (race-free).
        val q = pruneMinuteWindowLocked(norm, now)
        if (totTok > 0L && q.isNotEmpty()) {
            val match = if (reservationId != null) q.lastOrNull { it.reservationId == reservationId } else q.lastOrNull()
            if (match != null) match.tokens = totTok
        }

        store.update {
            putString(mu(norm, "day"), day)
            putInt(mu(norm, "ok_d"), okD)
            putLong(mu(norm, "ok_all"), okAll)
            putLong(mu(norm, "in_d"), inD)
            putLong(mu(norm, "out_d"), outD)
            putLong(mu(norm, "tot_d"), totD)
            putLong(mu(norm, "in_all"), inAll)
            putLong(mu(norm, "out_all"), outAll)
            putLong(mu(norm, "tot_all"), totAll)
            putLong(mu(norm, "last_ok"), now)
            putString(mu(norm, "last_err"), "")
            putLong(mu(norm, "cooldown_until"), 0L)
        }
    }

    fun recordModelFailure(
        modelId: String,
        kind: ProviderErrorKind,
        message: String,
        retryAfterMs: Long? = null,
        suppressCooldown: Boolean = false
    ) = synchronized(lock) {
        val norm = AiGatewayModels.normalizeModelId(modelId)
        val day = ensureModelUsageDayLocked(norm)
        val now = clockMs()
        val failD = store.getInt(mu(norm, "fail_d"), 0).coerceAtLeast(0) + 1
        val failAll = store.getLong(mu(norm, "fail_all"), 0L).coerceAtLeast(0L) + 1L
        val isRl = kind == ProviderErrorKind.RATE_LIMITED_429
        val rlD = store.getInt(mu(norm, "rl_d"), 0).coerceAtLeast(0) + if (isRl) 1 else 0
        val rlAll = store.getLong(mu(norm, "rl_all"), 0L).coerceAtLeast(0L) + if (isRl) 1L else 0L
        store.update {
            putString(mu(norm, "day"), day)
            putInt(mu(norm, "fail_d"), failD)
            putLong(mu(norm, "fail_all"), failAll)
            putInt(mu(norm, "rl_d"), rlD)
            putLong(mu(norm, "rl_all"), rlAll)
            putString(mu(norm, "last_err"), message.take(240))
            if (isRl && !suppressCooldown) {
                val cooldown = (retryAfterMs ?: DEFAULT_AI_COOLDOWN_MS)
                    .coerceIn(5_000L, MAX_COOLDOWN_MS)
                putLong(mu(norm, "cooldown_until"), now + cooldown)
            }
        }
    }

    fun getModelCooldownUntilMs(modelId: String): Long = synchronized(lock) {
        val norm = AiGatewayModels.normalizeModelId(modelId)
        maxOf(
            store.getLong(mu(norm, "cooldown_until"), 0L),
            if (!AiGatewayModels.isGroqModel(norm)) store.getLong(modelCooldownKey(norm), 0L) else 0L
        )
    }

    // ---------------- Groq Configurable Limits & Authoritative Header Snapshots ----------------

    fun getGroqLimits(modelId: String): GroqRateLimits = synchronized(lock) {
        val norm = AiGatewayModels.normalizeModelId(modelId)
        GroqRateLimits(
            rpm = store.getInt(mu(norm, "lim_rpm"), GroqRateLimits.DEFAULT_GROQ_RPM).coerceIn(1, 5000),
            rpd = store.getInt(mu(norm, "lim_rpd"), GroqRateLimits.DEFAULT_GROQ_RPD).coerceIn(1, 100_000),
            tpm = store.getLong(mu(norm, "lim_tpm"), GroqRateLimits.DEFAULT_GROQ_TPM).coerceIn(500L, 2_000_000L),
            tpd = store.getLong(mu(norm, "lim_tpd"), GroqRateLimits.DEFAULT_GROQ_TPD).coerceIn(1_000L, 50_000_000L)
        )
    }

    fun setGroqLimits(modelId: String, limits: GroqRateLimits) = synchronized(lock) {
        val norm = AiGatewayModels.normalizeModelId(modelId)
        store.update {
            putInt(mu(norm, "lim_rpm"), limits.rpm.coerceIn(1, 5000))
            putInt(mu(norm, "lim_rpd"), limits.rpd.coerceIn(1, 100_000))
            putLong(mu(norm, "lim_tpm"), limits.tpm.coerceIn(500L, 2_000_000L))
            putLong(mu(norm, "lim_tpd"), limits.tpd.coerceIn(1_000L, 50_000_000L))
        }
    }

    fun saveGroqHeaderSnapshot(snapshot: GroqHeaderSnapshot) = synchronized(lock) {
        val norm = AiGatewayModels.normalizeModelId(snapshot.modelId)
        val ts = snapshot.capturedAtMs.takeIf { it > 0L } ?: clockMs()
        store.update {
            putLong(mu(norm, "hdr_ts"), ts)
            snapshot.remainingRequests?.let { putInt(mu(norm, "hdr_rem_req"), it.coerceAtLeast(0)) }
            snapshot.limitRequests?.let { putInt(mu(norm, "hdr_lim_req"), it.coerceAtLeast(0)) }
            snapshot.resetRequestsAtMs?.let { putLong(mu(norm, "hdr_rst_req"), it) }
            snapshot.remainingTokens?.let { putLong(mu(norm, "hdr_rem_tok"), it.coerceAtLeast(0L)) }
            snapshot.limitTokens?.let { putLong(mu(norm, "hdr_lim_tok"), it.coerceAtLeast(0L)) }
            snapshot.resetTokensAtMs?.let { putLong(mu(norm, "hdr_rst_tok"), it) }
        }
    }

    fun getGroqHeaderSnapshot(modelId: String): GroqHeaderSnapshot? = synchronized(lock) {
        val norm = AiGatewayModels.normalizeModelId(modelId)
        val ts = store.getLong(mu(norm, "hdr_ts"), 0L)
        if (ts <= 0L) return@synchronized null
        GroqHeaderSnapshot(
            modelId = norm,
            remainingRequests = store.getInt(mu(norm, "hdr_rem_req"), -1).takeIf { it >= 0 },
            limitRequests = store.getInt(mu(norm, "hdr_lim_req"), -1).takeIf { it >= 0 },
            resetRequestsAtMs = store.getLong(mu(norm, "hdr_rst_req"), 0L).takeIf { it > 0L },
            remainingTokens = store.getLong(mu(norm, "hdr_rem_tok"), -1L).takeIf { it >= 0L },
            limitTokens = store.getLong(mu(norm, "hdr_lim_tok"), -1L).takeIf { it >= 0L },
            resetTokensAtMs = store.getLong(mu(norm, "hdr_rst_tok"), 0L).takeIf { it > 0L },
            capturedAtMs = ts
        )
    }

    /**
     * Checks local configured limits + rolling 60s window + active cooldown + authoritative
     * Groq header snapshot before allowing a Groq request to leave the device.
     */
    fun checkAndReserveGroqCall(
        modelId: String,
        estimatedInputTokens: Int,
        estimatedOutputTokens: Int = 0,
        skipModelCooldown: Boolean = false
    ): QuotaReservation = checkAndReserveGroqCallTracked(
        modelId = modelId,
        estimatedInputTokens = estimatedInputTokens,
        estimatedOutputTokens = estimatedOutputTokens,
        skipModelCooldown = skipModelCooldown
    ).first

    fun checkAndReserveGroqCallTracked(
        modelId: String,
        estimatedInputTokens: Int,
        estimatedOutputTokens: Int = 0,
        skipModelCooldown: Boolean = false
    ): Pair<QuotaReservation, Long?> = synchronized(lock) {
        val norm = AiGatewayModels.normalizeModelId(modelId)
        if (!AiGatewayModels.isGroqModel(norm)) {
            return@synchronized QuotaReservation.Denied(
                ProviderErrorKind.BLOCKED_POLICY,
                "Model '$norm' is not a configured Groq model."
            ) to null
        }
        val now = clockMs()
        if (!skipModelCooldown) {
            val cd = store.getLong(mu(norm, "cooldown_until"), 0L)
            if (cd > now) {
                val remain = cd - now
                val secs = ((remain + 999L) / 1_000L).coerceAtLeast(1L)
                return@synchronized QuotaReservation.Denied(
                    ProviderErrorKind.COOLDOWN_ACTIVE,
                    "Groq cooldown active for ${AiGatewayModels.displayNameFor(norm)} (~${secs}s).",
                    retryAfterMs = remain
                ) to null
            }
        }
        val day = ensureModelUsageDayLocked(norm)
        val limits = getGroqLimits(norm)
        val rpdUsed = store.getInt(mu(norm, "req_d"), 0).coerceAtLeast(0)
        val tpdUsed = store.getLong(mu(norm, "tot_d"), 0L).coerceAtLeast(0L)
        val estIn = estimatedInputTokens.coerceAtLeast(1).toLong()
        val estOutReserve = (estimatedOutputTokens.coerceAtLeast(0).toLong() / 2L).coerceAtMost(600L)
        val estTok = estIn + estOutReserve

        if (rpdUsed >= limits.rpd) {
            return@synchronized QuotaReservation.Denied(
                ProviderErrorKind.QUOTA_EXHAUSTED,
                "${AiGatewayModels.displayNameFor(norm)} daily request cap reached ($rpdUsed/${limits.rpd})."
            ) to null
        }
        if (tpdUsed + estIn > limits.tpd) {
            return@synchronized QuotaReservation.Denied(
                ProviderErrorKind.QUOTA_EXHAUSTED,
                "${AiGatewayModels.displayNameFor(norm)} daily token cap reached ($tpdUsed/${limits.tpd})."
            ) to null
        }

        val q = pruneMinuteWindowLocked(norm, now)
        if (q.size >= limits.rpm) {
            val firstTs = q.firstOrNull()?.timestampMs
            val waitMs = if (firstTs != null) ((firstTs + 60_000L) - now).coerceAtLeast(1_000L) else 60_000L
            return@synchronized QuotaReservation.Denied(
                ProviderErrorKind.RATE_LIMITED_429,
                "${AiGatewayModels.displayNameFor(norm)} local RPM limit reached (${q.size}/${limits.rpm}). Wait ~${(waitMs + 999L) / 1_000L}s.",
                retryAfterMs = waitMs
            ) to null
        }
        val tpmUsed = q.sumOf { it.tokens }
        if (tpmUsed + estTok > limits.tpm) {
            val firstTs = q.firstOrNull()?.timestampMs
            if (firstTs == null) {
                return@synchronized QuotaReservation.Denied(
                    ProviderErrorKind.CONTEXT_TOO_LARGE,
                    "Prompt (~$estTok tok) exceeds ${AiGatewayModels.displayNameFor(norm)}'s configured TPM limit (${limits.tpm}). Raise TPM in Settings or shorten prompt."
                ) to null
            }
            val waitMs = ((firstTs + 60_000L) - now).coerceAtLeast(1_000L)
            return@synchronized QuotaReservation.Denied(
                ProviderErrorKind.RATE_LIMITED_429,
                "${AiGatewayModels.displayNameFor(norm)} local TPM limit reached (${tpmUsed}/${limits.tpm}). Wait ~${(waitMs + 999L) / 1_000L}s.",
                retryAfterMs = waitMs
            ) to null
        }

        // Also honour authoritative Groq server-reported remaining counters when still inside their reset window.
        val snap = getGroqHeaderSnapshot(norm)
        if (snap != null && !skipModelCooldown) {
            if (snap.remainingRequests == 0 && (snap.resetRequestsAtMs ?: 0L) > now) {
                val waitMs = ((snap.resetRequestsAtMs ?: now) - now).coerceAtLeast(1_000L)
                return@synchronized QuotaReservation.Denied(
                    ProviderErrorKind.RATE_LIMITED_429,
                    "Groq reported 0 requests remaining for ${AiGatewayModels.displayNameFor(norm)}.",
                    retryAfterMs = waitMs
                ) to null
            }
            if (snap.remainingTokens != null && snap.remainingTokens < estIn && (snap.resetTokensAtMs ?: 0L) > now) {
                val waitMs = ((snap.resetTokensAtMs ?: now) - now).coerceAtLeast(1_000L)
                return@synchronized QuotaReservation.Denied(
                    ProviderErrorKind.RATE_LIMITED_429,
                    "Groq reported ${snap.remainingTokens} tokens remaining for ${AiGatewayModels.displayNameFor(norm)} (need ~$estIn).",
                    retryAfterMs = waitMs
                ) to null
            }
        }

        // Reserve synchronously with unique reservation ID so concurrent calls cannot race.
        val resId = nextReservationId++
        q.addLast(RollingTokenEntry(resId, now, estIn))
        val nextReqD = rpdUsed + 1
        val nextReqAll = store.getLong(mu(norm, "req_all"), 0L).coerceAtLeast(0L) + 1L
        store.update {
            putString(mu(norm, "day"), day)
            putInt(mu(norm, "req_d"), nextReqD)
            putLong(mu(norm, "req_all"), nextReqAll)
            putLong(mu(norm, "last_req"), now)
        }
        QuotaReservation.Allowed to resId
    }

    // ---------------- Gemini & Groq Multi-Key Pool Health ----------------

    fun getGatewayKeyState(provider: GatewayProvider, rawKey: String): GatewayKeyState = synchronized(lock) {
        val fp = SecureKeyStore.keyFingerprint(rawKey)
        GatewayKeyState(
            fingerprint = fp,
            authInvalid = store.getBoolean(gk(provider, fp, "auth_invalid"), false),
            paymentBlocked402 = store.getBoolean(gk(provider, fp, "402_blocked"), false),
            cooldownUntilMs = store.getLong(gk(provider, fp, "cooldown_until"), 0L),
            lastSuccessMs = store.getLong(gk(provider, fp, "last_ok"), 0L),
            lastError = store.getString(gk(provider, fp, "last_err"), "").takeIf { it.isNotBlank() }
        )
    }

    fun selectNextEligibleGatewayKey(
        provider: GatewayProvider,
        keys: List<String>,
        excludedFingerprints: Set<String> = emptySet()
    ): PoolKeyReservation = synchronized(lock) {
        if (keys.isEmpty()) {
            return@synchronized PoolKeyReservation.Denied(
                ProviderErrorKind.MISSING_KEY,
                "${provider.displayName} API key is not configured. Add it in AI Settings."
            )
        }
        val now = clockMs()
        var saw402 = false
        var sawInvalid = false
        var sawCooldownRemain = Long.MAX_VALUE
        for (i in keys.indices) {
            val raw = keys[i]
            val fp = SecureKeyStore.keyFingerprint(raw)
            if (excludedFingerprints.contains(fp)) continue
            val st = getGatewayKeyState(provider, raw)
            when {
                st.paymentBlocked402 -> saw402 = true
                st.authInvalid -> sawInvalid = true
                st.cooldownUntilMs > now -> sawCooldownRemain = minOf(sawCooldownRemain, st.cooldownUntilMs - now)
                else -> return@synchronized PoolKeyReservation.Allowed(raw, fp, i)
            }
        }
        when {
            saw402 -> PoolKeyReservation.Denied(
                ProviderErrorKind.PAYMENT_REQUIRED_402,
                "${provider.displayName} returned HTTP 402 (payment required). Stopped immediately."
            )
            sawInvalid -> PoolKeyReservation.Denied(
                ProviderErrorKind.INVALID_KEY,
                "${provider.displayName} authentication failed (HTTP 401/403). Update your API key in AI Settings."
            )
            sawCooldownRemain < Long.MAX_VALUE -> {
                val secs = ((sawCooldownRemain + 999L) / 1_000L).coerceAtLeast(1L)
                PoolKeyReservation.Denied(
                    ProviderErrorKind.COOLDOWN_ACTIVE,
                    "All ${provider.displayName} keys are cooling down (~${secs}s).",
                    retryAfterMs = sawCooldownRemain
                )
            }
            else -> PoolKeyReservation.Denied(
                ProviderErrorKind.MISSING_KEY,
                "No eligible ${provider.displayName} API key available."
            )
        }
    }

    fun recordGatewayKeySuccess(provider: GatewayProvider, rawKey: String) = synchronized(lock) {
        val fp = SecureKeyStore.keyFingerprint(rawKey)
        store.update {
            putBoolean(gk(provider, fp, "auth_invalid"), false)
            putLong(gk(provider, fp, "cooldown_until"), 0L)
            putLong(gk(provider, fp, "last_ok"), clockMs())
            putString(gk(provider, fp, "last_err"), "")
        }
    }

    fun recordGatewayKeyError(
        provider: GatewayProvider,
        rawKey: String,
        kind: ProviderErrorKind,
        message: String,
        retryAfterMs: Long? = null
    ) = synchronized(lock) {
        val fp = SecureKeyStore.keyFingerprint(rawKey)
        val now = clockMs()
        store.update {
            putString(gk(provider, fp, "last_err"), message.take(240))
            when (kind) {
                ProviderErrorKind.INVALID_KEY -> putBoolean(gk(provider, fp, "auth_invalid"), true)
                ProviderErrorKind.PAYMENT_REQUIRED_402 -> putBoolean(gk(provider, fp, "402_blocked"), true)
                ProviderErrorKind.RATE_LIMITED_429 -> {
                    val cd = (retryAfterMs ?: DEFAULT_AI_COOLDOWN_MS).coerceIn(5_000L, MAX_COOLDOWN_MS)
                    putLong(gk(provider, fp, "cooldown_until"), now + cd)
                }
                else -> {}
            }
        }
    }

    fun clearGatewayKeyAuthFlag(provider: GatewayProvider, rawKey: String) = synchronized(lock) {
        val fp = SecureKeyStore.keyFingerprint(rawKey)
        store.update {
            putBoolean(gk(provider, fp, "auth_invalid"), false)
            putString(gk(provider, fp, "last_err"), "")
        }
    }

    fun acknowledgeGatewayKey402(provider: GatewayProvider, rawKey: String) = synchronized(lock) {
        val fp = SecureKeyStore.keyFingerprint(rawKey)
        store.update {
            putBoolean(gk(provider, fp, "402_blocked"), false)
            putString(gk(provider, fp, "last_err"), "")
        }
    }

    companion object {
        const val PREFS_NAME = "dcc_ai_quota_prefs"
        const val APIHUB_MONTHLY_LIMIT = 80
        const val APIHUB_MONTHLY_PROVIDER_MAX = 100
        const val GEMINI_DAILY_HARD_MAX = 40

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
