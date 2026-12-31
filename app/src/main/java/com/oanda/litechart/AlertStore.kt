package com.oanda.litechart

import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persistent store for price alerts.
 *
 * All alerts are stored as a JSON array in SharedPreferences under
 * `price_alerts_v1`. Every mutation broadcasts `ACTION_REFRESH` so the
 * UI and any monitoring component stay in sync.
 */
object AlertStore {
    val lock = Any()
    private const val PREFS_NAME = "oanda_prefs"
    private const val KEY_ALERTS = "price_alerts_v1"
    const val ACTION_REFRESH = "com.oanda.litechart.REFRESH_ALERTS"

    fun load(context: Context): JSONArray = synchronized(lock) {
        val raw = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ALERTS, "[]") ?: "[]"
        try {
            JSONArray(raw)
        } catch (_: Exception) {
            JSONArray()
        }
    }

    fun save(context: Context, arr: JSONArray) {
        val appCtx = context.applicationContext
        synchronized(lock) {
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ALERTS, arr.toString())
                .apply()
        }
        appCtx.sendBroadcast(Intent(ACTION_REFRESH).setPackage(appCtx.packageName))
    }

    fun isValidAlert(o: JSONObject?): Boolean {
        if (o == null) return false
        val sym = o.optString("symbol", "").trim()
        val target = o.optDouble("target", Double.NaN)
        val dir = o.optString("dir", "")
        return sym.isNotEmpty() && target.isFinite() && target > 0.0 && (dir == "ABOVE" || dir == "BELOW")
    }

    fun activeAlertCount(context: Context): Int {
        val arr = load(context)
        var count = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (!isValidAlert(o)) continue
            if (o.optBoolean("armed", true) || o.optBoolean("repeat", false)) count++
        }
        return count
    }

    fun hasActiveAlerts(context: Context): Boolean = activeAlertCount(context) > 0

    fun <T> mutate(context: Context, commitSync: Boolean = false, block: (JSONArray) -> Pair<JSONArray, T>): T {
        val appCtx = context.applicationContext
        val result: T
        synchronized(lock) {
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val current = try {
                JSONArray(prefs.getString(KEY_ALERTS, "[]") ?: "[]")
            } catch (_: Exception) {
                JSONArray()
            }
            val (next, out) = block(current)
            val editor = prefs.edit().putString(KEY_ALERTS, next.toString())
            if (commitSync) editor.commit() else editor.apply()
            result = out
        }
        appCtx.sendBroadcast(Intent(ACTION_REFRESH).setPackage(appCtx.packageName))
        return result
    }
}
