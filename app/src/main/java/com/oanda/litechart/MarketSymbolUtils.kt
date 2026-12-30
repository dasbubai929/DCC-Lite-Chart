package com.oanda.litechart

import java.util.Locale

internal object MarketSymbolUtils {
    private val NON_ALNUM_REGEX = Regex("[^A-Z0-9]")
    private val CRYPTO_PAIR_REGEX = Regex(
        "^(BTC|ETH|BNB|SOL|XRP|ADA|DOGE|LTC|LINK|AVAX|DOT|TRX|BCH|TON|SUI|ARB|OP|NEAR|ATOM|UNI|PEPE|SHIB|MATIC|POL|APT|INJ|AAVE|MKR|ETC|FIL|ICP|HBAR|VET|ALGO|FTM)(USD|USDT|USDC)$"
    )

    fun isCryptoSymbol(symbol: String): Boolean {
        val up = symbol.uppercase(Locale.US)
        val compact = up.replace(NON_ALNUM_REGEX, "")
        return up.endsWith("USDT") || up.endsWith("USDC") || CRYPTO_PAIR_REGEX.matches(compact)
    }

    fun toBinanceSymbol(symbol: String): String {
        val up = symbol.uppercase(Locale.US)
        val compact = up.replace(NON_ALNUM_REGEX, "")
        return if (compact.endsWith("USD") && CRYPTO_PAIR_REGEX.matches(compact)) {
            compact.removeSuffix("USD") + "USDT"
        } else {
            compact
        }
    }

    fun formatPrice(symbol: String, price: Double): String {
        val up = symbol.uppercase(Locale.US)
        val dec = when {
            up.contains("JPY") -> 3
            up.startsWith("XAG") || up.startsWith("WTICO") || up.startsWith("BCO") || up.startsWith("NATGAS") -> 3
            up.startsWith("XAU") || up.contains("US30") || up.contains("NAS100") || up.contains("SPX500") -> 2
            isCryptoSymbol(up) -> when {
                price <= 0.0 -> 2
                price >= 100.0 -> 2
                price >= 1.0 -> 4
                price >= 0.01 -> 5
                price >= 0.001 -> 6
                else -> 8
            }
            price > 50.0 -> 2
            else -> 5
        }
        return String.format(Locale.US, "%.${dec}f", price)
    }
}
