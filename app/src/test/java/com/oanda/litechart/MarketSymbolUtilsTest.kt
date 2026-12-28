package com.oanda.litechart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarketSymbolUtilsTest {

    @Test
    fun detectsCryptoAndNormalizesBinanceSymbols() {
        assertTrue(MarketSymbolUtils.isCryptoSymbol("BTC_USD"))
        assertTrue(MarketSymbolUtils.isCryptoSymbol("ethusdt"))
        assertFalse(MarketSymbolUtils.isCryptoSymbol("XAU_USD"))
        assertFalse(MarketSymbolUtils.isCryptoSymbol("EUR_USD"))

        assertEquals("BTCUSDT", MarketSymbolUtils.toBinanceSymbol("BTC_USD"))
        assertEquals("ETHUSDT", MarketSymbolUtils.toBinanceSymbol("ETHUSDT"))
    }

    @Test
    fun formatsPricesWithExpectedPrecision() {
        assertEquals("2641.25", MarketSymbolUtils.formatPrice("XAU_USD", 2641.251))
        assertEquals("157.432", MarketSymbolUtils.formatPrice("USD_JPY", 157.4321))
        assertEquals("1.08452", MarketSymbolUtils.formatPrice("EUR_USD", 1.084521))
        assertEquals("31.425", MarketSymbolUtils.formatPrice("XAG_USD", 31.4254))
        assertEquals("95420.50", MarketSymbolUtils.formatPrice("BTC_USD", 95420.5))
    }
}
