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
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PriceAlertService : Service() {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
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
        createChannels()
        startForeground(NOTIF_BG_ID, buildBgNotification(0))
        startMonitoringLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val alerts = loadAlerts()
        if (alerts.length() == 0) {
            stopSelf()
            return START_NOT_STICKY
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_BG_ID, buildBgNotification(alerts.length()))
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

    private fun fireTriggeredNotification(symbol: String, targetPrice: Double, currentPrice: Double, direction: String) {
        val notifId = notifSeq.incrementAndGet()
        val pi = PendingIntent.getActivity(
            this, notifId,
            Intent(this, MainActivity::class.java).apply {
                putExtra("open_symbol", symbol)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_ALERT)
            .setContentTitle("Price Alert: $symbol")
            .setContentText("Price crossed $direction $targetPrice (Current:$currentPrice)")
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
        sendBroadcast(Intent(ACTION_REFRESH))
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

    private var cachedAccountId: String? = null
    private var cachedAccountKey: String = ""

    private fun resolveOandaAccountId(token: String, host: String): String? {
        val acctKey = "$token|$host"
        val known = cachedAccountId
        if (known != null && cachedAccountKey == acctKey) return known
        return try {
            val req = Request.Builder()
                .url("https://$host/v3/accounts")
                .header("Authorization", "Bearer $token")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val root = JSONObject(resp.body?.string() ?: return null)
                val accounts = root.getJSONArray("accounts")
                if (accounts.length() == 0) return null
                val id = accounts.getJSONObject(0).getString("id")
                cachedAccountId = id
                cachedAccountKey = acctKey
                id
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchOandaBatchPrices(symbols: List<String>): Map<String, Double> {
        val out = mutableMapOf<String, Double>()
        if (symbols.isEmpty()) return out
        val p = prefs()
        val savedToken = p.getString("token", "") ?: ""
        val token = if (savedToken.isNotBlank()) savedToken else "1514dc4e747c0eeaad7db3796370712e-daaf0f62d7e4583b4a5cab1e1acff1b1"
        val isLive = p.getBoolean("is_live", false)
        val host = if (isLive) "api-fxtrade.oanda.com" else "api-fxpractice.oanda.com"
        val accountId = resolveOandaAccountId(token, host)
        if (accountId != null) {
            try {
                val joined = java.net.URLEncoder.encode(symbols.joinToString(","), "UTF-8")
                val req = Request.Builder()
                    .url("https://$host/v3/accounts/$accountId/pricing?instruments=$joined")
                    .header("Authorization", "Bearer $token")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val root = JSONObject(resp.body?.string() ?: "")
                        val prices = root.optJSONArray("prices") ?: JSONArray()
                        for (i in 0 until prices.length()) {
                            val item = prices.getJSONObject(i)
                            val sym = item.optString("instrument", "")
                            val bids = item.optJSONArray("bids")
                            val asks = item.optJSONArray("asks")
                            if (sym.isNotEmpty() && bids != null && asks != null && bids.length() > 0 && asks.length() > 0) {
                                val bid = bids.getJSONObject(0).getString("price").toDouble()
                                val ask = asks.getJSONObject(0).getString("price").toDouble()
                                out[sym] = (bid + ask) / 2.0
                            }
                        }
                        if (out.isNotEmpty()) return out
                    }
                }
            } catch (_: Exception) {
            }
        }
        // Fallback to individual S5 candle requests if batched pricing fails.
        for (sym in symbols) {
            fetchLatestPrice(sym)?.let { out[sym] = it }
        }
        return out
    }

    private fun fetchLatestPrice(symbol: String): Double? {
        return try {
            if (isCrypto(symbol)) {
                val bSym = toBinanceSym(symbol)
                val req = Request.Builder()
                    .url("https://api.binance.com/api/v3/ticker/price?symbol=$bSym")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return null
                    val obj = JSONObject(resp.body?.string() ?: return null)
                    obj.getString("price").toDouble()
                }
            } else {
                val p = prefs()
                val savedToken = p.getString("token", "") ?: ""
                val token = if (savedToken.isNotBlank()) savedToken else "1514dc4e747c0eeaad7db3796370712e-daaf0f62d7e4583b4a5cab1e1acff1b1"
                val isLive = p.getBoolean("is_live", false)
                val host = if (isLive) "api-fxtrade.oanda.com" else "api-fxpractice.oanda.com"
                val req = Request.Builder()
                    .url("https://$host/v3/instruments/$symbol/candles?granularity=S5&count=1&price=M")
                    .header("Authorization", "Bearer $token")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return null
                    val root = JSONObject(resp.body?.string() ?: return null)
                    val candles = root.getJSONArray("candles")
                    if (candles.length() == 0) return null
                    candles.getJSONObject(0).getJSONObject("mid").getString("c").toDouble()
                }
            }
        } catch (e: Exception) {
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

    private fun startMonitoringLoop() {
        scope.launch {
            while (isActive) {
                val alerts = loadAlerts()
                if (alerts.length() == 0) {
                    stopSelf()
                    break
                }

                if (!isNetworkAvailable()) {
                    delay(10_000)
                    continue
                }

                val symbolsNeeded = mutableSetOf<String>()
                for (i in 0 until alerts.length()) {
                    symbolsNeeded.add(alerts.getJSONObject(i).getString("symbol"))
                }

                val latestPrices = mutableMapOf<String, Double>()
                val oandaSymbols = symbolsNeeded.filter { !isCrypto(it) }
                val cryptoSymbols = symbolsNeeded.filter { isCrypto(it) }
                val oandaClosed = isOandaMarketClosedUtc()
                if (oandaSymbols.isNotEmpty() && !oandaClosed) {
                    latestPrices.putAll(fetchOandaBatchPrices(oandaSymbols))
                }
                for (sym in cryptoSymbols) {
                    fetchLatestPrice(sym)?.let { latestPrices[sym] = it }
                }

                val remaining = JSONArray()
                var changed = false

                for (i in 0 until alerts.length()) {
                    val a = alerts.getJSONObject(i)
                    val sym = a.getString("symbol")
                    val target = a.getDouble("target")
                    val dir = a.getString("dir") // "ABOVE" or "BELOW"
                    val cur = latestPrices[sym]

                    if (cur != null) {
                        val hit = (dir == "ABOVE" && cur >= target) || (dir == "BELOW" && cur <= target)
                        if (hit) {
                            fireTriggeredNotification(sym, target, cur, if (dir == "ABOVE") "above" else "below")
                            changed = true
                            continue // Auto-delete by not adding to remaining
                        }
                    }
                    remaining.put(a)
                }

                if (changed) {
                    saveAlerts(remaining)
                    if (remaining.length() == 0) {
                        stopSelf()
                        break
                    } else {
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                        nm.notify(NOTIF_BG_ID, buildBgNotification(remaining.length()))
                    }
                }

                val onlyOandaWaiting = oandaClosed && cryptoSymbols.isEmpty()
                delay(if (onlyOandaWaiting) 60_000 else 2_500)
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
