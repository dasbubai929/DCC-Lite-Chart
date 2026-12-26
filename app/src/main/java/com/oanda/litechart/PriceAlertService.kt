package com.oanda.litechart

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PriceAlertService : Service() {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val wakeChannel = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var loopJob: Job? = null
    private val notifSeq = AtomicInteger(2000)
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    companion object {
        const val CHANNEL_BG = "litechart_bg_monitor"
        const val CHANNEL_ALERT = "litechart_price_alerts"
        const val NOTIF_BG_ID = 1001
        const val ACTION_REFRESH = "com.oanda.litechart.REFRESH_ALERTS"
    }

    override fun onCreate() {
        super.onCreate()
        val savedSeq = prefs().getInt("alert_notif_seq", 2000)
        notifSeq.set(if (savedSeq in 2000..999_999_999) savedSeq else 2000)
        createChannels()
        startForeground(NOTIF_BG_ID, buildBgNotification(0))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val alerts = loadAlerts()
        if (alerts.length() == 0) {
            stopSelf()
            return START_NOT_STICKY
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_BG_ID, buildBgNotification(alerts.length()))
        ensureMonitoringLoop()
        wakeChannel.trySend(Unit)
        return START_STICKY
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val bgChan = NotificationChannel(
                CHANNEL_BG,
                "Background Price Monitor",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps price alerts active while app is minimized"
                setShowBadge(false)
            }
            val alertChan = NotificationChannel(
                CHANNEL_ALERT,
                "Price Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Triggered market price notifications"
                enableVibration(true)
            }
            nm.createNotificationChannel(bgChan)
            nm.createNotificationChannel(alertChan)
        }
    }

    private fun buildBgNotification(count: Int): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_BG)
            .setContentTitle("Lite Charts Alert Monitor")
            .setContentText("Watching $count active price alert${if (count == 1) "" else "s"}")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun formatPrice(symbol: String, price: Double): String {
        val up = symbol.uppercase()
        val dec = when {
            up.contains("JPY") -> 3
            up.startsWith("XAG") -> 3
            up.startsWith("XAU") || up.contains("US30") || up.contains("NAS100") || up.contains("SPX500") || isCrypto(up) || price > 50.0 -> 2
            else -> 5
        }
        return String.format(java.util.Locale.US, "%.${dec}f", price)
    }

    private fun fireTriggeredNotification(symbol: String, targetPrice: Double, currentPrice: Double, direction: String) {
        val nextId = notifSeq.incrementAndGet()
        val notifId = if (nextId in 2000..999_999_999) nextId else {
            notifSeq.set(2000)
            2000
        }
        prefs().edit().putInt("alert_notif_seq", notifId).apply()
        val targetStr = formatPrice(symbol, targetPrice)
        val curStr = formatPrice(symbol, currentPrice)
        val pi = PendingIntent.getActivity(
            this, notifId,
            Intent(this, MainActivity::class.java).apply {
                putExtra("open_symbol", symbol)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_ALERT)
            .setContentTitle("Price Alert: $symbol")
            .setContentText("Price crossed $direction $targetStr (Current: $curStr)")
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(notifId, notif)
    }

    private fun prefs() = getSharedPreferences("oanda_prefs", Context.MODE_PRIVATE)

    private fun loadAlerts(): JSONArray {
        val raw = prefs().getString("price_alerts_v1", "[]") ?: "[]"
        return try { JSONArray(raw) } catch (e: Exception) { JSONArray() }
    }

    private fun saveAlerts(arr: JSONArray) {
        prefs().edit().putString("price_alerts_v1", arr.toString()).apply()
        sendBroadcast(Intent(ACTION_REFRESH).setPackage(packageName))
    }

    private fun isCrypto(sym: String): Boolean {
        val up = sym.uppercase()
        return up == "BTC_USD" || up == "ETH_USD" || up.endsWith("USDT") || up.endsWith("USDC")
    }

    private fun toBinanceSym(sym: String): String {
        val up = sym.uppercase()
        return when (up) {
            "BTC_USD" -> "BTCUSDT"
            "ETH_USD" -> "ETHUSDT"
            else -> up.replace("_", "")
        }
    }

    @Volatile private var cachedAccount: Pair<String, String>? = null
    @Volatile private var lastAuthWarnToken: String = ""
    @Volatile private var authBackoffUntilMs: Long = 0L
    @Volatile private var consecutiveErrors: Int = 0

    private fun handleOandaAuthError(token: String, host: String, code: Int) {
        val warnKey = "$token|$host"
        if (lastAuthWarnToken != warnKey) {
            lastAuthWarnToken = warnKey
            cachedAccount = null
            val pi = PendingIntent.getActivity(
                this, 1002,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notif = NotificationCompat.Builder(this, CHANNEL_ALERT)
                .setContentTitle("OANDA Alert Monitor Paused")
                .setContentText("API token rejected (HTTP $code). Open Lite Charts to update your token.")
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(1002, notif)
        }
        authBackoffUntilMs = System.currentTimeMillis() + 30L * 60L * 1000L
    }

    private fun resolveOandaAccountId(token: String, host: String): String? {
        val acctKey = "$token|$host"
        val known = cachedAccount
        if (known != null && known.first == acctKey) return known.second
        return try {
            val req = Request.Builder()
                .url("https://$host/v3/accounts")
                .header("Authorization", "Bearer $token")
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) {
                    handleOandaAuthError(token, host, resp.code)
                    return null
                }
                if (!resp.isSuccessful) {
                    consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(6)
                    return null
                }
                val root = JSONObject(resp.body?.string() ?: return null)
                val accounts = root.optJSONArray("accounts") ?: return null
                if (accounts.length() == 0) return null
                val id = accounts.optJSONObject(0)?.optString("id", "")?.trim() ?: ""
                if (id.isEmpty()) return null
                cachedAccount = acctKey to id
                id
            }
        } catch (_: Exception) {
            consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(6)
            null
        }
    }

    private fun fetchOandaBatchPrices(symbols: List<String>): Map<String, Double> {
        val out = mutableMapOf<String, Double>()
        if (symbols.isEmpty()) return out
        val p = prefs()
        val token = p.getString("token", "")?.trim() ?: ""
        if (token.isBlank()) return out
        val isLive = p.getBoolean("is_live", false)
        val host = if (isLive) "api-fxtrade.oanda.com" else "api-fxpractice.oanda.com"
        val warnKey = "$token|$host"
        if (lastAuthWarnToken != warnKey) {
            authBackoffUntilMs = 0L
        } else if (System.currentTimeMillis() < authBackoffUntilMs) {
            return out
        }
        val accountId = resolveOandaAccountId(token, host)
        if (System.currentTimeMillis() < authBackoffUntilMs) return out
        if (accountId != null) {
            try {
                val joined = URLEncoder.encode(symbols.joinToString(","), "UTF-8")
                val req = Request.Builder()
                    .url("https://$host/v3/accounts/$accountId/pricing?instruments=$joined")
                    .header("Authorization", "Bearer $token")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.code == 401 || resp.code == 403) {
                        handleOandaAuthError(token, host, resp.code)
                        return out
                    }
                    if (resp.isSuccessful) {
                        val root = JSONObject(resp.body?.string() ?: "")
                        val prices = root.optJSONArray("prices") ?: JSONArray()
                        for (i in 0 until prices.length()) {
                            try {
                                val item = prices.optJSONObject(i) ?: continue
                                val sym = item.optString("instrument", "")
                                val bids = item.optJSONArray("bids")
                                val asks = item.optJSONArray("asks")
                                if (sym.isNotEmpty() && bids != null && asks != null && bids.length() > 0 && asks.length() > 0) {
                                    val bid = bids.optJSONObject(0)?.optString("price", "")?.toDoubleOrNull()
                                    val ask = asks.optJSONObject(0)?.optString("price", "")?.toDoubleOrNull()
                                    if (bid != null && ask != null && bid.isFinite() && ask.isFinite() && bid > 0.0 && ask > 0.0) {
                                        val mid = (bid + ask) / 2.0
                                        if (mid.isFinite() && mid > 0.0) out[sym] = mid
                                    }
                                }
                            } catch (_: Exception) {
                            }
                        }
                        if (out.isNotEmpty()) {
                            if (lastAuthWarnToken == warnKey) lastAuthWarnToken = ""
                            authBackoffUntilMs = 0L
                            consecutiveErrors = 0
                            return out
                        }
                    } else {
                        consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(6)
                    }
                }
            } catch (_: Exception) {
                consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(6)
            }
        }
        // Fallback to individual S5 candle requests if batched pricing fails.
        for (sym in symbols) {
            if (System.currentTimeMillis() < authBackoffUntilMs) break
            fetchLatestPrice(sym)?.let { out[sym] = it }
        }
        return out
    }

    private fun fetchLatestPrice(symbol: String): Double? {
        return try {
            if (isCrypto(symbol)) {
                val bSym = URLEncoder.encode(toBinanceSym(symbol), "UTF-8")
                val req = Request.Builder()
                    .url("https://api.binance.com/api/v3/ticker/price?symbol=$bSym")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(6)
                        return null
                    }
                    val obj = JSONObject(resp.body?.string() ?: return null)
                    val p = obj.optString("price", "").toDoubleOrNull()
                    if (p != null && p.isFinite() && p > 0.0) {
                        consecutiveErrors = 0
                        p
                    } else null
                }
            } else {
                val p = prefs()
                val token = p.getString("token", "")?.trim() ?: ""
                if (token.isBlank()) return null
                val isLive = p.getBoolean("is_live", false)
                val host = if (isLive) "api-fxtrade.oanda.com" else "api-fxpractice.oanda.com"
                val warnKey = "$token|$host"
                if (lastAuthWarnToken == warnKey && System.currentTimeMillis() < authBackoffUntilMs) return null
                val encSym = URLEncoder.encode(symbol, "UTF-8")
                val req = Request.Builder()
                    .url("https://$host/v3/instruments/$encSym/candles?granularity=S5&count=1&price=M")
                    .header("Authorization", "Bearer $token")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.code == 401 || resp.code == 403) {
                        handleOandaAuthError(token, host, resp.code)
                        return null
                    }
                    if (!resp.isSuccessful) {
                        consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(6)
                        return null
                    }
                    val root = JSONObject(resp.body?.string() ?: return null)
                    val candles = root.optJSONArray("candles") ?: return null
                    if (candles.length() == 0) return null
                    val close = candles.optJSONObject(0)?.optJSONObject("mid")?.optString("c", "")?.toDoubleOrNull()
                    if (close != null && close.isFinite() && close > 0.0) {
                        if (lastAuthWarnToken == warnKey) lastAuthWarnToken = ""
                        authBackoffUntilMs = 0L
                        consecutiveErrors = 0
                        close
                    } else null
                }
            }
        } catch (_: Exception) {
            consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(6)
            null
        }
    }

    private fun isNetworkAvailable(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }

    private fun isOandaMarketClosedUtc(): Boolean {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        return (dow == Calendar.FRIDAY && hour >= 22) ||
            dow == Calendar.SATURDAY ||
            (dow == Calendar.SUNDAY && hour < 21)
    }

    private fun ensureMonitoringLoop() {
        if (loopJob?.isActive == true) return
        loopJob = scope.launch {
            while (isActive) {
                var sleepMs = 2_500L
                try {
                    val alerts = loadAlerts()
                    if (alerts.length() == 0) {
                        stopSelf()
                        break
                    }

                    if (!isNetworkAvailable()) {
                        withTimeoutOrNull(10_000L) { wakeChannel.receive() }
                        continue
                    }

                    val symbolsNeeded = mutableSetOf<String>()
                    for (i in 0 until alerts.length()) {
                        val o = alerts.optJSONObject(i) ?: continue
                        val sym = o.optString("symbol", "").trim()
                        if (sym.isNotEmpty()) symbolsNeeded.add(sym)
                    }

                    val latestPrices = mutableMapOf<String, Double>()
                    val oandaSymbols = symbolsNeeded.filter { !isCrypto(it) }
                    val cryptoSymbols = symbolsNeeded.filter { isCrypto(it) }
                    val oandaClosed = isOandaMarketClosedUtc()
                    val hasOandaToken = prefs().getString("token", "")?.isNotBlank() == true
                    if (oandaSymbols.isNotEmpty() && !oandaClosed && hasOandaToken) {
                        latestPrices.putAll(fetchOandaBatchPrices(oandaSymbols))
                    }
                    for (sym in cryptoSymbols) {
                        fetchLatestPrice(sym)?.let { latestPrices[sym] = it }
                    }

                    val triggeredIds = mutableSetOf<Long>()
                    val triggeredFallbacks = mutableSetOf<String>()
                    var changed = false

                    for (i in 0 until alerts.length()) {
                        val a = alerts.optJSONObject(i) ?: continue
                        val sym = a.optString("symbol", "").trim()
                        val target = a.optDouble("target", Double.NaN)
                        val dir = a.optString("dir", "") // "ABOVE" or "BELOW"
                        if (sym.isEmpty() || !target.isFinite() || target <= 0.0 || (dir != "ABOVE" && dir != "BELOW")) {
                            continue
                        }
                        val cur = latestPrices[sym]

                        if (cur != null && cur.isFinite() && cur > 0.0) {
                            val hit = (dir == "ABOVE" && cur >= target) || (dir == "BELOW" && cur <= target)
                            if (hit) {
                                fireTriggeredNotification(sym, target, cur, if (dir == "ABOVE") "above" else "below")
                                val id = a.optLong("id", Long.MIN_VALUE)
                                if (id != Long.MIN_VALUE) triggeredIds.add(id)
                                else triggeredFallbacks.add("$sym|$target|$dir")
                                changed = true
                            }
                        }
                    }

                    if (changed) {
                        val fresh = loadAlerts()
                        val remaining = JSONArray()
                        for (i in 0 until fresh.length()) {
                            val a = fresh.optJSONObject(i) ?: continue
                            val id = a.optLong("id", Long.MIN_VALUE)
                            val key = "${a.optString("symbol", "").trim()}|${a.optDouble("target", Double.NaN)}|${a.optString("dir", "")}"
                            val isTriggered = (id != Long.MIN_VALUE && id in triggeredIds) || (id == Long.MIN_VALUE && key in triggeredFallbacks)
                            if (!isTriggered) remaining.put(a)
                        }
                        saveAlerts(remaining)
                        if (remaining.length() == 0) {
                            stopSelf()
                            break
                        } else {
                            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                            nm.notify(NOTIF_BG_ID, buildBgNotification(remaining.length()))
                        }
                    }

                    val onlyOandaWaiting = (oandaClosed || !hasOandaToken) && cryptoSymbols.isEmpty()
                    sleepMs = when {
                        onlyOandaWaiting -> 60_000L
                        consecutiveErrors > 0 -> (2_500L shl consecutiveErrors.coerceAtMost(5)).coerceAtMost(60_000L)
                        else -> 2_500L
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(6)
                    sleepMs = (2_500L shl consecutiveErrors.coerceAtMost(5)).coerceAtMost(60_000L)
                }
                withTimeoutOrNull(sleepMs) { wakeChannel.receive() }
            }
        }
    }

    override fun onDestroy() {
        wakeChannel.close()
        scope.cancel()
        client.dispatcher.cancelAll()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
