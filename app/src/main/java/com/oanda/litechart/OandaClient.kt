package com.oanda.litechart

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.TimeUnit

class OandaClient {
    private val restClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val streamClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    fun isCryptoSymbol(instrument: String): Boolean {
        val up = instrument.uppercase()
        return up == "BTC_USD" || up == "ETH_USD" || up.endsWith("USDT")
    }

    private fun toBinanceSymbol(instrument: String): String {
        return when (instrument.uppercase()) {
            "BTC_USD" -> "BTCUSDT"
            "ETH_USD" -> "ETHUSDT"
            else -> instrument.uppercase().replace("_", "")
        }
    }

    private fun toBinanceInterval(granularity: String): String {
        return when (granularity) {
            "M1" -> "1m"
            "M5" -> "5m"
            "M15" -> "15m"
            "M30" -> "30m"
            "H1" -> "1h"
            "H4" -> "4h"
            "D" -> "1d"
            else -> "5m"
        }
    }

    private fun fetchBinanceArray(
        symbol: String,
        interval: String,
        limit: Int
    ): JSONArray {
        val url = "https://api.binance.com/api/v3/klines?symbol=$symbol&interval=$interval&limit=$limit"
        val req = Request.Builder().url(url).build()

        restClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: throw Exception("Empty Binance response")
            if (!resp.isSuccessful) throw Exception("Binance HTTP ${resp.code}: $body")
            val raw = JSONArray(body)
            val out = JSONArray()
            for (i in 0 until raw.length()) {
                val k = raw.getJSONArray(i)
                val item = JSONObject().apply {
                    put("time", k.getLong(0) / 1000L)
                    put("open", k.getString(1).toDouble())
                    put("high", k.getString(2).toDouble())
                    put("low", k.getString(3).toDouble())
                    put("close", k.getString(4).toDouble())
                    put("volume", k.getString(5).toDouble())
                }
                out.put(item)
            }
            return out
        }
    }

    private fun fetchOandaArray(
        token: String,
        host: String,
        instrument: String,
        granularity: String,
        count: Int
    ): JSONArray {
        val url = "https://$host/v3/instruments/$instrument/candles?granularity=$granularity&count=$count&price=M"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .build()

        restClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: throw Exception("Empty OANDA response")
            if (!resp.isSuccessful) throw Exception("OANDA HTTP ${resp.code}: $body")
            val root = JSONObject(body)
            val candles = root.getJSONArray("candles")
            val out = JSONArray()
            for (i in 0 until candles.length()) {
                val c = candles.getJSONObject(i)
                val mid = c.getJSONObject("mid")
                val epochSec = Instant.parse(c.getString("time")).epochSecond
                val item = JSONObject().apply {
                    put("time", epochSec)
                    put("open", mid.getString("o").toDouble())
                    put("high", mid.getString("h").toDouble())
                    put("low", mid.getString("l").toDouble())
                    put("close", mid.getString("c").toDouble())
                    put("volume", c.optLong("volume", 1L))
                }
                out.put(item)
            }
            return out
        }
    }

    suspend fun fetchBundle(
        token: String,
        isLive: Boolean,
        instrument: String,
        granularity: String
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            coroutineScope {
                if (isCryptoSymbol(instrument)) {
                    val bSym = toBinanceSymbol(instrument)
                    val bInt = toBinanceInterval(granularity)
                    val mainDef = async { fetchBinanceArray(bSym, bInt, 1000) }
                    val h1Def = async { fetchBinanceArray(bSym, "1h", 300) }
                    val d1Def = async { fetchBinanceArray(bSym, "1d", 10) }

                    val payload = JSONObject().apply {
                        put("main", mainDef.await())
                        put("h1", h1Def.await())
                        put("d1", d1Def.await())
                    }
                    Result.success(payload.toString())
                } else {
                    val host = if (isLive) "api-fxtrade.oanda.com" else "api-fxpractice.oanda.com"
                    val mainDef = async { fetchOandaArray(token, host, instrument, granularity, 1500) }
                    val h1Def = async { fetchOandaArray(token, host, instrument, "H1", 300) }
                    val d1Def = async { fetchOandaArray(token, host, instrument, "D", 10) }

                    val payload = JSONObject().apply {
                        put("main", mainDef.await())
                        put("h1", h1Def.await())
                        put("d1", d1Def.await())
                    }
                    Result.success(payload.toString())
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun streamPrices(
        token: String,
        accountId: String,
        isLive: Boolean,
        instrument: String,
        onStatus: (Boolean) -> Unit,
        onTick: (price: Double, epochSec: Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        if (isCryptoSymbol(instrument)) {
            streamBinanceWs(toBinanceSymbol(instrument), onStatus, onTick)
        } else {
            streamOandaHttp(token, accountId, isLive, instrument, onStatus, onTick)
        }
    }

    private suspend fun streamBinanceWs(
        symbol: String,
        onStatus: (Boolean) -> Unit,
        onTick: (price: Double, epochSec: Long) -> Unit
    ) {
        val lower = symbol.lowercase()
        val req = Request.Builder()
            .url("wss://stream.binance.com:9443/ws/${lower}@aggTrade")
            .build()

        callbackFlow {
            val ws = streamClient.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    onStatus(true)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    try {
                        val json = JSONObject(text)
                        val price = json.getString("p").toDouble()
                        val epochSec = json.getLong("T") / 1000L
                        onTick(price, epochSec)
                    } catch (_: Exception) {}
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    onStatus(false)
                    close()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    onStatus(false)
                    close()
                }
            })
            awaitClose {
                ws.close(1000, "Switching instrument")
                onStatus(false)
            }
        }.collect()
    }

    private suspend fun streamOandaHttp(
        token: String,
        accountId: String,
        isLive: Boolean,
        instrument: String,
        onStatus: (Boolean) -> Unit,
        onTick: (price: Double, epochSec: Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        val host = if (isLive) "stream-fxtrade.oanda.com" else "stream-fxpractice.oanda.com"
        val url = "https://$host/v3/accounts/$accountId/pricing/stream?instruments=$instrument"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .build()

        try {
            streamClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    onStatus(false)
                    return@withContext
                }
                onStatus(true)
                val source = resp.body?.source() ?: return@withContext
                while (isActive && !source.exhausted()) {
                    val line = source.readUtf8Line() ?: break
                    if (line.isBlank()) continue
                    val json = JSONObject(line)
                    if (json.optString("type") == "PRICE") {
                        val bids = json.getJSONArray("bids")
                        val asks = json.getJSONArray("asks")
                        if (bids.length() > 0 && asks.length() > 0) {
                            val bid = bids.getJSONObject(0).getString("price").toDouble()
                            val ask = asks.getJSONObject(0).getString("price").toDouble()
                            val mid = (bid + ask) / 2.0
                            val epochSec = Instant.parse(json.getString("time")).epochSecond
                            onTick(mid, epochSec)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            onStatus(false)
        }
    }
}
