package com.oanda.litechart

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.Worker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * Worker that polls current prices for all active price alerts and fires
 * notifications when targets are crossed.
 *
 * Enqueued periodically by AlertWorkerController whenever alerts are active.
 * Replaces the foreground-service polling loop in PriceAlertService (P3).
 */
class AlertPollWorker(context: Context, workerParams: WorkerParameters) : Worker(context, workerParams) {

    private data class AlertCandidate(
        val id: Long,
        val sym: String,
        val target: Double,
        val dir: String,
        val mode: String,
        val repeat: Boolean,
        val armed: Boolean,
        val lastFiredAtMs: Long
    )

    override fun doWork(): androidx.work.ListenableWorker.Result {
        return runBlocking {
            val context = applicationContext
            val alerts = AlertStore.load(context)
            if (alerts.length() == 0) {
                androidx.work.ListenableWorker.Result.success()
            } else {
                processAlerts(context, alerts)
            }
        }
    }

    private suspend fun processAlerts(context: Context, alerts: JSONArray): androidx.work.ListenableWorker.Result {
        // Collect unique symbols that have armed/repeating alerts
        val symbolsNeeded = mutableSetOf<String>()
        for (i in 0 until alerts.length()) {
            val o = alerts.optJSONObject(i) ?: continue
            if (!AlertStore.isValidAlert(o)) continue
            if (!o.optBoolean("armed", true) && !o.optBoolean("repeat", false)) continue
            val sym = o.optString("symbol", "").trim().uppercase(java.util.Locale.US)
            if (sym.isNotEmpty()) symbolsNeeded.add(sym)
        }
        if (symbolsNeeded.isEmpty()) return androidx.work.ListenableWorker.Result.success()

        val token = OandaTokenStore.getToken(context)
        val prefs = context.getSharedPreferences("oanda_prefs", Context.MODE_PRIVATE)
        val isLive = prefs.getBoolean("is_live", false)

        // Fetch current prices for all symbols
        val quotes = fetchQuotes(symbolsNeeded.toList(), token, isLive)
        if (quotes.isEmpty()) return androidx.work.ListenableWorker.Result.success()

        val nowMs = System.currentTimeMillis()
        val hitCandidates = mutableListOf<AlertCandidate>()
        val rearmIds = mutableSetOf<Long>()

        for (i in 0 until alerts.length()) {
            val a = alerts.optJSONObject(i) ?: continue
            if (!AlertStore.isValidAlert(a)) continue
            val sym = a.optString("symbol", "").trim().uppercase(java.util.Locale.US)
            val target = a.optDouble("target", Double.NaN)
            val dir = a.optString("dir", "")
            val mode = a.optString("triggerMode", "MID").uppercase(java.util.Locale.US)
            val repeat = a.optBoolean("repeat", false)
            val armed = a.optBoolean("armed", true)
            val lastFiredAtMs = a.optLong("lastFiredAtMs", 0L)
            val id = a.optLong("id", Long.MIN_VALUE)

            val curPrice = quotes[sym] ?: continue
            val cur = priceForMode(curPrice, mode)
            if (!cur.isFinite() || cur <= 0.0) continue

            if (!armed) {
                if (repeat && (nowMs - lastFiredAtMs) >= 30_000L) {
                    val crossedBack = (dir == "ABOVE" && cur < target) || (dir == "BELOW" && cur > target)
                    if (crossedBack && id != Long.MIN_VALUE) rearmIds.add(id)
                }
                continue
            }
            val hit = (dir == "ABOVE" && cur >= target) || (dir == "BELOW" && cur <= target)
            if (hit) {
                hitCandidates.add(AlertCandidate(id, sym, target, dir, mode, repeat, armed, lastFiredAtMs))
            }
        }

        if (hitCandidates.isNotEmpty() || rearmIds.isNotEmpty()) {
            AlertStore.mutate(context, commitSync = true) { fresh ->
                val remaining = JSONArray()
                val pending = hitCandidates.toMutableList()
                val mutateNowMs = System.currentTimeMillis()
                for (i in 0 until fresh.length()) {
                    val item = fresh.optJSONObject(i) ?: continue
                    val itemId = item.optLong("id", Long.MIN_VALUE)
                    val itemSym = item.optString("symbol", "").trim().uppercase(java.util.Locale.US)
                    val itemTarget = item.optDouble("target", Double.NaN)
                    val itemDir = item.optString("dir", "")
                    val itemMode = item.optString("triggerMode", "MID").uppercase(java.util.Locale.US)
                    val itemRepeat = item.optBoolean("repeat", false)
                    val itemArmed = item.optBoolean("armed", true)

                    // Re-arm check
                    if (itemId != Long.MIN_VALUE && itemId in rearmIds) {
                        if (!itemArmed && itemRepeat) {
                            item.put("armed", true)
                        }
                        remaining.put(item)
                        continue
                    }

                    // Hit check
                    var matched = false
                    for (j in pending.indices) {
                        val cand = pending[j]
                        if (itemArmed &&
                            itemSym == cand.sym &&
                            abs(itemTarget - cand.target) < 1e-9 &&
                            itemDir == cand.dir &&
                            itemMode == cand.mode
                        ) {
                            pending.removeAt(j)
                            if (itemRepeat) {
                                item.put("armed", false)
                                item.put("lastFiredAtMs", mutateNowMs)
                            }
                            matched = true
                            break
                        }
                    }
                    if (!matched) remaining.put(item)
                }
                remaining to true
            }
        }

        return androidx.work.ListenableWorker.Result.success()
    }

    private suspend fun fetchQuotes(
        symbols: List<String>,
        token: String,
        isLive: Boolean
    ): Map<String, Double> {
        return try {
            val result = CompletableDeferred<MutableMap<String, Double>>()
            CoroutineScope(Dispatchers.IO).launch {
                val out = mutableMapOf<String, Double>()
                try {
                    val quotes = com.oanda.litechart.OandaClient.getInstance(
                        applicationContext
                    ).fetchWatchlistQuotes(token, isLive, symbols)
                    for ((sym, quote) in quotes) {
                        out[sym] = quote.price
                    }
                } catch (_: Exception) {}
                result.complete(out)
            }
            result.await()
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun priceForMode(price: Double, mode: String): Double {
        return when {
            mode.uppercase(java.util.Locale.US) == "BID" -> price
            mode.uppercase(java.util.Locale.US) == "ASK" -> price
            else -> price
        }
    }
}
