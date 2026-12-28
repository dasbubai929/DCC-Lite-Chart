package com.oanda.litechart.ainews

import java.util.Locale

/**
 * Exact, verified mapping from DCC Lite Chart / OANDA instrument symbols
 * to TradingView `<EXCHANGE>:<TICKER>` symbols for `/v1/symbol/news` and `/v1/symbol/ideas`.
 *
 * Rules:
 * - Never guess an exchange prefix or ticker for an unknown instrument.
 * - Unsupported instruments return null so callers display an unsupported-symbol state
 *   without spending a TradingView API credit.
 */
object TradingViewSymbolMapper {
    private val TV_SYMBOL_REGEX = Regex("^[A-Z0-9_]{2,20}:[A-Z0-9._-]{1,24}$")

    private val VERIFIED_EXACT_MAP: Map<String, String> = mapOf(
        // Precious metals (OANDA feed matches DCC)
        "XAUUSD" to "OANDA:XAUUSD",
        "XAGUSD" to "OANDA:XAGUSD",
        "XAUEUR" to "OANDA:XAUEUR",
        "XPTUSD" to "OANDA:XPTUSD",
        "XPDUSD" to "OANDA:XPDUSD",

        // Major & cross forex pairs (OANDA)
        "EURUSD" to "OANDA:EURUSD",
        "GBPUSD" to "OANDA:GBPUSD",
        "USDJPY" to "OANDA:USDJPY",
        "AUDUSD" to "OANDA:AUDUSD",
        "NZDUSD" to "OANDA:NZDUSD",
        "USDCAD" to "OANDA:USDCAD",
        "USDCHF" to "OANDA:USDCHF",
        "EURGBP" to "OANDA:EURGBP",
        "EURJPY" to "OANDA:EURJPY",
        "GBPJPY" to "OANDA:GBPJPY",
        "AUDJPY" to "OANDA:AUDJPY",
        "CADJPY" to "OANDA:CADJPY",
        "CHFJPY" to "OANDA:CHFJPY",
        "NZDJPY" to "OANDA:NZDJPY",
        "EURCHF" to "OANDA:EURCHF",
        "EURAUD" to "OANDA:EURAUD",
        "EURCAD" to "OANDA:EURCAD",
        "EURNZD" to "OANDA:EURNZD",
        "GBPAUD" to "OANDA:GBPAUD",
        "GBPCAD" to "OANDA:GBPCAD",
        "GBPCHF" to "OANDA:GBPCHF",
        "GBPNZD" to "OANDA:GBPNZD",
        "AUDCAD" to "OANDA:AUDCAD",
        "AUDCHF" to "OANDA:AUDCHF",
        "AUDNZD" to "OANDA:AUDNZD",
        "NZDCAD" to "OANDA:NZDCAD",
        "NZDCHF" to "OANDA:NZDCHF",
        "CADCHF" to "OANDA:CADCHF",

        // Major equity indices
        "NAS100USD" to "NASDAQ:NDX",
        "NAS100" to "NASDAQ:NDX",
        "NDX" to "NASDAQ:NDX",
        "SPX500USD" to "SP:SPX",
        "SPX500" to "SP:SPX",
        "US500" to "SP:SPX",
        "US30USD" to "DJ:DJI",
        "US30" to "DJ:DJI",
        "DJI" to "DJ:DJI",
        "US2000USD" to "TVC:RUT",
        "UK100GBP" to "TVC:UKX",
        "DE30EUR" to "XETR:DAX",
        "DE40EUR" to "XETR:DAX",
        "FR40EUR" to "EURONEXT:PX1",
        "JP225USD" to "TVC:NI225",
        "HK33HKD" to "HSI:HSI",
        "AU200AUD" to "ASX:XJO",

        // Energy & commodities
        "WTICOUSD" to "TVC:USOIL",
        "USOIL" to "TVC:USOIL",
        "BCOUSD" to "TVC:UKOIL",
        "UKOIL" to "TVC:UKOIL",
        "NATGASUSD" to "OANDA:NATGASUSD",

        // Crypto spot (Binance USDT pairs)
        "BTCUSD" to "BINANCE:BTCUSDT",
        "BTCUSDT" to "BINANCE:BTCUSDT",
        "BTCUSDC" to "BINANCE:BTCUSDC",
        "ETHUSD" to "BINANCE:ETHUSDT",
        "ETHUSDT" to "BINANCE:ETHUSDT",
        "ETHUSDC" to "BINANCE:ETHUSDC",
        "SOLUSD" to "BINANCE:SOLUSDT",
        "SOLUSDT" to "BINANCE:SOLUSDT",
        "BNBUSD" to "BINANCE:BNBUSDT",
        "BNBUSDT" to "BINANCE:BNBUSDT",
        "XRPUSD" to "BINANCE:XRPUSDT",
        "XRPUSDT" to "BINANCE:XRPUSDT",
        "ADAUSD" to "BINANCE:ADAUSDT",
        "ADAUSDT" to "BINANCE:ADAUSDT",
        "DOGEUSD" to "BINANCE:DOGEUSDT",
        "DOGEUSDT" to "BINANCE:DOGEUSDT",
        "LTCUSD" to "BINANCE:LTCUSDT",
        "LTCUSDT" to "BINANCE:LTCUSDT",
        "LINKUSD" to "BINANCE:LINKUSDT",
        "LINKUSDT" to "BINANCE:LINKUSDT",
        "AVAXUSD" to "BINANCE:AVAXUSDT",
        "AVAXUSDT" to "BINANCE:AVAXUSDT",
        "DOTUSD" to "BINANCE:DOTUSDT",
        "DOTUSDT" to "BINANCE:DOTUSDT",
        "TRXUSD" to "BINANCE:TRXUSDT",
        "TRXUSDT" to "BINANCE:TRXUSDT"
    )

    /**
     * Returns a verified TradingView `<EXCHANGE>:<TICKER>` symbol or null if unsupported.
     */
    fun mapToTradingViewSymbol(dccSymbol: String?): String? {
        val raw = dccSymbol?.trim()?.uppercase(Locale.US).orEmpty()
        if (raw.isEmpty()) return null
        if (isValidTradingViewSymbol(raw)) return raw
        val compact = raw.replace(Regex("[^A-Z0-9]"), "")
        return VERIFIED_EXACT_MAP[compact]
    }

    fun isValidTradingViewSymbol(raw: String?): Boolean {
        val s = raw?.trim()?.uppercase(Locale.US).orEmpty()
        return TV_SYMBOL_REGEX.matches(s)
    }

    fun isSupported(dccSymbol: String?): Boolean = mapToTradingViewSymbol(dccSymbol) != null

    /**
     * Safe fallback symbol used only when testing TradingView API connectivity
     * if the user's active chart symbol has no verified TradingView mapping.
     */
    const val DEFAULT_TEST_SYMBOL = "OANDA:EURUSD"
}
