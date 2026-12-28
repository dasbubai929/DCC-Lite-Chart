package com.oanda.litechart.ainews

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun apiHubEnforcesMonthlyCapOf80() {
        var nowMs = Instant.parse("2026-05-10T10:00:00Z").toEpochMilli()
        val store = InMemoryQuotaStore()
        val qm = QuotaManager(store, clockMs = { nowMs }, zoneIdProvider = { ZoneId.of("UTC") })

        for (i in 1..80) {
            val res = qm.reserveApiHubCall()
            assertTrue("Expected call $i to be allowed", res is QuotaReservation.Allowed)
        }
        val denied = qm.reserveApiHubCall()
        assertTrue(denied is QuotaReservation.Denied)
        assertEquals(ProviderErrorKind.QUOTA_EXHAUSTED, (denied as QuotaReservation.Denied).kind)
        assertEquals(80, qm.getApiHubState().usedCount)

        // Month rollover resets counter
        nowMs = Instant.parse("2026-06-01T00:01:00Z").toEpochMilli()
        assertEquals(0, qm.getApiHubState().usedCount)
        assertTrue(qm.reserveApiHubCall() is QuotaReservation.Allowed)
    }

    @Test
    fun apiHub402PermanentlyBlocksAcrossMonthRolloverUntilAcknowledged() {
        var nowMs = Instant.parse("2026-05-15T10:00:00Z").toEpochMilli()
        val store = InMemoryQuotaStore()
        val qm = QuotaManager(store, clockMs = { nowMs }, zoneIdProvider = { ZoneId.of("UTC") })

        qm.reserveApiHubCall()
        qm.recordApiHubError(ProviderErrorKind.PAYMENT_REQUIRED_402, "Payment required")
        val denied = qm.reserveApiHubCall()
        assertTrue(denied is QuotaReservation.Denied)
        assertEquals(ProviderErrorKind.PAYMENT_REQUIRED_402, (denied as QuotaReservation.Denied).kind)

        // Even after month rollover, 402 hard stop stays active
        nowMs = Instant.parse("2026-06-05T10:00:00Z").toEpochMilli()
        val stillDenied = qm.reserveApiHubCall()
        assertTrue(stillDenied is QuotaReservation.Denied)
        assertEquals(ProviderErrorKind.PAYMENT_REQUIRED_402, (stillDenied as QuotaReservation.Denied).kind)

        // Explicit user acknowledgement clears 402 block without wiping counter
        qm.acknowledgeApiHub402Block()
        assertTrue(qm.reserveApiHubCall() is QuotaReservation.Allowed)
    }

    @Test
    fun apiHub429TriggersCooldown() {
        var nowMs = Instant.parse("2026-05-15T10:00:00Z").toEpochMilli()
        val qm = QuotaManager(InMemoryQuotaStore(), clockMs = { nowMs }, zoneIdProvider = { ZoneId.of("UTC") })

        qm.reserveApiHubCall()
        qm.recordApiHubError(ProviderErrorKind.RATE_LIMITED_429, "Rate limited", retryAfterMs = 120_000L)
        val denied = qm.reserveApiHubCall()
        assertTrue(denied is QuotaReservation.Denied)
        assertEquals(ProviderErrorKind.COOLDOWN_ACTIVE, (denied as QuotaReservation.Denied).kind)

        nowMs += 121_000L
        assertTrue(qm.reserveApiHubCall() is QuotaReservation.Allowed)
    }

    @Test
    fun geminiDailyCapOf40AndCannotExceed40() {
        var nowMs = Instant.parse("2026-05-10T10:00:00Z").toEpochMilli()
        val qm = QuotaManager(InMemoryQuotaStore(), clockMs = { nowMs }, zoneIdProvider = { ZoneId.of("UTC") })

        // Attempting to raise above 40 clamps to 40
        assertEquals(40, qm.setGeminiDailyLimit(999))
        // Lowering to 5 works
        assertEquals(5, qm.setGeminiDailyLimit(5))

        for (i in 1..5) {
            assertTrue(qm.reserveGeminiCall("gemini-3.5-flash-lite") is QuotaReservation.Allowed)
        }
        val denied = qm.reserveGeminiCall("gemini-3.5-flash-lite")
        assertTrue(denied is QuotaReservation.Denied)
        assertEquals(ProviderErrorKind.QUOTA_EXHAUSTED, (denied as QuotaReservation.Denied).kind)

        // Day rollover resets count
        nowMs = Instant.parse("2026-05-11T00:01:00Z").toEpochMilli()
        assertEquals(0, qm.getGeminiState().usedCount)
        assertTrue(qm.reserveGeminiCall("gemini-3.5-flash-lite") is QuotaReservation.Allowed)
    }

    @Test
    fun geminiBlocksPaidModelsAndSharesCounterAcrossFreeModels() {
        val qm = QuotaManager(InMemoryQuotaStore())
        val pro = qm.reserveGeminiCall("gemini-2.5-pro")
        assertTrue(pro is QuotaReservation.Denied)
        assertEquals(ProviderErrorKind.BLOCKED_POLICY, (pro as QuotaReservation.Denied).kind)

        val deprecated = qm.reserveGeminiCall("gemini-2.5-flash")
        assertTrue(deprecated is QuotaReservation.Denied)
        assertEquals(ProviderErrorKind.BLOCKED_POLICY, (deprecated as QuotaReservation.Denied).kind)

        val argon = qm.reserveGeminiCall("gemini-4-argon")
        assertTrue(argon is QuotaReservation.Denied)
        assertEquals(ProviderErrorKind.BLOCKED_POLICY, (argon as QuotaReservation.Denied).kind)

        assertEquals(0, qm.getGeminiState().usedCount)

        // Verified Free-Tier models share the exact same daily counter
        assertTrue(qm.reserveGeminiCall("gemini-3.8-flash") is QuotaReservation.Allowed)
        assertTrue(qm.reserveGeminiCall("gemini-3.5-flash-lite") is QuotaReservation.Allowed)
        assertEquals(2, qm.getGeminiState().usedCount)
    }

    @Test
    fun rolloverFollowsAsiaKolkataMidnight() {
        // 2026-05-10 18:29 UTC == 2026-05-10 23:59 IST
        var nowMs = Instant.parse("2026-05-10T18:29:00Z").toEpochMilli()
        val qm = QuotaManager(InMemoryQuotaStore(), clockMs = { nowMs })
        qm.reserveGeminiCall("gemini-3.5-flash-lite")
        assertEquals("2026-05-10", qm.getGeminiState().dayKey)
        assertEquals(1, qm.getGeminiState().usedCount)

        // 2026-05-10 18:31 UTC == 2026-05-11 00:01 IST (next day in IST!)
        nowMs = Instant.parse("2026-05-10T18:31:00Z").toEpochMilli()
        assertEquals("2026-05-11", qm.getGeminiState().dayKey)
        assertEquals(0, qm.getGeminiState().usedCount)
    }

    @Test
    fun concurrentApiHubReservationsCannotExceedCap() {
        val qm = QuotaManager(InMemoryQuotaStore())
        val pool = Executors.newFixedThreadPool(16)
        val latch = CountDownLatch(120)
        val allowed = AtomicInteger(0)
        for (i in 0 until 120) {
            pool.execute {
                try {
                    if (qm.reserveApiHubCall() is QuotaReservation.Allowed) allowed.incrementAndGet()
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await()
        pool.shutdown()
        assertEquals(80, allowed.get())
        assertEquals(80, qm.getApiHubState().usedCount)
    }

    @Test
    fun corruptedQuotaStateFailsClosed() {
        val store = InMemoryQuotaStore()
        store.putRawString("ah_month", "CORRUPT")
        store.putRawInt("ah_count", -5)
        val qm = QuotaManager(store)
        assertTrue(qm.getApiHubState().stateCorrupted)
        assertTrue(qm.reserveApiHubCall() is QuotaReservation.Denied)
    }

    @Test
    fun keyStoreEncryptsAndMasksAndPreservesQuotaOnReplace() {
        val kv = InMemoryKeyValueStore()
        val ks = SecureKeyStore(kv, TestCipher())
        val qm = QuotaManager(InMemoryQuotaStore())

        assertTrue(ks.saveKey(ProviderKeyType.APIHUB_FOREX_FACTORY, "sk_live_secret_12345"))
        // Plaintext must NOT exist in raw store
        assertFalse(kv.rawValue(ProviderKeyType.APIHUB_FOREX_FACTORY.prefKey)!!.contains("sk_live_secret"))
        assertEquals("sk_live_secret_12345", ks.getKey(ProviderKeyType.APIHUB_FOREX_FACTORY))
        assertEquals("sk_l••••••2345", ks.maskKey(ks.getKey(ProviderKeyType.APIHUB_FOREX_FACTORY)))

        qm.reserveApiHubCall()
        qm.reserveApiHubCall()
        assertEquals(2, qm.getApiHubState().usedCount)

        // Replace key — quota count must remain 2
        assertTrue(ks.saveKey(ProviderKeyType.APIHUB_FOREX_FACTORY, "sk_live_new_99999"))
        assertEquals(2, qm.getApiHubState().usedCount)

        ks.removeKey(ProviderKeyType.APIHUB_FOREX_FACTORY)
        assertFalse(ks.hasKey(ProviderKeyType.APIHUB_FOREX_FACTORY))
        assertEquals("Not configured", ks.maskKey(null))
    }

    @Test
    fun backwardClockJumpDoesNotResetQuotas() {
        var nowMs = Instant.parse("2026-12-15T10:00:00Z").toEpochMilli()
        val qm = QuotaManager(InMemoryQuotaStore(), clockMs = { nowMs }, zoneIdProvider = { ZoneId.of("UTC") })

        qm.reserveApiHubCall()
        qm.reserveApiHubCall()
        qm.reserveGeminiCall("gemini-3.5-flash-lite")
        assertEquals(2, qm.getApiHubState().usedCount)
        assertEquals(1, qm.getGeminiState().usedCount)

        // Move device clock backward to earlier month/day
        nowMs = Instant.parse("2026-11-10T10:00:00Z").toEpochMilli()
        assertEquals(2, qm.getApiHubState().usedCount)
        assertEquals(1, qm.getGeminiState().usedCount)
    }

    @Test
    fun apiHubAdjustableCapAndOfflineRefundWork() {
        val nowMs = Instant.parse("2026-12-15T10:00:00Z").toEpochMilli()
        val qm = QuotaManager(InMemoryQuotaStore(), clockMs = { nowMs }, zoneIdProvider = { ZoneId.of("UTC") })
        assertEquals(100, qm.setApiHubMonthlyLimit(150))
        assertEquals(100, qm.getApiHubState().hardLimit)
        assertEquals(3, qm.setApiHubMonthlyLimit(3))
        assertTrue(qm.reserveApiHubCall() is QuotaReservation.Allowed)
        assertTrue(qm.reserveApiHubCall() is QuotaReservation.Allowed)
        assertTrue(qm.reserveApiHubCall() is QuotaReservation.Allowed)
        assertTrue(qm.reserveApiHubCall() is QuotaReservation.Denied)
        // Offline refund frees one slot
        qm.refundApiHubCallOffline()
        assertEquals(2, qm.getApiHubState().usedCount)
        assertTrue(qm.reserveApiHubCall() is QuotaReservation.Allowed)
    }

    @Test
    fun geminiProviderEnforcedAndPerModel429CooldownWork() {
        var nowMs = Instant.parse("2026-12-15T10:00:00Z").toEpochMilli()
        val qm = QuotaManager(InMemoryQuotaStore(), clockMs = { nowMs }, zoneIdProvider = { ZoneId.of("UTC") })
        qm.setGeminiDailyLimit(2)
        qm.setGeminiProviderEnforced(true)
        assertTrue(qm.reserveGeminiCall("gemini-3.5-flash-lite") is QuotaReservation.Allowed)
        assertTrue(qm.reserveGeminiCall("gemini-3.5-flash-lite") is QuotaReservation.Allowed)
        // Exceeds local cap of 2 cleanly when provider-enforced mode is enabled
        assertTrue(qm.reserveGeminiCall("gemini-3.5-flash-lite") is QuotaReservation.Allowed)
        assertEquals(3, qm.getGeminiState().usedCount)
        // Offline refund decrements counter
        qm.refundGeminiCallOffline()
        assertEquals(2, qm.getGeminiState().usedCount)
        // 429 on gemini-3.8-flash must NOT block gemini-3.5-flash-lite
        qm.recordGeminiError(ProviderErrorKind.RATE_LIMITED_429, "Rate limit", retryAfterMs = 60_000L, modelId = "gemini-3.8-flash")
        assertTrue(qm.reserveGeminiCall("gemini-3.8-flash") is QuotaReservation.Denied)
        assertTrue(qm.reserveGeminiCall("gemini-3.5-flash-lite") is QuotaReservation.Allowed)
        // After cooldown expires, gemini-3.8-flash works again
        nowMs += 61_000L
        assertTrue(qm.reserveGeminiCall("gemini-3.8-flash") is QuotaReservation.Allowed)
    }
}
