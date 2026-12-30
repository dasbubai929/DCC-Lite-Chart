package com.oanda.litechart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

class NetworkUtilsTest {

    @Test
    fun validateSymbolFormatAcceptsValidAndRejectsInvalid() {
        assertNull(NetworkUtils.validateSymbolFormat("EUR_USD"))
        assertNull(NetworkUtils.validateSymbolFormat("  xau_usd "))
        assertNull(NetworkUtils.validateSymbolFormat("SOLUSDT"))
        assertNull(NetworkUtils.validateSymbolFormat("BTCUSDC"))

        assertNotNull(NetworkUtils.validateSymbolFormat(""))
        assertNotNull(NetworkUtils.validateSymbolFormat("EUR/USD"))
        assertNotNull(NetworkUtils.validateSymbolFormat("A_B"))
        assertNotNull(NetworkUtils.validateSymbolFormat("EUR_USD_EXTRA"))
        assertNotNull(NetworkUtils.validateSymbolFormat("INVALID"))
    }

    @Test
    fun isValidOandaBidAskChecksTradeablePositiveFiniteAndOrdering() {
        assertTrue(NetworkUtils.isValidOandaBidAsk(1.0850, 1.0852, tradeable = true))
        assertTrue(NetworkUtils.isValidOandaBidAsk(2650.0, 2650.0, tradeable = true))

        assertFalse(NetworkUtils.isValidOandaBidAsk(1.0850, 1.0852, tradeable = false))
        assertFalse(NetworkUtils.isValidOandaBidAsk(1.0855, 1.0852, tradeable = true))
        assertFalse(NetworkUtils.isValidOandaBidAsk(0.0, 1.0852, tradeable = true))
        assertFalse(NetworkUtils.isValidOandaBidAsk(-1.0, 1.0852, tradeable = true))
        assertFalse(NetworkUtils.isValidOandaBidAsk(Double.NaN, 1.0852, tradeable = true))
        assertFalse(NetworkUtils.isValidOandaBidAsk(1.0850, Double.POSITIVE_INFINITY, tradeable = true))
    }

    @Test
    fun sanitizeAlertIdRejectsInvalidAndDeduplicates() {
        val seen = mutableSetOf<Long>()
        assertEquals(10L, NetworkUtils.sanitizeAlertId(10L, 1L, seen))
        // Duplicate ID increments to next free value
        assertEquals(11L, NetworkUtils.sanitizeAlertId(10L, 2L, seen))
        // Negative and Long.MIN_VALUE fall back to positive fallback
        assertEquals(20L, NetworkUtils.sanitizeAlertId(-5L, 20L, seen))
        assertEquals(21L, NetworkUtils.sanitizeAlertId(Long.MIN_VALUE, 21L, seen))
        // Zero falls back too
        assertEquals(22L, NetworkUtils.sanitizeAlertId(0L, 22L, seen))
        // Fallback collision also increments
        assertEquals(23L, NetworkUtils.sanitizeAlertId(-1L, 22L, seen))
        // Long.MAX_VALUE wraps safely if already taken
        assertEquals(Long.MAX_VALUE, NetworkUtils.sanitizeAlertId(Long.MAX_VALUE, 1L, seen))
        assertEquals(1L, NetworkUtils.sanitizeAlertId(Long.MAX_VALUE, 1L, seen))
    }

    @Test
    fun parseRetryAfterMsSupportsSecondsAndRfc1123() {
        assertEquals(5_000L, NetworkUtils.parseRetryAfterMs("5", 1_000L, 60_000L))
        assertEquals(1_000L, NetworkUtils.parseRetryAfterMs("0", 1_000L, 60_000L) ?: 1_000L)
        assertNull(NetworkUtils.parseRetryAfterMs("0", 1_000L, 60_000L))
        assertNull(NetworkUtils.parseRetryAfterMs("-3", 1_000L, 60_000L))
        assertEquals(60_000L, NetworkUtils.parseRetryAfterMs("120", 1_000L, 60_000L))
        assertNull(NetworkUtils.parseRetryAfterMs("not-a-date", 1_000L, 60_000L))
        assertNull(NetworkUtils.parseRetryAfterMs(null, 1_000L, 60_000L))

        val futureHeader = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now().plusSeconds(15))
        val parsed = NetworkUtils.parseRetryAfterMs(futureHeader, 1_000L, 60_000L)
        assertNotNull(parsed)
        assertTrue("Expected ~15s delay, got $parsed", parsed!! in 5_000L..20_000L)

        val pastHeader = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now().minusSeconds(30))
        assertNull(NetworkUtils.parseRetryAfterMs(pastHeader, 1_000L, 60_000L))
    }
}
