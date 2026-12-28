package com.oanda.litechart.ainews

import java.util.Locale

/**
 * Resolves relevance rules from the existing DCC Lite Chart active symbol & timeframe.
 * Never duplicates chart state or fabricates market prices/stories.
 */
object ChartContextResolver {

    fun resolve(symbol: String?, displayName: String?, timeframe: String?): ChartContext? {
        val rawSym = symbol?.trim()?.uppercase(Locale.US).orEmpty()
        if (rawSym.isEmpty()) return null
        val compact = rawSym.replace(Regex("[^A-Z0-9]"), "")
        val tf = timeframe?.trim()?.uppercase(Locale.US)?.ifEmpty { "M5" } ?: "M5"
        val name = displayName?.trim()?.ifEmpty { rawSym } ?: rawSym

        return when {
            compact.startsWith("XAU") -> ChartContext(
                symbol = rawSym,
                displayName = name,
                category = "Precious Metals",
                timeframe = tf,
                relevantTopics = listOf("Gold", "USD", "Federal Reserve", "Inflation", "Treasury yields", "Geopolitics"),
                relevantCurrencies = listOf("USD", "XAU")
            )
            compact.startsWith("XAG") -> ChartContext(
                symbol = rawSym,
                displayName = name,
                category = "Precious Metals",
                timeframe = tf,
                relevantTopics = listOf("Silver", "Gold", "USD", "Federal Reserve", "Industrial demand"),
                relevantCurrencies = listOf("USD", "XAG")
            )
            compact.startsWith("NAS100") || compact.startsWith("NDX") -> ChartContext(
                symbol = rawSym,
                displayName = name,
                category = "US Equity Index",
                timeframe = tf,
                relevantTopics = listOf("Nasdaq", "US technology sector", "USD", "Federal Reserve", "US macro"),
                relevantCurrencies = listOf("USD")
            )
            compact.startsWith("SPX500") || compact.startsWith("US500") -> ChartContext(
                symbol = rawSym,
                displayName = name,
                category = "US Equity Index",
                timeframe = tf,
                relevantTopics = listOf("S&P 500", "US equities", "Federal Reserve", "Inflation", "US macro"),
                relevantCurrencies = listOf("USD")
            )
            compact.startsWith("US30") || compact.startsWith("DJI") -> ChartContext(
                symbol = rawSym,
                displayName = name,
                category = "US Equity Index",
                timeframe = tf,
                relevantTopics = listOf("Dow Jones", "US equities", "Federal Reserve", "Industrial macro", "USD"),
                relevantCurrencies = listOf("USD")
            )
            compact.startsWith("BTC") -> ChartContext(
                symbol = rawSym,
                displayName = name,
                category = "Cryptocurrency",
                timeframe = tf,
                relevantTopics = listOf("Bitcoin", "Crypto", "USD", "Federal Reserve", "Risk sentiment"),
                relevantCurrencies = listOf("USD", "BTC")
            )
            compact.startsWith("ETH") -> ChartContext(
                symbol = rawSym,
                displayName = name,
                category = "Cryptocurrency",
                timeframe = tf,
                relevantTopics = listOf("Ethereum", "Crypto", "USD", "Risk sentiment", "US macro"),
                relevantCurrencies = listOf("USD", "ETH")
            )
            compact.startsWith("WTICO") || compact.startsWith("BCO") || compact.startsWith("UKOIL") || compact.startsWith("USOIL") -> ChartContext(
                symbol = rawSym,
                displayName = name,
                category = "Energy",
                timeframe = tf,
                relevantTopics = listOf("Crude oil", "OPEC", "USD", "Inventories", "Geopolitics"),
                relevantCurrencies = listOf("USD", "CAD")
            )
            compact.length == 6 && compact.all { it.isLetter() } -> {
                val base = compact.substring(0, 3)
                val quote = compact.substring(3, 6)
                ChartContext(
                    symbol = rawSym,
                    displayName = name,
                    category = "Forex Pair",
                    timeframe = tf,
                    relevantTopics = listOf(base, quote, "Central banks", "Interest rates", "Inflation"),
                    relevantCurrencies = listOf(base, quote).distinct()
                )
            }
            else -> ChartContext(
                symbol = rawSym,
                displayName = name,
                category = "Market Instrument",
                timeframe = tf,
                relevantTopics = listOf(name, "USD", "Macro events"),
                relevantCurrencies = listOf("USD")
            )
        }
    }

    /**
     * Checks whether a news story or event is relevant to the active chart context.
     */
    fun matchesStory(context: ChartContext, story: NewsStory): Boolean {
        val hay = buildString {
            append(story.headline)
            append(' ')
            append(story.summary.orEmpty())
            append(' ')
            append(story.currency.orEmpty())
            append(' ')
            append(story.categories.joinToString(" "))
        }.lowercase(Locale.US)
        if (context.relevantCurrencies.any { c ->
                val lc = c.lowercase(Locale.US)
                story.currency.equals(c, ignoreCase = true) || Regex("\\b$lc\\b").containsMatchIn(hay)
            }
        ) return true
        return context.relevantTopics.any { t -> hay.contains(t.lowercase(Locale.US)) }
    }

    fun matchesEvent(context: ChartContext, event: CalendarEvent): Boolean {
        return context.relevantCurrencies.any { it.equals(event.currency, ignoreCase = true) }
    }
}
