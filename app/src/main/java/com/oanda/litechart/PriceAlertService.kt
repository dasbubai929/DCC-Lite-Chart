package com.oanda.litechart

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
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
        val result: T
        synchronized(lock) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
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

    private data class AlertQuote(val bid: Double, val ask: Double, val mid: Double) {
        fun priceFor(mode: String): Double = when (mode.uppercase(Locale.US)) {
            "BID" -> bid
            "ASK" -> ask
            else -> mid
        }
    }
    private data class HitCand(val id: Long, val sym: String, val target: Double, val dir: String, val triggerMode: String, val cur: Double)
    private data class FiredAlert(val sym: String, val target: Double, val cur: Double, val dir: String, val mode: String, val repeat: Boolean)

    @Volatile private var cachedAccount: Pair<String, String>? = null
    @Volatile private var lastAuthWarnToken: String = ""
    @Volatile private var lastSeenHost: String = ""
    @Volatile private var foregroundStarted: Boolean = false
    @Volatile private var authBackoffUntilMs: Long = 0L
    @Volatile private var tokenResetGen: Int = 0
    @Volatile private var oandaErrors: Int = 0
    @Volatile private var binanceErrors: Int = 0
    @Volatile private var nextOandaPollAtMs: Long = 0L
    @Volatile private var nextBinancePollAtMs: Long = 0L
    private val badSymbolUntilMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val hostCooldownUntilMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val badSymbolBackoffMs = 5L * 60L * 1000L
    private val maxQuoteAgeMs = 2L * 60L * 1000L
    private val repeatRearmCooldownMs = 30L * 1000L

    private fun parseRetryAfterMs(header: String?, minMs: Long, maxMs: Long): Long? {
        val raw = header?.trim() ?: return null
        val sec = raw.toLongOrNull()
        if (sec != null && sec > 0L) return (sec * 1000L).coerceIn(minMs, maxMs)
        return try {
            val dt = ZonedDateTime.parse(raw, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
            val diff = dt.toInstant().toEpochMilli() - System.currentTimeMillis()
            if (diff > 0L) diff.coerceIn(minMs, maxMs) else null
        } catch (_: Exception) {
            null
        }
    }

    private fun isQuoteFresh(timeStr: String): Boolean {
        if (timeStr.isBlank()) return false
        return try {
            val quoteMs = Instant.parse(timeStr).toEpochMilli()
            val ageMs = System.currentTimeMillis() - quoteMs
            ageMs <= maxQuoteAgeMs
        } catch (_: Exception) {
            false
        }
    }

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
        val initialCount = AlertStore.activeAlertCount(this)
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIF_BG_ID, buildBgNotification(initialCount), fgsType)
            foregroundStarted = true
        } catch (_: Exception) {
            // Guard against Android 14-16 foreground start restrictions on strict OEM states.
            foregroundStarted = false
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (!foregroundStarted) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (intent?.getBooleanExtra(EXTRA_RESET_AUTH_BACKOFF, false) == true) {
            tokenResetGen++
            lastAuthWarnToken = ""
            authBackoffUntilMs = 0L
            oandaErrors = 0
            nextOandaPollAtMs = 0L
            badSymbolUntilMs.clear()
            cachedAccount = null
        }
        val activeCount = AlertStore.activeAlertCount(this)
        if (activeCount == 0) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_BG_ID, buildBgNotification(activeCount))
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
            .setSmallIcon(R.drawable.ic_alert_chart)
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

    private fun formatPrice(symbol: String, price: Double): String = MarketSymbolUtils.formatPrice(symbol, price)

    private fun fireTriggeredNotification(symbol: String, targetPrice: Double, currentPrice: Double, direction: String, triggerMode: String = "MID", repeating: Boolean = false) {
        val notifId = nextNotifId()
        val targetStr = formatPrice(symbol, targetPrice)
        val curStr = formatPrice(symbol, currentPrice)
        val srcLabel = when (triggerMode.uppercase(Locale.US)) {
            "BID" -> "Bid"
            "ASK" -> "Ask"
            else -> "Price"
        }
        val suffix = if (repeating) " · Re-arms on cross back" else ""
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
            .setContentText("$srcLabel crossed $direction $targetStr (Current: $curStr)$suffix")
            .setSmallIcon(R.drawable.ic_alert_chart)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(notifId, notif)
    }

    private fun prefs() = getSharedPreferences("oanda_prefs", Context.MODE_PRIVATE)

    private fun isCrypto(sym: String): Boolean = MarketSymbolUtils.isCryptoSymbol(sym)

    private fun toBinanceSym(sym: String): String = MarketSymbolUtils.toBinanceSymbol(sym)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun executeCallCancellable(request: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    cont.resume(response) { response.close() }
                }
            })
        }

    private fun handleOandaAuthError(token: String, host: String, code: Int, reqGen: Int) {
        if (reqGen != tokenResetGen) return
        val currentToken = OandaTokenStore.getToken(this)
        if (currentToken != token) return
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
                .setSmallIcon(R.drawable.ic_alert_chart)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(1002, notif)
        }
        authBackoffUntilMs = System.currentTimeMillis() + 30L * 60L * 1000L
    }

    private suspend fun resolveOandaAccountId(token: String, host: String, reqGen: Int): String? {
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
                    handleOandaAuthError(token, host, resp.code, reqGen)
                    return null
                }
                if (!resp.isSuccessful) return null
                val root = JSONObject(resp.body?.string() ?: return null)
                val accounts = root.optJSONArray("accounts") ?: return null
                if (accounts.length() == 0) return null
                val id = accounts.optJSONObject(0)?.optString("id", "")?.trim() ?: ""
                if (id.isEmpty()) return null
                if (reqGen == tokenResetGen) cachedAccount = acctKey to id
                id
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchOandaBatchPrices(symbols: List<String>): Pair<Map<String, AlertQuote>, Boolean> {
        val out = mutableMapOf<String, AlertQuote>()
        if (symbols.isEmpty()) return out to false
        val p = prefs()
        val token = OandaTokenStore.getToken(this)
        if (token.isBlank()) return out to false
        val reqGen = tokenResetGen
        val isLive = p.getBoolean("is_live", false)
        val host = if (isLive) "api-fxtrade.oanda.com" else "api-fxpractice.oanda.com"
        val warnKey = "$token|$host"
        if (lastAuthWarnToken != warnKey) {
            authBackoffUntilMs = 0L
        } else if (System.currentTimeMillis() < authBackoffUntilMs) {
            return out to false
        }
        val nowMs = System.currentTimeMillis()
        if (nowMs < (hostCooldownUntilMs[host] ?: 0L)) return out to false
        val activeSymbols = symbols.filter { nowMs >= (badSymbolUntilMs["O|$host|$it"] ?: 0L) }
        if (activeSymbols.isEmpty()) return out to false
        var hadError = false
        var batchBadRequest = false
        val accountId = resolveOandaAccountId(token, host, reqGen)
        if (System.currentTimeMillis() < authBackoffUntilMs) return out to false
        if (accountId == null) return out to true
        try {
            val joined = URLEncoder.encode(activeSymbols.joinToString(","), "UTF-8")
            val req = Request.Builder()
                .url("https://$host/v3/accounts/$accountId/pricing?instruments=$joined")
                .header("Authorization", "Bearer $token")
                .build()
            executeCallCancellable(req).use { resp ->
                if (resp.code == 401 || resp.code == 403) {
                    handleOandaAuthError(token, host, resp.code, reqGen)
                    return out to false
                }
                if (resp.code == 429) {
                    val waitMs = parseRetryAfterMs(resp.header("Retry-After"), 5_000L, 120_000L) ?: 30_000L
                    hostCooldownUntilMs[host] = System.currentTimeMillis() + waitMs
                    return out to false
                }
                if (resp.code == 400) {
                    batchBadRequest = true
                } else if (resp.isSuccessful) {
                    val root = JSONObject(resp.body?.string() ?: "")
                    val prices = root.optJSONArray("prices") ?: JSONArray()
                    for (i in 0 until prices.length()) {
                        try {
                            val item = prices.optJSONObject(i) ?: continue
                            if (!item.optBoolean("tradeable", true)) continue
                            if (!isQuoteFresh(item.optString("time", ""))) continue
                            val sym = item.optString("instrument", "").uppercase(Locale.US)
                            val bids = item.optJSONArray("bids")
                            val asks = item.optJSONArray("asks")
                            if (sym.isNotEmpty() && bids != null && asks != null && bids.length() > 0 && asks.length() > 0) {
                                val bid = bids.optJSONObject(0)?.optString("price", "")?.toDoubleOrNull()
                                val ask = asks.optJSONObject(0)?.optString("price", "")?.toDoubleOrNull()
                                if (bid != null && ask != null && bid.isFinite() && ask.isFinite() && bid > 0.0 && ask > 0.0 && bid <= ask) {
                                    val mid = (bid + ask) / 2.0
                                    if (mid.isFinite() && mid > 0.0) out[sym] = AlertQuote(bid, ask, mid)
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
                    // HTTP 200 with zero valid/fresh quotes (e.g. rollover/holiday/halt): avoid hammering every 2.5s.
                    return out to true
                } else {
                    hadError = true
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            hadError = true
        }
        // Only fall back to individual S5 candle requests on HTTP 400 (one invalid symbol poisons the batch).
        if (batchBadRequest) {
            for (sym in activeSymbols) {
                if (System.currentTimeMillis() < authBackoffUntilMs) break
                if (System.currentTimeMillis() < (hostCooldownUntilMs[host] ?: 0L)) break
                val (quote, err) = fetchOandaSinglePrice(sym, token, host, warnKey, reqGen)
                if (quote != null) {
                    badSymbolUntilMs.remove("O|$host|$sym")
                    out[sym] = quote
                } else if (err) hadError = true
            }
            if (out.isEmpty()) hadError = true
        }
        return out to (out.isEmpty() && hadError)
    }

    private suspend fun fetchOandaSinglePrice(symbol: String, token: String, host: String, warnKey: String, reqGen: Int): Pair<AlertQuote?, Boolean> {
        return try {
            if (lastAuthWarnToken == warnKey && System.currentTimeMillis() < authBackoffUntilMs) return null to false
            val encSym = URLEncoder.encode(symbol, "UTF-8")
            val req = Request.Builder()
                .url("https://$host/v3/instruments/$encSym/candles?granularity=S5&count=1&price=MBA")
                .header("Authorization", "Bearer $token")
                .build()
            executeCallCancellable(req).use { resp ->
                if (resp.code == 401 || resp.code == 403) {
                    handleOandaAuthError(token, host, resp.code, reqGen)
                    return null to false
                }
                if (resp.code == 429) {
                    val waitMs = parseRetryAfterMs(resp.header("Retry-After"), 5_000L, 120_000L) ?: 30_000L
                    hostCooldownUntilMs[host] = System.currentTimeMillis() + waitMs
                    return null to false
                }
                if (resp.code == 400 || resp.code == 404) {
                    badSymbolUntilMs["O|$host|$symbol"] = System.currentTimeMillis() + badSymbolBackoffMs
                    return null to false
                }
                if (!resp.isSuccessful) return null to true
                val root = JSONObject(resp.body?.string() ?: return null to true)
                val candles = root.optJSONArray("candles") ?: return null to false
                if (candles.length() == 0) return null to false
                val c0 = candles.optJSONObject(0) ?: return null to false
                if (!isQuoteFresh(c0.optString("time", ""))) return null to false
                val mid = c0.optJSONObject("mid")?.optString("c", "")?.toDoubleOrNull()
                if (mid != null && mid.isFinite() && mid > 0.0) {
                    val bid = c0.optJSONObject("bid")?.optString("c", "")?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: mid
                    val ask = c0.optJSONObject("ask")?.optString("c", "")?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 && it >= bid } ?: mid
                    if (lastAuthWarnToken == warnKey) lastAuthWarnToken = ""
                    authBackoffUntilMs = 0L
                    AlertQuote(bid, ask, mid) to false
                } else null to false
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null to true
        }
    }

    private suspend fun fetchBinanceBatchPrices(symbols: List<String>): Pair<Map<String, AlertQuote>, Boolean> {
        val out = mutableMapOf<String, AlertQuote>()
        if (symbols.isEmpty()) return out to false
        val nowMs = System.currentTimeMillis()
        if (nowMs < (hostCooldownUntilMs["api.binance.com"] ?: 0L)) return out to false
        val activeSymbols = symbols.filter { nowMs >= (badSymbolUntilMs["B|$it"] ?: 0L) }
        if (activeSymbols.isEmpty()) return out to false
        val bToOrig = HashMap<String, MutableList<String>>()
        val bSyms = JSONArray()
        for (sym in activeSymbols) {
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
                if (resp.code == 418) {
                    val waitMs = parseRetryAfterMs(resp.header("Retry-After"), 120_000L, 300_000L) ?: 180_000L
                    hostCooldownUntilMs["api.binance.com"] = System.currentTimeMillis() + waitMs
                    return out to false
                }
                if (resp.code == 429) {
                    val waitMs = parseRetryAfterMs(resp.header("Retry-After"), 10_000L, 180_000L) ?: 60_000L
                    hostCooldownUntilMs["api.binance.com"] = System.currentTimeMillis() + waitMs
                    return out to false
                }
                if (resp.code == 400) {
                    batchBadRequest = true
                } else if (resp.isSuccessful) {
                    val arr = JSONArray(resp.body?.string() ?: "")
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val bSym = item.optString("symbol", "")
                        val price = item.optString("price", "").toDoubleOrNull() ?: continue
                        if (!price.isFinite() || price <= 0.0) continue
                        val q = AlertQuote(price, price, price)
                        bToOrig[bSym]?.forEach { orig -> out[orig] = q }
                    }
                    if (out.isNotEmpty()) return out to false
                    return out to true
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
                if (System.currentTimeMillis() < (hostCooldownUntilMs["api.binance.com"] ?: 0L)) break
                try {
                    val req = Request.Builder()
                        .url("https://api.binance.com/api/v3/ticker/price?symbol=${URLEncoder.encode(bSym, "UTF-8")}")
                        .build()
                    executeCallCancellable(req).use { resp ->
                        if (resp.code == 418) {
                            val waitMs = parseRetryAfterMs(resp.header("Retry-After"), 120_000L, 300_000L) ?: 180_000L
                            hostCooldownUntilMs["api.binance.com"] = System.currentTimeMillis() + waitMs
                            return@use
                        }
                        if (resp.code == 429) {
                            val waitMs = parseRetryAfterMs(resp.header("Retry-After"), 10_000L, 180_000L) ?: 60_000L
                            hostCooldownUntilMs["api.binance.com"] = System.currentTimeMillis() + waitMs
                            return@use
                        }
                        if (resp.code == 400 || resp.code == 404) {
                            val until = System.currentTimeMillis() + badSymbolBackoffMs
                            origList.forEach { orig -> badSymbolUntilMs["B|$orig"] = until }
                            return@use
                        }
                        if (!resp.isSuccessful) {
                            hadError = true
                            return@use
                        }
                        val obj = JSONObject(resp.body?.string() ?: return@use)
                        val price = obj.optString("price", "").toDoubleOrNull() ?: return@use
                        if (price.isFinite() && price > 0.0) {
                            val q = AlertQuote(price, price, price)
                            origList.forEach { orig ->
                                badSymbolUntilMs.remove("B|$orig")
                                out[orig] = q
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    hadError = true
                }
            }
            if (out.isEmpty()) hadError = true
        }
        return out to (out.isEmpty() && hadError)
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

    private fun isOandaMarketClosedNy(): Boolean {
        val zdt = ZonedDateTime.ofInstant(Instant.now(), nyZoneId)
        val dow = zdt.dayOfWeek.value // 1=Mon .. 7=Sun
        return (dow == 5 && zdt.hour >= 17) ||
            dow == 6 ||
            (dow == 7 && zdt.hour < 17)
    }

    private fun tryStopIfEmpty(): Boolean {
        synchronized(AlertStore.lock) {
            if (!AlertStore.hasActiveAlerts(this)) {
                val sid = lastStartId
                return if (sid > 0) stopSelfResult(sid) else { stopSelf(); true }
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
                                if (!AlertStore.isValidAlert(o)) continue
                                if (!o.optBoolean("armed", true) && !o.optBoolean("repeat", false)) continue
                                val sym = o.optString("symbol", "").trim().uppercase(Locale.US)
                                if (sym.isNotEmpty()) symbolsNeeded.add(sym)
                            }
                            if (symbolsNeeded.isEmpty()) {
                                if (tryStopIfEmpty()) break
                                continue
                            }

                            val nowMs = System.currentTimeMillis()
                            val latestQuotes = mutableMapOf<String, AlertQuote>()
                            val oandaSymbols = symbolsNeeded.filter { !isCrypto(it) }
                            val cryptoSymbols = symbolsNeeded.filter { isCrypto(it) }
                            val oandaClosed = isOandaMarketClosedNy()
                            val token = OandaTokenStore.getToken(this@PriceAlertService)
                            val hasOandaToken = token.isNotEmpty()
                            val isLive = prefs().getBoolean("is_live", false)
                            val host = if (isLive) "api-fxtrade.oanda.com" else "api-fxpractice.oanda.com"
                            val warnKey = "$token|$host"
                            if (lastAuthWarnToken.isNotEmpty() && lastAuthWarnToken != warnKey) {
                                lastAuthWarnToken = ""
                                authBackoffUntilMs = 0L
                                oandaErrors = 0
                                nextOandaPollAtMs = 0L
                            }
                            if (lastSeenHost.isNotEmpty() && lastSeenHost != host) {
                                nextOandaPollAtMs = 0L
                            }
                            lastSeenHost = host
                            val oandaAuthPaused = hasOandaToken && System.currentTimeMillis() < authBackoffUntilMs
                            val oandaHostCooldown = hostCooldownUntilMs[host] ?: 0L
                            val binanceHostCooldown = hostCooldownUntilMs["api.binance.com"] ?: 0L
                            val oandaReady = oandaSymbols.isNotEmpty() && !oandaClosed && hasOandaToken && !oandaAuthPaused
                            val oandaActive = if (oandaReady) oandaSymbols.filter { nowMs >= (badSymbolUntilMs["O|$host|$it"] ?: 0L) } else emptyList()
                            val binanceActive = if (cryptoSymbols.isNotEmpty()) cryptoSymbols.filter { nowMs >= (badSymbolUntilMs["B|$it"] ?: 0L) } else emptyList()

                            val shouldPollOanda = oandaReady && oandaActive.isNotEmpty() && nowMs >= oandaHostCooldown &&
                                (if (nextOandaPollAtMs == Long.MAX_VALUE) { nextOandaPollAtMs = 0L; true } else nowMs >= nextOandaPollAtMs)
                            val shouldPollBinance = cryptoSymbols.isNotEmpty() && binanceActive.isNotEmpty() && nowMs >= binanceHostCooldown &&
                                (if (nextBinancePollAtMs == Long.MAX_VALUE) { nextBinancePollAtMs = 0L; true } else nowMs >= nextBinancePollAtMs)

                            val (oResult, bResult) = coroutineScope {
                                val oDef = if (shouldPollOanda) async { fetchOandaBatchPrices(oandaSymbols) } else null
                                val bDef = if (shouldPollBinance) async { fetchBinanceBatchPrices(cryptoSymbols) } else null
                                (oDef?.await()) to (bDef?.await())
                            }
                            val afterMs = System.currentTimeMillis()

                            if (oResult != null) {
                                val (oPrices, oErr) = oResult
                                latestQuotes.putAll(oPrices)
                                val cd = hostCooldownUntilMs[host] ?: 0L
                                if (afterMs < cd) {
                                    nextOandaPollAtMs = cd
                                } else if (oErr) {
                                    oandaErrors = (oandaErrors + 1).coerceAtMost(6)
                                    val backoff = (2_500L shl oandaErrors.coerceAtMost(5)).coerceAtMost(60_000L)
                                    nextOandaPollAtMs = afterMs + backoff
                                } else {
                                    oandaErrors = 0
                                    nextOandaPollAtMs = if (afterMs < authBackoffUntilMs) authBackoffUntilMs else afterMs + 2_500L
                                }
                            } else if (!oandaReady) {
                                oandaErrors = 0
                                nextOandaPollAtMs = when {
                                    oandaAuthPaused -> authBackoffUntilMs
                                    oandaSymbols.isNotEmpty() -> afterMs + 60_000L
                                    else -> Long.MAX_VALUE
                                }
                            } else if (afterMs < oandaHostCooldown) {
                                nextOandaPollAtMs = oandaHostCooldown
                            } else if (oandaActive.isEmpty()) {
                                val earliest = oandaSymbols.mapNotNull { badSymbolUntilMs["O|$host|$it"] }.minOrNull() ?: (afterMs + 60_000L)
                                nextOandaPollAtMs = earliest.coerceIn(afterMs + 5_000L, afterMs + 60_000L)
                            }

                            if (bResult != null) {
                                val (bPrices, bErr) = bResult
                                latestQuotes.putAll(bPrices)
                                val cd = hostCooldownUntilMs["api.binance.com"] ?: 0L
                                if (afterMs < cd) {
                                    nextBinancePollAtMs = cd
                                } else if (bErr) {
                                    binanceErrors = (binanceErrors + 1).coerceAtMost(6)
                                    val backoff = (2_500L shl binanceErrors.coerceAtMost(5)).coerceAtMost(60_000L)
                                    nextBinancePollAtMs = afterMs + backoff
                                } else {
                                    binanceErrors = 0
                                    nextBinancePollAtMs = afterMs + 2_500L
                                }
                            } else if (cryptoSymbols.isEmpty()) {
                                binanceErrors = 0
                                nextBinancePollAtMs = Long.MAX_VALUE
                            } else if (afterMs < binanceHostCooldown) {
                                nextBinancePollAtMs = binanceHostCooldown
                            } else if (binanceActive.isEmpty()) {
                                val earliest = cryptoSymbols.mapNotNull { badSymbolUntilMs["B|$it"] }.minOrNull() ?: (afterMs + 60_000L)
                                nextBinancePollAtMs = earliest.coerceIn(afterMs + 5_000L, afterMs + 60_000L)
                            }

                            val evalNowMs = System.currentTimeMillis()
                            val hitCandidates = mutableListOf<HitCand>()
                            val rearmIds = mutableSetOf<Long>()
                            for (i in 0 until alerts.length()) {
                                val a = alerts.optJSONObject(i) ?: continue
                                if (!AlertStore.isValidAlert(a)) continue
                                val sym = a.optString("symbol", "").trim().uppercase(Locale.US)
                                val target = a.optDouble("target", Double.NaN)
                                val dir = a.optString("dir", "")
                                val mode = a.optString("triggerMode", "MID").uppercase(Locale.US)
                                val repeat = a.optBoolean("repeat", false)
                                val armed = a.optBoolean("armed", true)
                                val lastFiredAtMs = a.optLong("lastFiredAtMs", 0L)
                                val q = latestQuotes[sym] ?: continue
                                val cur = q.priceFor(mode)
                                if (cur.isFinite() && cur > 0.0) {
                                    val id = a.optLong("id", Long.MIN_VALUE)
                                    if (!armed) {
                                        if (repeat && (evalNowMs - lastFiredAtMs) >= repeatRearmCooldownMs) {
                                            val crossedBack = (dir == "ABOVE" && cur < target) || (dir == "BELOW" && cur > target)
                                            if (crossedBack && id != Long.MIN_VALUE) rearmIds.add(id)
                                        }
                                        continue
                                    }
                                    val hit = (dir == "ABOVE" && cur >= target) || (dir == "BELOW" && cur <= target)
                                    if (hit) {
                                        hitCandidates.add(HitCand(id, sym, target, dir, mode, cur))
                                    }
                                }
                            }

                            if (hitCandidates.isNotEmpty() || rearmIds.isNotEmpty()) {
                                // Atomically remove one-shot alerts (or disarm repeating ones) and re-arm crossed-back repeats.
                                val (confirmed, leftCount) = AlertStore.mutate(this@PriceAlertService, commitSync = true) { fresh ->
                                    val remaining = JSONArray()
                                    val fired = mutableListOf<FiredAlert>()
                                    val pending = hitCandidates.toMutableList()
                                    val mutateNowMs = System.currentTimeMillis()
                                    for (i in 0 until fresh.length()) {
                                        val item = fresh.optJSONObject(i) ?: continue
                                        val itemId = item.optLong("id", Long.MIN_VALUE)
                                        val itemSym = item.optString("symbol", "").trim().uppercase(Locale.US)
                                        val itemTarget = item.optDouble("target", Double.NaN)
                                        val itemDir = item.optString("dir", "")
                                        val itemMode = item.optString("triggerMode", "MID").uppercase(Locale.US)
                                        val itemRepeat = item.optBoolean("repeat", false)
                                        val itemArmed = item.optBoolean("armed", true)
                                        if (itemId != Long.MIN_VALUE && itemId in rearmIds) {
                                            if (!itemArmed && itemRepeat) {
                                                item.put("armed", true)
                                            }
                                            remaining.put(item)
                                            continue
                                        }
                                        val matchIdx = pending.indexOfFirst { cand ->
                                            itemArmed &&
                                                itemSym == cand.sym && itemDir == cand.dir &&
                                                itemMode == cand.triggerMode &&
                                                kotlin.math.abs(itemTarget - cand.target) < 1e-9 &&
                                                ((cand.id != Long.MIN_VALUE && itemId == cand.id) ||
                                                    (cand.id == Long.MIN_VALUE && itemId == Long.MIN_VALUE))
                                        }
                                        if (matchIdx >= 0) {
                                            val matched = pending.removeAt(matchIdx)
                                            fired.add(FiredAlert(itemSym, itemTarget, matched.cur, itemDir, itemMode, itemRepeat))
                                            if (itemRepeat) {
                                                item.put("armed", false)
                                                item.put("lastFiredAtMs", mutateNowMs)
                                                remaining.put(item)
                                            }
                                        } else {
                                            remaining.put(item)
                                        }
                                    }
                                    remaining to (fired to remaining.length())
                                }
                                for (f in confirmed) {
                                    fireTriggeredNotification(
                                        f.sym, f.target, f.cur,
                                        if (f.dir == "ABOVE") "above" else "below",
                                        f.mode, f.repeat
                                    )
                                }
                                if (leftCount == 0) {
                                    if (tryStopIfEmpty()) break
                                } else if (confirmed.isNotEmpty()) {
                                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                                    nm.notify(NOTIF_BG_ID, buildBgNotification(leftCount))
                                }
                            }

                            val nextDue = minOf(nextOandaPollAtMs, nextBinancePollAtMs)
                            sleepMs = if (nextDue == Long.MAX_VALUE) {
                                60_000L
                            } else {
                                (nextDue - System.currentTimeMillis()).coerceIn(2_000L, 60_000L)
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                            oandaErrors = (oandaErrors + 1).coerceAtMost(6)
                            binanceErrors = (binanceErrors + 1).coerceAtMost(6)
                            val maxErr = maxOf(oandaErrors, binanceErrors)
                            sleepMs = (2_500L shl maxErr.coerceAtMost(5)).coerceAtMost(60_000L)
                            val retryAt = System.currentTimeMillis() + sleepMs
                            nextOandaPollAtMs = retryAt
                            nextBinancePollAtMs = retryAt
                        }
                        withTimeoutOrNull(sleepMs) { wakeChannel.receive() }
                    }
                } finally {
                    synchronized(this@PriceAlertService) {
                        loopJob = null
                    }
                    if (isActive && AlertStore.hasActiveAlerts(this@PriceAlertService)) {
                        ensureMonitoringLoop()
                    }
                }
            }
        }
    }

    // API 34 shortService timeout hook. When raising targetSdk to 35 (Android 15),
    // switch to the 2-arg onTimeout(startId: Int, fgsType: Int) and evaluate WorkManager/AlarmManager
    // fallback for >6h/24h dataSync FGS limits and BOOT_COMPLETED start restrictions.
    override fun onTimeout(startId: Int) {
        stopSelf(startId)
    }

    override fun onDestroy() {
        wakeChannel.close()
        scope.cancel()
        val okClient = client
        Thread {
            try {
                okClient.dispatcher.cancelAll()
                okClient.dispatcher.executorService.shutdown()
                okClient.connectionPool.evictAll()
            } catch (_: Exception) {
            }
        }.start()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
