package com.oanda.litechart.ainews

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun batchPasteDeduplicatesAndPreservesPriorityOrder() {
        val kv = InMemoryKeyValueStore()
        val ks = SecureKeyStore(kv, TestCipher())
        val added = ks.addKeysBatch(ProviderKeyType.APIHUB_INVESTING, " key1, key2\nkey3 ; key1 , ")
        assertEquals(3, added)
        assertEquals(listOf("key1", "key2", "key3"), ks.getKeyList(ProviderKeyType.APIHUB_INVESTING))
        // Adding duplicate returns 0
        assertEquals(0, ks.addKeysBatch(ProviderKeyType.APIHUB_INVESTING, "key2,key3"))
        // Ciphertext never contains raw keys
        assertFalse(kv.rawValue(ProviderKeyType.APIHUB_INVESTING.poolPrefKey)!!.contains("key1"))

        assertTrue(ks.moveKey(ProviderKeyType.APIHUB_INVESTING, 2, 0))
        assertEquals(listOf("key3", "key1", "key2"), ks.getKeyList(ProviderKeyType.APIHUB_INVESTING))

        assertTrue(ks.removeKeyAt(ProviderKeyType.APIHUB_INVESTING, 1))
        assertEquals(listOf("key3", "key2"), ks.getKeyList(ProviderKeyType.APIHUB_INVESTING))
    }

    @Test
    fun legacySingleKeyAndCounterMigrateCleanlyToPoolKey1() {
        val kv = InMemoryKeyValueStore()
        val cipher = TestCipher()
        kv.putString(ProviderKeyType.APIHUB_INVESTING.prefKey, cipher.encrypt("legacy_key_abc"))
        val ks = SecureKeyStore(kv, cipher)
        assertEquals(listOf("legacy_key_abc"), ks.getKeyList(ProviderKeyType.APIHUB_INVESTING))

        val store = InMemoryQuotaStore()
        store.putRawString("inv_month", "2026-12")
        store.putRawInt("inv_count", 17)
        val qm = QuotaManager(store, clockMs = { Instant.parse("2026-12-28T10:00:00Z").toEpochMilli() }, zoneIdProvider = { ZoneId.of("UTC") })
        val st = qm.getKeyState(ApiHubProvider.INVESTING, "legacy_key_abc", isFirstKey = true)
        assertEquals(17, st.usedCount)
    }

    @Test
    fun priorityPoolSwitchesFromKey1ToKey2AndKeepsProvidersSeparate() {
        var nowMs = Instant.parse("2026-05-10T10:00:00Z").toEpochMilli()
        val qm = QuotaManager(InMemoryQuotaStore(), clockMs = { nowMs }, zoneIdProvider = { ZoneId.of("UTC") })
        val invKeys = listOf("inv_k1", "inv_k2")
        val tvKeys = listOf("tv_k1")

        qm.setProviderMonthlyLimit(ApiHubProvider.INVESTING, 2)
        val r1 = qm.reserveNextEligibleKey(ApiHubProvider.INVESTING, invKeys) as PoolKeyReservation.Allowed
        assertEquals("inv_k1", r1.apiKey)
        val r2 = qm.reserveNextEligibleKey(ApiHubProvider.INVESTING, invKeys) as PoolKeyReservation.Allowed
        assertEquals("inv_k1", r2.apiKey)
        // Key 1 reached cap of 2 -> automatically uses Key 2!
        val r3 = qm.reserveNextEligibleKey(ApiHubProvider.INVESTING, invKeys) as PoolKeyReservation.Allowed
        assertEquals("inv_k2", r3.apiKey)

        // TradingView completely unaffected
        val tr = qm.reserveNextEligibleKey(ApiHubProvider.TRADINGVIEW, tvKeys) as PoolKeyReservation.Allowed
        assertEquals("tv_k1", tr.apiKey)
        assertEquals(0, qm.getKeyState(ApiHubProvider.TRADINGVIEW, "tv_k1").usedCount - 1)

        // Month rollover resets all keys
        nowMs = Instant.parse("2026-06-01T00:01:00Z").toEpochMilli()
        assertEquals(0, qm.getKeyState(ApiHubProvider.INVESTING, "inv_k1").usedCount)
        assertEquals(0, qm.getKeyState(ApiHubProvider.INVESTING, "inv_k2").usedCount)
    }

    @Test
    fun http402And429OnlyAffectTheFailingKey() {
        var nowMs = Instant.parse("2026-05-15T10:00:00Z").toEpochMilli()
        val qm = QuotaManager(InMemoryQuotaStore(), clockMs = { nowMs }, zoneIdProvider = { ZoneId.of("UTC") })
        val keys = listOf("k1", "k2")

        val a1 = qm.reserveNextEligibleKey(ApiHubProvider.INVESTING, keys) as PoolKeyReservation.Allowed
        qm.recordKeyError(ApiHubProvider.INVESTING, a1.fingerprint, ProviderErrorKind.PAYMENT_REQUIRED_402, "402")
        val a2 = qm.reserveNextEligibleKey(ApiHubProvider.INVESTING, keys) as PoolKeyReservation.Allowed
        assertEquals("k2", a2.apiKey)

        qm.recordKeyError(ApiHubProvider.INVESTING, a2.fingerprint, ProviderErrorKind.RATE_LIMITED_429, "429", 120_000L)
        assertEquals(
            ProviderErrorKind.COOLDOWN_ACTIVE,
            (qm.reserveNextEligibleKey(ApiHubProvider.INVESTING, keys) as PoolKeyReservation.Denied).kind
        )

        // After cooldown expires, k2 works again while k1 stays 402-blocked
        nowMs += 121_000L
        assertEquals("k2", (qm.reserveNextEligibleKey(ApiHubProvider.INVESTING, keys) as PoolKeyReservation.Allowed).apiKey)

        // Explicit ack clears k1
        qm.acknowledgeKey402Block(ApiHubProvider.INVESTING, a1.fingerprint)
        assertEquals("k1", (qm.reserveNextEligibleKey(ApiHubProvider.INVESTING, keys) as PoolKeyReservation.Allowed).apiKey)
    }

    @Test
    fun malformedMonthAndDayKeysFailClosedWithoutThrowing() {
        val store = InMemoryQuotaStore()
        val fp = SecureKeyStore.keyFingerprint("k1")
        store.putRawString("pk_inv_${fp}_month", "2026-13")
        store.putRawInt("pk_inv_${fp}_count", 5)
        store.putRawString("gm_day", "2026-99-99")
        store.putRawInt("gm_count", 1)

        val qm = QuotaManager(store)
        assertTrue(qm.getKeyState(ApiHubProvider.INVESTING, "k1").stateCorrupted)
        assertTrue(qm.reserveNextEligibleKey(ApiHubProvider.INVESTING, listOf("k1")) is PoolKeyReservation.Denied)
        assertTrue(qm.getGeminiState().stateCorrupted)
        assertTrue(qm.reserveGeminiCall("gemini-3.5-flash-lite") is QuotaReservation.Denied)
    }

    @Test
    fun concurrentPoolReservationsCannotExceedCombinedCap() {
        val qm = QuotaManager(InMemoryQuotaStore())
        val keys = listOf("k1", "k2")
        val pool = Executors.newFixedThreadPool(16)
        val latch = CountDownLatch(220)
        val allowed = AtomicInteger(0)
        for (i in 0 until 220) {
            pool.execute {
                try {
                    if (qm.reserveNextEligibleKey(ApiHubProvider.INVESTING, keys) is PoolKeyReservation.Allowed) {
                        allowed.incrementAndGet()
                    }
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await()
        pool.shutdown()
        assertEquals(160, allowed.get())
    }

    @Test
    fun keyStoreMasksSafelyAndChecksDecryptability() {
        val kv = InMemoryKeyValueStore()
        val ks = SecureKeyStore(kv, TestCipher())
        assertEquals("sk_l••••••2345", ks.maskKey("sk_live_secret_12345"))
        assertEquals("ab••••••hi", ks.maskKey("abcdefghi"))
        assertEquals("••••••••", ks.maskKey("12345678"))
        kv.putString(ProviderKeyType.APIHUB_TRADINGVIEW.poolPrefKey, "CORRUPTED")
        assertFalse(ks.hasKey(ProviderKeyType.APIHUB_TRADINGVIEW))
        assertNull(ks.getKey(ProviderKeyType.APIHUB_TRADINGVIEW))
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

    @Test
    fun unifiedApiHubKeyPoolMigratesLegacyInvestingAndTradingViewKeys() {
        val kv = InMemoryKeyValueStore()
        val ks = SecureKeyStore(kv, TestCipher())
        ks.addKeysBatch(ProviderKeyType.APIHUB_INVESTING, "hub_key_1, hub_key_2")
        ks.addKeysBatch(ProviderKeyType.APIHUB_TRADINGVIEW, "hub_key_2, hub_key_3")

        val migrated = ks.getKeyList(ProviderKeyType.APIHUB)
        assertEquals(listOf("hub_key_1", "hub_key_2", "hub_key_3"), migrated)
        assertTrue(ks.getKeyList(ProviderKeyType.APIHUB_INVESTING).isEmpty())
        assertTrue(ks.getKeyList(ProviderKeyType.APIHUB_TRADINGVIEW).isEmpty())
        assertTrue(ks.hasKey(ProviderKeyType.APIHUB))

        ks.removeKey(ProviderKeyType.APIHUB)
        assertFalse(ks.hasKey(ProviderKeyType.APIHUB))
    }
}
