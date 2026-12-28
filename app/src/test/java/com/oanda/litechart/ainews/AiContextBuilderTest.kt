package com.oanda.litechart.ainews

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class AiContextBuilderTest {

    @Test
    fun formatChartDataBlockBuildsSmartHybrid24hWithDisjointSessions() {
        // Build 288 M5 bars covering exactly 2026-12-27 00:00 UTC .. 23:55 UTC
        val startSec = Instant.parse("2026-12-27T00:00:00Z").epochSecond
        val bars = (0 until 288).map { i ->
            val t = startSec + i * 300L
            val minuteOfDay = i * 5
            // Give each UTC session a distinct price band to verify zero overlap:
            // Asia (0..479): ~2000, London (480..809): ~2100, NY (810..1259): ~2200, late (1260..1439): ~2300
            val base = when {
                minuteOfDay < 480 -> 2000.0
                minuteOfDay < 810 -> 2100.0
                minuteOfDay < 1260 -> 2200.0
                else -> 2300.0
            }
            ChartOhlcvBar(t, base, base + 5.0, base - 2.0, base + 2.0, 100.0)
        }
        val snapshot = ChartSnapshot(
            symbol = "XAU_USD",
            displayName = "XAU_USD",
            timeframe = "M5",
            lastPrice = 2302.0,
            spread = 0.25,
            updatedAtMs = (startSec + 287 * 300L) * 1000L,
            dailyChangePct = 1.5,
            decimals = 2,
            bars = bars,
            adxLabel = "ADX (1H)",
            adx = "28.4 TREND",
            maBias = "BULL 4/4",
            vwapBias = "LONG 3/4",
            tsm = "UP",
            sqz = "REL",
            mas = listOf(ChartMaValue("MA1", "EMA", 9, "M5", 2299.5)),
            vpLevels = ChartVpLevels(poc = 2150.0, vah = 2220.0, valueAreaLow = 2080.0, mode = "Anchored Daily"),
            keyLevels = mapOf("DO" to 2000.0, "PDH" to 2250.0)
        )

        val block = AiContextBuilder.formatChartDataBlock(snapshot)
        assertTrue(block.contains("<chart_data>"))
        assertTrue(block.contains("</chart_data>"))
        assertTrue(block.contains("Hourly Structure (24 H1 bars"))
        assertTrue(block.contains("Recent 60 M5 OHLCV Bars"))
        assertTrue(block.contains("Volume Profile (Anchored Daily): POC=2150.00 | VAH=2220.00 | VAL=2080.00"))
        assertTrue(block.contains("DO=2000.00 | PDH=2250.00"))

        // Verify disjoint Asia (2000s), London (2100s), and NY (2200s) sessions — NY must NOT include 2000s Asia bars!
        val sessionLine = block.lineSequence().first { it.startsWith("Last 24h Sessions:") }
        val nyPart = sessionLine.substringAfter("NY (19:00-02:30 IST):").substringBefore("|")
        assertTrue("NY open should be 2200.00, got: $nyPart", nyPart.contains("O=2200.00"))
        assertTrue("NY low should be 2198.00 (no Asia overlap), got: $nyPart", nyPart.contains("L=2198.00"))
        assertFalse("NY must not contain Asia prices, got: $nyPart", nyPart.contains("2000.00"))
    }

    @Test
    fun matchCitedSourceIdsUsesBoundaries() {
        val text = "Gold traded near 2612.50 while awaiting [ID:1447393] and event 148214."
        val allowed = setOf("12", "1447393", "148214", "999999")
        val matched = AiContextBuilder.matchCitedSourceIds(text, allowed)
        assertEquals(listOf("1447393", "148214"), matched)
    }
}
