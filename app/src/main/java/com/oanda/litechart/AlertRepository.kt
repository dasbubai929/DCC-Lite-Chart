package com.oanda.litechart

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Repository for price alerts.
 *
 * Encapsulates alert CRUD, badge updates, chart sync, and alert-service
 * coordination. All persistence is delegated to AlertStore.
 */
class AlertRepository(private val context: Context) {

    /** Load all alerts as a JSONArray. */
    fun loadAlerts(): JSONArray = AlertStore.load(context)

    /** Number of active alerts for the current symbol. */
    fun alertCountForSymbol(symbol: String): Int {
        val arr = loadAlerts()
        var count = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("symbol", "") == symbol) count++
        }
        return count
    }

    /** Whether any alerts exist at all. */
    fun hasActiveAlerts(): Boolean = AlertStore.hasActiveAlerts(context)

    /** Mutate alerts atomically. */
    fun <T> mutate(commitSync: Boolean = false, block: (JSONArray) -> Pair<JSONArray, T>): T =
        AlertStore.mutate(context, commitSync, block)

    /** Filter alerts to those matching the given symbol. */
    fun filterAlertsBySymbol(arr: JSONArray, symbol: String): JSONArray {
        val filtered = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("symbol", "") == symbol) {
                filtered.put(o)
            }
        }
        return filtered
    }
}
