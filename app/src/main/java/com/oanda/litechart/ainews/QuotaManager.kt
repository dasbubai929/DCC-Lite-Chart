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
