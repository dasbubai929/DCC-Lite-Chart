package com.oanda.litechart.ainews

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

private class InMemoryQuotaStore : QuotaStore {
    private val map = HashMap<String, Any>()
    override fun getString(key: String, default: String): String = map[key] as? String ?: default
    override fun getInt(key: String, default: Int): Int = map[key] as? Int ?: default
    override fun getLong(key: String, default: Long): Long = map[key] as? Long ?: default
    override fun getBoolean(key: String, default: Boolean): Boolean = map[key] as? Boolean ?: default
    override fun update(block: QuotaStoreEditor.() -> Unit) {
        val editor = object : QuotaStoreEditor {
            override fun putString(key: String, value: String) { map[key] = value }
            override fun putInt(key: String, value: Int) { map[key] = value }
            override fun putLong(key: String, value: Long) { map[key] = value }
            override fun putBoolean(key: String, value: Boolean) { map[key] = value }
        }
        editor.block()
    }
    fun putRawString(k: String, v: String) { map[k] = v }
    fun putRawInt(k: String, v: Int) { map[k] = v }
}

private class InMemoryKeyValueStore : KeyValueStore {
    private val map = HashMap<String, String>()
    override fun getString(key: String): String? = map[key]
    override fun putString(key: String, value: String) { map[key] = value }
    override fun remove(key: String) { map.remove(key) }
    fun rawValue(key: String): String? = map[key]
}

private class TestCipher : KeyCipher {
    override fun encrypt(plainText: String): String = "ENC:" + plainText.reversed()
    override fun decrypt(encoded: String): String? =
        if (encoded.startsWith("ENC:")) encoded.removePrefix("ENC:").reversed() else null
}

class QuotaManagerTest {

    @Test
    fun investingAndTradingViewCountersAreStrictlyIndependent() {
        var nowMs = Instant.parse("2026-05-10T10:00:00Z").toEpochMilli()
        val store = InMemoryQuotaStore()
        // Seed legacy Forex Factory quota to confirm it is archived read-only and never transferred
        store.putRawString("ah_month", "2026-05")
        store.putRawInt("ah_count", 42)
        store.putRawInt("ah_user_limit", 80)

        val qm = QuotaManager(store, clockMs = { nowMs }, zoneIdProvider = { ZoneId.of("UTC") })
        assertEquals(0, qm.getInvestingState().usedCount)
        assertEquals(0, qm.getTradingViewState().usedCount)
        val leg = qm.getLegacyForexFactorySummary()
        assertNotNull(leg)
        assertEquals(42, leg!!.usedCount)

        for (i in 1..80) {
            assertTrue(qm.reserveInvestingCall() is QuotaReservation.Allowed)
        }
        assertTrue(qm.reserveInvestingCall() is QuotaReservation.Denied)
        assertEquals(80, qm.getInvestingState().usedCount)
        // TradingView MUST remain completely untouched!
        assertEquals(0, qm.getTradingViewState().usedCount)
        assertTrue(qm.reserveTradingViewCall() is QuotaReservation.Allowed)
        assertEquals(1, qm.getTradingViewState().usedCount)

        // Month rollover resets both independently
        nowMs = Instant.parse("2026-06-01T00:01:00Z").toEpochMilli()
        assertEquals(0, qm.getInvestingState().usedCount)
        assertEquals(0, qm.getTradingViewState().usedCount)
    }

    @Test
    fun http402HardStopIsProviderSpecificAndPersistsAcrossRollover() {
        var nowMs = Instant.parse("2026-05-15T10:00:00Z").toEpochMilli()
        val qm = QuotaManager(InMemoryQuotaStore(), clockMs = { nowMs }, zoneIdProvider = { ZoneId.of("UTC") })

        qm.reserveInvestingCall()
        qm.recordInvestingError(ProviderErrorKind.PAYMENT_REQUIRED_402, "Payment required")
        val denied = qm.reserveInvestingCall()
        assertTrue(denied is QuotaReservation.Denied)
        assertEquals(ProviderErrorKind.PAYMENT_REQUIRED_402, (denied as QuotaReservation.Denied).kind)
        // TradingView is unaffected
        assertTrue(qm.reserveTradingViewCall() is QuotaReservation.Allowed)

        // Rollover keeps Investing 402 block active
        nowMs = Instant.parse("2026-06-05T10:00:00Z").toEpochMilli()
        assertEquals(
            ProviderErrorKind.PAYMENT_REQUIRED_402,
            (qm.reserveInvestingCall() as QuotaReservation.Denied).kind
        )

        // Explicit ack clears Investing 402 block
        qm.acknowledgeInvesting402Block()
        assertTrue(qm.reserveInvestingCall() is QuotaReservation.Allowed)
    }

    @Test
    fun rateLimit429TriggersProviderSpecificCooldown() {
        var nowMs = Instant.parse("2026-05-15T10:00:00Z").toEpochMilli()
        val qm = QuotaManager(InMemoryQuotaStore(), clockMs = { nowMs }, zoneIdProvider = { ZoneId.of("UTC") })

        qm.reserveTradingViewCall()
        qm.recordTradingViewError(ProviderErrorKind.RATE_LIMITED_429, "Rate limited", retryAfterMs = 120_000L)
        assertEquals(
            ProviderErrorKind.COOLDOWN_ACTIVE,
            (qm.reserveTradingViewCall() as QuotaReservation.Denied).kind
        )
        // Investing unaffected
        assertTrue(qm.reserveInvestingCall() is QuotaReservation.Allowed)

        nowMs += 121_000L
        assertTrue(qm.reserveTradingViewCall() is QuotaReservation.Allowed)
    }

    @Test
    fun malformedMonthAndDayKeysFailClosedWithoutThrowing() {
        val store = InMemoryQuotaStore()
        store.putRawString("inv_month", "2026-13")
        store.putRawInt("inv_count", 5)
        store.putRawString("gm_day", "2026-99-99")
        store.putRawInt("gm_count", 1)

        val qm = QuotaManager(store)
        assertTrue(qm.getInvestingState().stateCorrupted)
        assertTrue(qm.reserveInvestingCall() is QuotaReservation.Denied)
        assertTrue(qm.getGeminiState().stateCorrupted)
        assertTrue(qm.reserveGeminiCall("gemini-3.5-flash-lite") is QuotaReservation.Denied)
    }

    @Test
    fun concurrentInvestingReservationsCannotExceedCap() {
        val qm = QuotaManager(InMemoryQuotaStore())
        val pool = Executors.newFixedThreadPool(16)
        val latch = CountDownLatch(120)
        val allowed = AtomicInteger(0)
        for (i in 0 until 120) {
            pool.execute {
                try {
                    if (qm.reserveInvestingCall() is QuotaReservation.Allowed) allowed.incrementAndGet()
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await()
        pool.shutdown()
        assertEquals(80, allowed.get())
        assertEquals(80, qm.getInvestingState().usedCount)
    }

    @Test
    fun keyStoreEncryptsMasksSafelyAndChecksDecryptability() {
        val kv = InMemoryKeyValueStore()
        val ks = SecureKeyStore(kv, TestCipher())
        val qm = QuotaManager(InMemoryQuotaStore())

        assertTrue(ks.saveKey(ProviderKeyType.APIHUB_INVESTING, "sk_live_secret_12345"))
        assertFalse(kv.rawValue(ProviderKeyType.APIHUB_INVESTING.prefKey)!!.contains("sk_live_secret"))
        assertEquals("sk_live_secret_12345", ks.getKey(ProviderKeyType.APIHUB_INVESTING))
        assertEquals("sk_l••••••2345", ks.maskKey("sk_live_secret_12345"))
        // 9-char key must NOT expose 8 of 9 chars!
        assertEquals("ab••••••hi", ks.maskKey("abcdefghi"))
        assertEquals("••••••••", ks.maskKey("12345678"))

        // Corrupted ciphertext reports hasKey == false
        kv.putString(ProviderKeyType.APIHUB_TRADINGVIEW.prefKey, "CORRUPTED_DATA")
        assertFalse(ks.hasKey(ProviderKeyType.APIHUB_TRADINGVIEW))

        qm.reserveInvestingCall()
        qm.reserveInvestingCall()
        assertTrue(ks.saveKey(ProviderKeyType.APIHUB_INVESTING, "sk_live_new_99999"))
        assertEquals(2, qm.getInvestingState().usedCount)

        ks.removeKey(ProviderKeyType.APIHUB_INVESTING)
        assertFalse(ks.hasKey(ProviderKeyType.APIHUB_INVESTING))
        assertNull(ks.getKey(ProviderKeyType.APIHUB_INVESTING))
    }

    @Test
    fun geminiDailyCapAndPerModel429CooldownWork() {
        var nowMs = Instant.parse("2026-12-15T10:00:00Z").toEpochMilli()
        val qm = QuotaManager(InMemoryQuotaStore(), clockMs = { nowMs }, zoneIdProvider = { ZoneId.of("UTC") })
        assertEquals(40, qm.setGeminiDailyLimit(999))
        assertEquals(2, qm.setGeminiDailyLimit(2))
        assertTrue(qm.reserveGeminiCall("gemini-3.5-flash-lite") is QuotaReservation.Allowed)
        assertTrue(qm.reserveGeminiCall("gemini-3.5-flash-lite") is QuotaReservation.Allowed)
        assertTrue(qm.reserveGeminiCall("gemini-3.5-flash-lite") is QuotaReservation.Denied)

        qm.setGeminiProviderEnforced(true)
        assertTrue(qm.reserveGeminiCall("gemini-3.5-flash-lite") is QuotaReservation.Allowed)
        qm.refundGeminiCallOffline()
        assertEquals(2, qm.getGeminiState().usedCount)

        qm.recordGeminiError(ProviderErrorKind.RATE_LIMITED_429, "Rate limit", retryAfterMs = 60_000L, modelId = "gemini-3.8-flash")
        assertTrue(qm.reserveGeminiCall("gemini-3.8-flash") is QuotaReservation.Denied)
        assertTrue(qm.reserveGeminiCall("gemini-3.5-flash-lite") is QuotaReservation.Allowed)
        nowMs += 61_000L
        assertTrue(qm.reserveGeminiCall("gemini-3.8-flash") is QuotaReservation.Allowed)
    }
}
