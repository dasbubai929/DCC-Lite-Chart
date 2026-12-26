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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal object AlertStore {
    val lock = Any()
    private const val PREFS_NAME = "oanda_prefs"
    private const val KEY_ALERTS = "price_alerts_v1"

    fun load(context: Context): JSONArray = synchronized(lock) {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ALERTS, "[]") ?: "[]"
        try {
            JSONArray(raw)
        } catch (_: Exception) {
            JSONArray()
        }
    }

    fun save(context: Context, arr: JSONArray) {
        synchronized(lock) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ALERTS, arr.toString())
                .apply()
        }
        context.sendBroadcast(Intent(PriceAlertService.ACTION_REFRESH).setPackage(context.packageName))
    }

    fun <T> mutate(context: Context, block: (JSONArray) -> Pair<JSONArray, T>): T {
        val result: T
        synchronized(lock) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val current = try {
                JSONArray(prefs.getString(KEY_ALERTS, "[]") ?: "[]")
            } catch (_: Exception) {
                JSONArray()
            }
            val (next, out) = block(current)
            prefs.edit().putString(KEY_ALERTS, next.toString()).apply()
            result = out
        }
        context.sendBroadcast(Intent(PriceAlertService.ACTION_REFRESH).setPackage(context.packageName))
        return result
    }
}

class PriceAlertService : Service() {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val wakeChannel = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var loopJob: Job? = null
    @Volatile private var lastStartId: Int = 0
    private val notifSeq = AtomicInteger(2000)
    private val nyZoneId = ZoneId.of("America/New_York")
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    @Volatile private var cachedAccount: Pair<String, String>? = null
    @Volatile private var lastAuthWarnToken: String = ""
    @Volatile private var authBackoffUntilMs: Long = 0L
    @Volatile private var oandaErrors: Int = 0
    @Volatile private var binanceErrors: Int = 0

    companion object {
        const val CHANNEL_BG = "litechart_bg_monitor"
        const val CHANNEL_ALERT = "litechart_price_alerts"
        const val NOTIF_BG_ID = 1001
        const val ACTION_REFRESH = "com.oanda.litechart.REFRESH_ALERTS"
        const val EXTRA_RESET_AUTH_BACKOFF = "reset_auth_backoff"
    }

    override fun onCreate() {
        super.onCreate()
        val savedSeq = prefs().getInt("alert_notif_seq", 2000)
        notifSeq.set(if (savedSeq in 2000..999_999_999) savedSeq else 2000)
        createChannels()
        val initialCount = AlertStore.load(this).length()
        startForeground(NOTIF_BG_ID, buildBgNotification(initialCount))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.getBooleanExtra(EXTRA_RESET_AUTH_BACKOFF, false) == true) {
            lastAuthWarnToken = ""
            authBackoffUntilMs = 0L
            oandaErrors = 0
            cachedAccount = null
        }
        val alerts = AlertStore.load(this)
        if (alerts.length() == 0) {
            stopSelfResult(startId)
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
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(
            this, 0,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = if (count > 0) {
            "Watching $count active price alert${if (count == 1) "" else "s"}"
        } else {
            "Starting alert monitor…"
        }
        return NotificationCompat.Builder(this, CHANNEL_BG)
            .setContentTitle("Lite Charts Alert Monitor")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun nextNotifId(): Int {
        val id = notifSeq.updateAndGet { cur ->
            if (cur >= 999_999_999 || cur < 2000) 2000 else cur + 1
        }
        prefs().edit().putInt("alert_notif_seq", id).apply()
        return id
    }

    private fun formatPrice(symbol: String, price: Double): String {
        val up = symbol.uppercase(Locale.US)
        val dec = when {
            up.contains("JPY") -> 3
            up.startsWith("XAG") -> 3
            up.startsWith("XAU") || up.contains("US30") || up.contains("NAS100") || up.contains("SPX500") -> 2
            isCrypto(up) -> when {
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

    private fun fireTriggeredNotification(symbol: String, targetPrice: Double, currentPrice: Double, direction: String) {
        val notifId = nextNotifId()
        val targetStr = formatPrice(symbol, targetPrice)
        val curStr = formatPrice(symbol, currentPrice)
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("open_symbol", symbol)
        }
        val pi = PendingIntent.getActivity(
            this, notifId,
            openIntent,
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

    private fun isCrypto(sym: String): Boolean {
        val up = sym.uppercase(Locale.US)
        return up == "BTC_USD" || up == "ETH_USD" || up.endsWith("USDT") || up.endsWith("USDC")
    }

    private fun toBinanceSym(sym: String): String {
        val up = sym.uppercase(Locale.US)
        return when (up) {
            "BTC_USD" -> "BTCUSDT"
            "ETH_USD" -> "ETHUSDT"
            else -> up.replace("_", "")
        }
    }

    private suspend fun executeCallCancellable(request: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) cont.resume(response) else response.close()
                }
            })
        }

    private fun handleOandaAuthError(token: String, host: String, code: Int) {
        val warnKey = "$token|$host"
        if (lastAuthWarnToken != warnKey) {
            lastAuthWarnToken = warnKey
            cachedAccount = null
            val launchIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pi = PendingIntent.getActivity(
                this, 1002,
                launchIntent,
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

    private suspend fun resolveOandaAccountId(token: String, host: String): String? {
        val acctKey = "$token|$host"
        val known = cachedAccount
        if (known != null && known.first == acctKey) return known.second
        return try {
            val req = Request.Builder()
                .url("https://$host/v3/accounts")
                .header("Authorization", "Bearer $token")
                .build()
            executeCallCancellable(req).use { resp ->
                if (resp.code == 401 || resp.code == 403) {
                    handleOandaAuthError(token, host, resp.code)
                    return null
                }
                if (!resp.isSuccessful) return null
                val root = JSONObject(resp.body?.string() ?: return null)
                val accounts = root.optJSONArray("accounts") ?: return null
                if (accounts.length() == 0) return null
                val id = accounts.optJSONObject(0)?.optString("id", "")?.trim() ?: ""
                if (id.isEmpty()) return null
                cachedAccount = acctKey to id
                id
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchOandaBatchPrices(symbols: List<String>): Pair<Map<String, Double>, Boolean> {
        val out = mutableMapOf<String, Double>()
        if (symbols.isEmpty()) return out to false
        val p = prefs()
        val token = p.getString("token", "")?.trim() ?: ""
        if (token.isBlank()) return out to false
        val isLive = p.getBoolean("is_live", false)
        val host = if (isLive) "api-fxtrade.oanda.com" else "api-fxpractice.oanda.com"
        val warnKey = "$token|$host"
        if (lastAuthWarnToken != warnKey) {
            authBackoffUntilMs = 0L
        } else if (System.currentTimeMillis() < authBackoffUntilMs) {
            return out to false
        }
        var hadError = false
        val accountId = resolveOandaAccountId(token, host)
        if (System.currentTimeMillis() < authBackoffUntilMs) return out to false
        if (accountId != null) {
            try {
                val joined = URLEncoder.encode(symbols.joinToString(","), "UTF-8")
                val req = Request.Builder()
                    .url("https://$host/v3/accounts/$accountId/pricing?instruments=$joined")
                    .header("Authorization", "Bearer $token")
                    .build()
                executeCallCancellable(req).use { resp ->
                    if (resp.code == 401 || resp.code == 403) {
                        handleOandaAuthError(token, host, resp.code)
                        return out to false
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
                            return out to false
                        }
                    } else if (resp.code != 400) {
                        hadError = true
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                hadError = true
            }
        } else {
            hadError = true
        }
        // Fallback to individual S5 candle requests if batched pricing fails (e.g. one invalid symbol).
        for (sym in symbols) {
            if (System.currentTimeMillis() < authBackoffUntilMs) break
            val (price, err) = fetchOandaSinglePrice(sym, token, host, warnKey)
            if (price != null) out[sym] = price
            else if (err) hadError = true
        }
        return out to (out.isEmpty() && hadError)
    }

    private suspend fun fetchOandaSinglePrice(symbol: String, token: String, host: String, warnKey: String): Pair<Double?, Boolean> {
        return try {
            if (lastAuthWarnToken == warnKey && System.currentTimeMillis() < authBackoffUntilMs) return null to false
            val encSym = URLEncoder.encode(symbol, "UTF-8")
            val req = Request.Builder()
                .url("https://$host/v3/instruments/$encSym/candles?granularity=S5&count=1&price=M")
                .header("Authorization", "Bearer $token")
                .build()
            executeCallCancellable(req).use { resp ->
                if (resp.code == 401 || resp.code == 403) {
                    handleOandaAuthError(token, host, resp.code)
                    return null to false
                }
                if (!resp.isSuccessful) return null to (resp.code != 400)
                val root = JSONObject(resp.body?.string() ?: return null to true)
                val candles = root.optJSONArray("candles") ?: return null to false
                if (candles.length() == 0) return null to false
                val close = candles.optJSONObject(0)?.optJSONObject("mid")?.optString("c", "")?.toDoubleOrNull()
                if (close != null && close.isFinite() && close > 0.0) {
                    if (lastAuthWarnToken == warnKey) lastAuthWarnToken = ""
                    authBackoffUntilMs = 0L
                    close to false
                } else null to false
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null to true
        }
    }

    private suspend fun fetchBinanceBatchPrices(symbols: List<String>): Pair<Map<String, Double>, Boolean> {
        val out = mutableMapOf<String, Double>()
        if (symbols.isEmpty()) return out to false
        val bToOrig = HashMap<String, MutableList<String>>()
        val bSyms = JSONArray()
        for (sym in symbols) {
            val bSym = toBinanceSym(sym)
            val list = bToOrig.getOrPut(bSym) { mutableListOf() }
            if (list.isEmpty()) bSyms.put(bSym)
            list.add(sym)
        }
        var batchBadRequest = false
        var hadError = false
        try {
            val encoded = URLEncoder.encode(bSyms.toString(), "UTF-8")
            val req = Request.Builder()
                .url("https://api.binance.com/api/v3/ticker/price?symbols=$encoded")
                .build()
            executeCallCancellable(req).use { resp ->
                if (resp.code == 400) {
                    batchBadRequest = true
                } else if (resp.isSuccessful) {
                    val arr = JSONArray(resp.body?.string() ?: "")
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val bSym = item.optString("symbol", "")
                        val price = item.optString("price", "").toDoubleOrNull() ?: continue
                        if (!price.isFinite() || price <= 0.0) continue
                        bToOrig[bSym]?.forEach { orig -> out[orig] = price }
                    }
                    if (out.isNotEmpty()) return out to false
                } else {
                    hadError = true
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            hadError = true
        }
        if (batchBadRequest) {
            for ((bSym, origList) in bToOrig) {
                try {
                    val req = Request.Builder()
                        .url("https://api.binance.com/api/v3/ticker/price?symbol=${URLEncoder.encode(bSym, "UTF-8")}")
                        .build()
                    executeCallCancellable(req).use { resp ->
                        if (!resp.isSuccessful) return@use
                        val obj = JSONObject(resp.body?.string() ?: return@use)
                        val price = obj.optString("price", "").toDoubleOrNull() ?: return@use
                        if (price.isFinite() && price > 0.0) {
                            origList.forEach { orig -> out[orig] = price }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    hadError = true
                }
            }
        }
        return out to (out.isEmpty() && hadError)
    }

    private fun isNetworkAvailable(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            true
        }
    }

    private fun isOandaMarketClosedNy(): Boolean {
        val zdt = ZonedDateTime.ofInstant(Instant.now(), nyZoneId)
        val dow = zdt.dayOfWeek.value // 1=Mon .. 7=Sun
        return (dow == 5 && zdt.hour >= 17) ||
            dow == 6 ||
            (dow == 7 && zdt.hour < 17)
    }

    private fun tryStopIfEmpty(): Boolean {
        synchronized(AlertStore.lock) {
            if (AlertStore.load(this).length() == 0) {
                val sid = lastStartId
                if (sid > 0) stopSelfResult(sid) else stopSelf()
                return true
            }
        }
        return false
    }

    private fun ensureMonitoringLoop() {
        synchronized(this) {
            if (loopJob?.isActive == true) return
            loopJob = scope.launch {
                try {
                    while (isActive) {
                        var sleepMs = 2_500L
                        try {
                            val alerts = AlertStore.load(this@PriceAlertService)
                            if (alerts.length() == 0) {
                                if (tryStopIfEmpty()) break
                                continue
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
                            val oandaClosed = isOandaMarketClosedNy()
                            val hasOandaToken = prefs().getString("token", "")?.isNotBlank() == true
                            if (oandaSymbols.isNotEmpty() && !oandaClosed && hasOandaToken) {
                                val (oPrices, oErr) = fetchOandaBatchPrices(oandaSymbols)
                                latestPrices.putAll(oPrices)
                                oandaErrors = if (oErr) (oandaErrors + 1).coerceAtMost(6) else 0
                            } else {
                                oandaErrors = 0
                            }
                            if (cryptoSymbols.isNotEmpty()) {
                                val (bPrices, bErr) = fetchBinanceBatchPrices(cryptoSymbols)
                                latestPrices.putAll(bPrices)
                                binanceErrors = if (bErr) (binanceErrors + 1).coerceAtMost(6) else 0
                            } else {
                                binanceErrors = 0
                            }

                            val hitCandidates = mutableListOf<Triple<Long, String, Pair<Double, String>>>()
                            for (i in 0 until alerts.length()) {
                                val a = alerts.optJSONObject(i) ?: continue
                                val sym = a.optString("symbol", "").trim()
                                val target = a.optDouble("target", Double.NaN)
                                val dir = a.optString("dir", "")
                                if (sym.isEmpty() || !target.isFinite() || target <= 0.0 || (dir != "ABOVE" && dir != "BELOW")) {
                                    continue
                                }
                                val cur = latestPrices[sym] ?: continue
                                if (cur.isFinite() && cur > 0.0) {
                                    val hit = (dir == "ABOVE" && cur >= target) || (dir == "BELOW" && cur <= target)
                                    if (hit) {
                                        val id = a.optLong("id", Long.MIN_VALUE)
                                        hitCandidates.add(Triple(id, sym, target to dir))
                                    }
                                }
                            }

                            if (hitCandidates.isNotEmpty()) {
                                // Atomically remove only alerts that STILL exist in storage,
                                // then notify only for those actually removed (prevents ghost notifications).
                                val confirmed = AlertStore.mutate(this@PriceAlertService) { fresh ->
                                    val remaining = JSONArray()
                                    val fired = mutableListOf<Triple<String, Double, Pair<Double, String>>>()
                                    val pending = hitCandidates.toMutableList()
                                    for (i in 0 until fresh.length()) {
                                        val item = fresh.optJSONObject(i) ?: continue
                                        val itemId = item.optLong("id", Long.MIN_VALUE)
                                        val itemSym = item.optString("symbol", "").trim()
                                        val itemTarget = item.optDouble("target", Double.NaN)
                                        val itemDir = item.optString("dir", "")
                                        val matchIdx = pending.indexOfFirst { (candId, candSym, candTD) ->
                                            (candId != Long.MIN_VALUE && itemId == candId) ||
                                                (candId == Long.MIN_VALUE && itemSym == candSym && itemDir == candTD.second &&
                                                    kotlin.math.abs(itemTarget - candTD.first) < 1e-9)
                                        }
                                        if (matchIdx >= 0) {
                                            pending.removeAt(matchIdx)
                                            val cur = latestPrices[itemSym] ?: itemTarget
                                            fired.add(Triple(itemSym, itemTarget, cur to itemDir))
                                        } else {
                                            remaining.put(item)
                                        }
                                    }
                                    remaining to fired
                                }
                                for ((sym, target, curDir) in confirmed) {
                                    fireTriggeredNotification(sym, target, curDir.first, if (curDir.second == "ABOVE") "above" else "below")
                                }
                                val leftCount = AlertStore.load(this@PriceAlertService).length()
                                if (leftCount == 0) {
                                    if (tryStopIfEmpty()) break
                                } else {
                                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                                    nm.notify(NOTIF_BG_ID, buildBgNotification(leftCount))
                                }
                            }

                            val onlyOandaWaiting = (oandaClosed || !hasOandaToken) && cryptoSymbols.isEmpty()
                            val activeErr = when {
                                oandaSymbols.isNotEmpty() && !oandaClosed && hasOandaToken && cryptoSymbols.isNotEmpty() ->
                                    minOf(oandaErrors, binanceErrors)
                                cryptoSymbols.isNotEmpty() -> binanceErrors
                                else -> oandaErrors
                            }
                            sleepMs = when {
                                onlyOandaWaiting -> 60_000L
                                activeErr > 0 -> (2_500L shl activeErr.coerceAtMost(5)).coerceAtMost(60_000L)
                                else -> 2_500L
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                            oandaErrors = (oandaErrors + 1).coerceAtMost(6)
                            sleepMs = (2_500L shl oandaErrors.coerceAtMost(5)).coerceAtMost(60_000L)
                        }
                        withTimeoutOrNull(sleepMs) { wakeChannel.receive() }
                    }
                } finally {
                    synchronized(this@PriceAlertService) {
                        loopJob = null
                    }
                    if (isActive && AlertStore.load(this@PriceAlertService).length() > 0) {
                        ensureMonitoringLoop()
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        wakeChannel.close()
        scope.cancel()
        client.dispatcher.cancelAll()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
