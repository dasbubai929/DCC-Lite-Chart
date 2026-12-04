package com.oanda.litechart

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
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
        .build()

    private fun fetchCandleArray(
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
            val body = resp.body?.string() ?: throw Exception("Empty response")
            if (!resp.isSuccessful) throw Exception("HTTP ${resp.code}: $body")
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
            val host = if (isLive) "api-fxtrade.oanda.com" else "api-fxpractice.oanda.com"
            coroutineScope {
                val mainDef = async { fetchCandleArray(token, host, instrument, granularity, 1500) }
                val h1Def = async { fetchCandleArray(token, host, instrument, "H1", 250) }
                val d1Def = async { fetchCandleArray(token, host, instrument, "D", 10) }

                val payload = JSONObject().apply {
                    put("main", mainDef.await())
                    put("h1", h1Def.await())
                    put("d1", d1Def.await())
                }
                Result.success(payload.toString())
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
