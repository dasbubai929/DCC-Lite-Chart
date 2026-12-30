package com.oanda.litechart

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Repository for market watchlist persistence.
 *
 * Handles loading/saving the user's market list to SharedPreferences and
 * provides the default market set. Selection state (currentMarketIdx) is
 * owned by the ViewModel, not the repository.
 */
class MarketRepository(private val context: Context) {

    private val prefs: SharedPreferences by lazy {
        context.applicationContext.getSharedPreferences("oanda_prefs", Context.MODE_PRIVATE)
    }

    companion object {
        private const val KEY_MARKETS = "markets_v1"
        private const val KEY_LAST_SYMBOL = "last_symbol"
        private const val KEY_LAST_TF = "last_tf"
    }

    data class Market(var symbol: String, var name: String)

    /** Default built-in markets used when no saved watchlist exists. */
    fun defaultMarkets(): List<Market> {
        val syms = listOf(
            "XAU_USD", "XAG_USD", "EUR_USD", "GBP_USD", "USD_JPY", "AUD_USD", "USD_CAD", "GBP_JPY",
            "NAS100_USD", "US30_USD", "SPX500_USD", "BTC_USD", "ETH_USD"
        )
        return syms.map { Market(it, it) }
    }

    /** Load saved markets, falling back to defaults if none or corrupt. */
    fun loadMarkets(): MutableList<Market> {
        val markets = mutableListOf<Market>()
        val seen = mutableSetOf<String>()
        val raw = prefs.getString(KEY_MARKETS, null)
        if (raw != null) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val sym = o.optString("s", "").trim().uppercase(Locale.US)
                    val nm = o.optString("n", "").trim()
                    if (sym.isNotEmpty() && seen.add(sym)) {
                        markets.add(Market(sym, nm.ifEmpty { sym }))
                    }
                }
            } catch (e: Exception) {
                markets.clear()
            }
        }
        if (markets.isEmpty()) markets.addAll(defaultMarkets())
        return markets
    }

    /** Persist the full market list. */
    fun saveMarkets(markets: List<Market>) {
        val arr = JSONArray()
        for (m in markets) {
            arr.put(JSONObject().apply {
                put("s", m.symbol)
                put("n", m.name)
            })
        }
        prefs.edit().putString(KEY_MARKETS, arr.toString()).apply()
    }

    /** Last selected symbol, or empty string if none. */
    fun getLastSymbol(): String = prefs.getString(KEY_LAST_SYMBOL, "") ?: ""

    /** Last selected timeframe, or "M5" if none. */
    fun getLastTimeframe(): String = prefs.getString(KEY_LAST_TF, "M5") ?: "M5"

    /** Persist the last selected symbol. */
    fun saveLastSymbol(symbol: String) {
        prefs.edit().putString(KEY_LAST_SYMBOL, symbol).apply()
    }

    /** Persist the last selected timeframe. */
    fun saveLastTimeframe(tf: String) {
        prefs.edit().putString(KEY_LAST_TF, tf).apply()
    }
}
