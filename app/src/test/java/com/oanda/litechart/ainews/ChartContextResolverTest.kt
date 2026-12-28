package com.oanda.litechart.ainews

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChartContextResolverTest {

    @Test
    fun resolvesKeyInstrumentsCorrectly() {
        val xau = ChartContextResolver.resolve("XAU_USD", "XAU/USD", "M5")!!
        assertTrue(xau.relevantTopics.contains("Gold"))
        assertTrue(xau.relevantTopics.contains("Federal Reserve"))
        assertTrue(xau.relevantCurrencies.contains("USD"))

        val nas = ChartContextResolver.resolve("NAS100_USD", "NAS100", "M15")!!
        assertTrue(nas.relevantTopics.contains("Nasdaq"))
        assertTrue(nas.relevantCurrencies.contains("USD"))

        val spx = ChartContextResolver.resolve("SPX500_USD", "SPX500", "H1")!!
        assertTrue(spx.relevantTopics.contains("S&P 500"))

        val us30 = ChartContextResolver.resolve("US30_USD", "US30", "H4")!!
        assertTrue(us30.relevantTopics.contains("Dow Jones"))

        val btc = ChartContextResolver.resolve("BTCUSDT", "BTC/USD", "M5")!!
        assertTrue(btc.relevantTopics.contains("Bitcoin"))

        val eth = ChartContextResolver.resolve("ETH_USD", "ETH/USD", "M5")!!
        assertTrue(eth.relevantTopics.contains("Ethereum"))

        val eur = ChartContextResolver.resolve("EUR_USD", "EUR/USD", "M5")!!
        assertEquals(listOf("EUR", "USD"), eur.relevantCurrencies)

        assertNull(ChartContextResolver.resolve("", "", "M5"))
    }

    @Test
    fun matchesStoryAndEventRelevance() {
        val xau = ChartContextResolver.resolve("XAU_USD", "XAU/USD", "M5")!!
        val story = NewsStory(
            storyId = "s1",
            headline = "Gold surges as Treasury yields dip",
            summary = null,
            body = null,
            source = null,
            publishedAtIso = null,
            publishedAtMs = null,
            articleUrl = null,
            currency = "USD",
            categories = emptyList(),
            impact = null,
            commentCount = null,
            retrievedAtMs = 1L
        )
        assertTrue(ChartContextResolver.matchesStory(xau, story))
        assertNotNull(xau.timeframe)
    }
}
