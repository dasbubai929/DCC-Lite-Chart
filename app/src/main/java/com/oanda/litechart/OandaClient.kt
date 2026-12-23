package com.oanda.litechart

import android.content.Context
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.io.IOException
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

class OandaClient(private val context: Context) {
    private val restClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val streamClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    // Shared across overlapping symbol/timeframe loads so cancelled requests
    // cannot cause an unbounded burst of concurrent history downloads.
    private val historyRequestSlots = Semaphore(4)

    // Small access-ordered cache of parsed candle histories. It avoids repeatedly
    // parsing large JSON files during quick timeframe/market revisits while keeping
    // memory use bounded independently of the requested history length.
    private val cache = object : java.util.LinkedHashMap<String, JSONArray>(16, 0.75f, true) {}
    private var candleCacheBytes = 0L
    private val candleCacheMaxBytes = 8L * 1024L * 1024L
    private val candleCacheMaxEntries = 16

    private fun estimateCandleBytes(candles: JSONArray): Long = candles.length().toLong() * 256L

    private fun loadCachedSeries(key: String): JSONArray? {
        synchronized(cache) {
            val hit = cache[key]
            if (hit != null) return hit
        }
        val disk = readDiskCache(key) ?: return null
        rememberSeries(key, disk)
        return disk
    }

    private fun rememberSeries(key: String, candles: JSONArray) {
        val sizeBytes = estimateCandleBytes(candles)
        if (sizeBytes > candleCacheMaxBytes) return
        synchronized(cache) {
            val previous = cache.remove(key)
            if (previous != null) candleCacheBytes -= estimateCandleBytes(previous)
            cache[key] = candles
            candleCacheBytes += sizeBytes
            val iterator = cache.entries.iterator()
            while ((cache.size > candleCacheMaxEntries || candleCacheBytes > candleCacheMaxBytes) && iterator.hasNext()) {
                val eldest = iterator.next()
                candleCacheBytes -= estimateCandleBytes(eldest.value)
                iterator.remove()
            }
        }
    }
    // A byte-bounded cache of recent complete bundles for instant chart warm starts.
    // Provider candle history remains persisted separately on disk.
    private val bundleCache = object : java.util.LinkedHashMap<String, String>(4, 0.75f, true) {}
    private val bundleCacheMaxEntries = 3
    private val bundleCacheMaxBytes = 12L * 1024L * 1024L
    private var bundleCacheBytes = 0L

    private fun bundleCacheKey(isLive: Boolean, instrument: String, granularity: String, historyCount: Int): String {
        val provider = if (isCryptoSymbol(instrument)) "BINANCE" else if (isLive) "OANDA-LIVE" else "OANDA-PRACTICE"
        return provider + "|" + instrument + "|" + granularity + "|" + historyCount
    }

    suspend fun loadCachedBundle(isLive: Boolean, instrument: String, granularity: String, historyCount: Int): String? = withContext(Dispatchers.IO) {
        val safeHistoryCount = historyCount.coerceIn(1, 100000)
        val memoryKey = bundleCacheKey(isLive, instrument, granularity, safeHistoryCount)
        val memoryHit = synchronized(bundleCache) { bundleCache[memoryKey] }
        if (memoryHit != null) return@withContext memoryHit

        // Reassemble a warm-start bundle from persisted candle files after app restart.
        // The provider refresh still follows, so this cache is never treated as live truth.
        val crypto = isCryptoSymbol(instrument)
        val host = if (isLive) "api-fxtrade.oanda.com" else "api-fxpractice.oanda.com"
        val prefix = if (crypto) "B:" else "O:" + host + ":"
        val series = ArrayList<JSONArray>(7)
        for (idx in 0..6) {
            val gran = when (idx) { 0 -> granularity; 1 -> "M5"; 2 -> "M15"; 3 -> "M30"; 4 -> "H1"; 5 -> "H4"; else -> "D" }
            val count = if (idx == 0) safeHistoryCount else 2000
            val stored = loadCachedSeries(prefix + instrument + ":" + gran) ?: return@withContext null
            if (stored.length() == 0) return@withContext null
            series.add(mergeCandles(stored, JSONArray(), count))
        }
        val payload = JSONObject()
        payload.put("main", series[0])
        payload.put("m5", series[1])
        payload.put("m15", series[2])
        payload.put("m30", series[3])
        payload.put("h1", series[4])
        payload.put("h4", series[5])
        payload.put("d1", series[6])
        val json = payload.toString()
        rememberBundle(isLive, instrument, granularity, safeHistoryCount, json)
        json
    }

    private fun rememberBundle(isLive: Boolean, instrument: String, granularity: String, historyCount: Int, value: String) {
        val key = bundleCacheKey(isLive, instrument, granularity, historyCount)
        val sizeBytes = value.length.toLong() * 2L
        if (sizeBytes > bundleCacheMaxBytes) return
        synchronized(bundleCache) {
            val previous = bundleCache.remove(key)
            if (previous != null) bundleCacheBytes -= previous.length.toLong() * 2L
            bundleCache[key] = value
            bundleCacheBytes += sizeBytes
            val iterator = bundleCache.entries.iterator()
            while ((bundleCache.size > bundleCacheMaxEntries || bundleCacheBytes > bundleCacheMaxBytes) && iterator.hasNext()) {
                val eldest = iterator.next()
                bundleCacheBytes -= eldest.value.length.toLong() * 2L
                iterator.remove()
            }
        }
    }

    private val diskCacheDir = File(context.filesDir, "dcc_candle_history").apply { mkdirs() }

    private fun diskCacheFile(key: String): File {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(diskCacheDir, "$digest.json")
    }

    private fun readDiskCache(key: String): JSONArray? {
        return try {
            val file = diskCacheFile(key)
            if (!file.isFile || file.length() <= 2L) null else JSONArray(file.readText(Charsets.UTF_8))
        } catch (_: Exception) { null }
    }

    private fun sameCandleHistory(a: JSONArray, b: JSONArray): Boolean {
        if (a.length() != b.length()) return false
        val fields = arrayOf("time", "open", "high", "low", "close", "volume")
        for (i in 0 until a.length()) {
            val left = a.getJSONObject(i)
            val right = b.getJSONObject(i)
            for (field in fields) {
                if (field == "time") {
                    if (left.optLong(field, Long.MIN_VALUE) != right.optLong(field, Long.MIN_VALUE)) return false
                } else if (left.optDouble(field, Double.NaN) != right.optDouble(field, Double.NaN)) {
                    return false
                }
            }
        }
        return true
    }

    private fun writeDiskCache(key: String, candles: JSONArray) {
        try {
            val file = diskCacheFile(key)
            val temp = File(diskCacheDir, file.name + ".tmp")
            temp.writeText(candles.toString(), Charsets.UTF_8)
            if (!temp.renameTo(file)) {
                file.writeText(candles.toString(), Charsets.UTF_8)
                temp.delete()
            }
        } catch (_: Exception) { }
    }

    private fun mergeCandles(old: JSONArray?, latest: JSONArray, limit: Int): JSONArray {
        val merged = java.util.TreeMap<Long, JSONObject>()
        if (old != null) for (i in 0 until old.length()) {
            val item = old.getJSONObject(i)
            merged[item.getLong("time")] = item
        }
        for (i in 0 until latest.length()) {
            val item = latest.getJSONObject(i)
            merged[item.getLong("time")] = item
        }
        val out = JSONArray()
        merged.values.toList().takeLast(limit.coerceAtLeast(1)).forEach { out.put(it) }
        return out
    }


    fun clearCache() {
        synchronized(cache) { cache.clear(); candleCacheBytes = 0L }
    }

    fun trimMemoryCache() {
        synchronized(cache) { cache.clear(); candleCacheBytes = 0L }
        synchronized(bundleCache) {
            bundleCache.clear()
            bundleCacheBytes = 0L
        }
    }

    // Retry transient gateway/server/network failures without asking the user to reconnect.
    private fun executeWithRetry(request: Request): Response {
        var lastError: IOException? = null
        for (attempt in 0..3) {
            try {
                val response = restClient.newCall(request).execute()
                val retryable = response.code == 429 || response.code == 500 ||
                    response.code == 502 || response.code == 503 || response.code == 504
                if (!retryable || attempt == 3) return response
                response.close()
            } catch (e: IOException) {
                lastError = e
                if (attempt == 3) throw e
            }
            try {
                Thread.sleep(600L * (1L shl attempt))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Request retry interrupted", e)
            }
        }
        throw lastError ?: IOException("Request failed after retries")
    }
    private var cachedAccountId: String? = null
    private var cachedAccountKey: String = ""

    fun isCryptoSymbol(instrument: String): Boolean {
        val up = instrument.uppercase()
        return up == "BTC_USD" || up == "ETH_USD" || up.endsWith("USDT") || up.endsWith("USDC")
    }

    private fun toBinanceSymbol(instrument: String): String {
        val up = instrument.uppercase()
        if (up == "BTC_USD") return "BTCUSDT"
        if (up == "ETH_USD") return "ETHUSDT"
        return up.replace("_", "")
    }

    private fun toBinanceInterval(granularity: String): String {
        if (granularity == "M1") return "1m"
        if (granularity == "M5") return "5m"
        if (granularity == "M15") return "15m"
        if (granularity == "M30") return "30m"
        if (granularity == "H1") return "1h"
        if (granularity == "H4") return "4h"
        if (granularity == "D") return "1d"
        return "5m"
    }

    private fun fetchBinanceArray(symbol: String, interval: String, limit: Int, startTime: Long? = null, endTime: Long? = null): JSONArray {
        val params = StringBuilder("symbol=$symbol&interval=$interval&limit=${limit.coerceIn(1, 1000)}")
        if (startTime != null) params.append("&startTime=").append(startTime)
        if (endTime != null) params.append("&endTime=").append(endTime)
        val url = "https://api.binance.com/api/v3/klines?$params"
        val req = Request.Builder().url(url).build()
        executeWithRetry(req).use { resp ->
            val body = resp.body?.string() ?: throw Exception("Empty Binance response")
            if (!resp.isSuccessful) throw Exception("Binance HTTP " + resp.code + ":" + body)
            val raw = JSONArray(body)
            val out = JSONArray()
            for (i in 0 until raw.length()) {
                val k = raw.getJSONArray(i)
                val item = JSONObject()
                item.put("time", k.getLong(0) / 1000L)
                item.put("open", k.getString(1).toDouble())
                item.put("high", k.getString(2).toDouble())
                item.put("low", k.getString(3).toDouble())
                item.put("close", k.getString(4).toDouble())
                item.put("volume", k.getString(5).toDouble())
                out.put(item)
            }
            return out
        }
    }

    // Binance caps each klines response at 1,000 bars. Walk backwards
    // by endTime so long histories are complete, chronological and unique.
    private fun fetchBinanceHistory(symbol: String, interval: String, total: Int): JSONArray {
        val requested = total.coerceIn(1, 100000)
        val merged = java.util.TreeMap<Long, JSONObject>()
        var endTime: Long? = null
        while (merged.size < requested) {
            val batchSize = minOf(1000, requested - merged.size)
            val page = fetchBinanceArray(symbol, interval, batchSize, endTime = endTime)
            if (page.length() == 0) break
            var oldestMs = Long.MAX_VALUE
            for (i in 0 until page.length()) {
                val candle = page.getJSONObject(i)
                val openMs = candle.getLong("time") * 1000L
                if (openMs < oldestMs) oldestMs = openMs
                merged[candle.getLong("time")] = candle
            }
            if (page.length() < batchSize || oldestMs == Long.MAX_VALUE) break
            val nextEnd = oldestMs - 1L
            if (nextEnd == endTime) break
            endTime = nextEnd
        }
        val out = JSONArray()
        merged.values.toList().takeLast(requested).forEach { out.put(it) }
        return out
    }
    private fun fetchOandaArray(token: String, host: String, instrument: String, granularity: String, count: Int, to: String? = null, from: String? = null): JSONArray {
        val toParam = if (to != null) "&to=" + java.net.URLEncoder.encode(to, "UTF-8") else ""
        val fromParam = if (from != null) "&from=" + java.net.URLEncoder.encode(from, "UTF-8") else ""
        val url = "https://$host/v3/instruments/$instrument/candles?granularity=$granularity&count=$count&price=M$toParam$fromParam"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .build()
        executeWithRetry(req).use { resp ->
            val body = resp.body?.string() ?: throw Exception("Empty OANDA response")
            if (!resp.isSuccessful) throw Exception("OANDA HTTP " + resp.code + ":" + body)
            val root = JSONObject(body)
            val candles = root.getJSONArray("candles")
            val out = JSONArray()
            for (i in 0 until candles.length()) {
                val c = candles.getJSONObject(i)
                val mid = c.getJSONObject("mid")
                val epochSec = Instant.parse(c.getString("time")).epochSecond
                val item = JSONObject()
                item.put("time", epochSec)
                item.put("open", mid.getString("o").toDouble())
                item.put("high", mid.getString("h").toDouble())
                item.put("low", mid.getString("l").toDouble())
                item.put("close", mid.getString("c").toDouble())
                item.put("volume", c.optLong("volume", 0L))
                out.put(item)
            }
            return out
        }
    }

    // OANDA allows up to 5,000 candles per request. Page backwards to build
    // a continuous, deduplicated history for the selected chart timeframe.
    private fun fetchOandaHistory(token: String, host: String, instrument: String, granularity: String, total: Int): JSONArray {
        val merged = java.util.TreeMap<Long, JSONObject>()
        var cursor: String? = null
        val requestedTotal = total.coerceIn(1, 100000)
        while (merged.size < requestedTotal) {
            val requestCount = minOf(5000, requestedTotal - merged.size)
            val page = fetchOandaArray(token, host, instrument, granularity, requestCount, cursor)
            if (page.length() == 0) break
            var oldest = Long.MAX_VALUE
            for (i in 0 until page.length()) {
                val candle = page.getJSONObject(i)
                val time = candle.getLong("time")
                if (time < oldest) oldest = time
                merged[time] = candle
            }
            if (page.length() < requestCount || oldest == Long.MAX_VALUE) break
            val nextCursor = Instant.ofEpochSecond(oldest).toString()
            if (nextCursor == cursor) break
            cursor = nextCursor
        }
        val out = JSONArray()
        val start = (merged.size - total).coerceAtLeast(0)
        merged.values.drop(start).forEach { out.put(it) }
        return out
    }

    // Fetch every candle newer than the cached tail. This closes gaps after
    // long disconnects instead of assuming only a few bars have elapsed.
    private fun fetchNewBinanceCandles(symbol: String, interval: String, lastTimeSec: Long): JSONArray {
        val merged = java.util.TreeMap<Long, JSONObject>()
        var startMs = lastTimeSec * 1000L + 1L
        while (true) {
            val page = fetchBinanceArray(symbol, interval, 1000, startTime = startMs)
            if (page.length() == 0) break
            var newestMs = 0L
            for (i in 0 until page.length()) {
                val item = page.getJSONObject(i)
                val time = item.getLong("time")
                merged[time] = item
                newestMs = maxOf(newestMs, time * 1000L)
            }
            if (page.length() < 1000 || newestMs < startMs) break
            val nextStart = newestMs + 1L
            if (nextStart <= startMs) break
            startMs = nextStart
        }
        val out = JSONArray()
        merged.values.forEach { out.put(it) }
        return out
    }

    private fun fetchNewOandaCandles(token: String, host: String, instrument: String, granularity: String, lastTimeSec: Long): JSONArray {
        val merged = java.util.TreeMap<Long, JSONObject>()
        var cursor = Instant.ofEpochSecond(lastTimeSec + 1L).toString()
        while (true) {
            val page = fetchOandaArray(token, host, instrument, granularity, 5000, from = cursor)
            if (page.length() == 0) break
            var newest = 0L
            for (i in 0 until page.length()) {
                val item = page.getJSONObject(i)
                val time = item.getLong("time")
                merged[time] = item
                newest = maxOf(newest, time)
            }
            if (page.length() < 5000 || newest < lastTimeSec) break
            val nextCursor = Instant.ofEpochSecond(newest + 1L).toString()
            if (nextCursor == cursor) break
            cursor = nextCursor
        }
        val out = JSONArray()
        merged.values.forEach { out.put(it) }
        return out
    }

    // Fetch only candles older than the cached head during deferred backfill.
    // This makes the first visible chart fast without downloading the same recent
    // history twice when the requested history window is large.
    private fun fetchOlderBinanceCandles(symbol: String, interval: String, beforeTimeSec: Long, total: Int): JSONArray {
        val requested = total.coerceAtLeast(0)
        val merged = java.util.TreeMap<Long, JSONObject>()
        var endTimeMs = beforeTimeSec * 1000L - 1L
        while (merged.size < requested) {
            val batchSize = minOf(1000, requested - merged.size)
            val page = fetchBinanceArray(symbol, interval, batchSize, endTime = endTimeMs)
            if (page.length() == 0) break
            var oldestMs = Long.MAX_VALUE
            for (i in 0 until page.length()) {
                val candle = page.getJSONObject(i)
                val openMs = candle.getLong("time") * 1000L
                if (openMs < oldestMs) oldestMs = openMs
                merged[candle.getLong("time")] = candle
            }
            if (page.length() < batchSize || oldestMs == Long.MAX_VALUE) break
            val nextEnd = oldestMs - 1L
            if (nextEnd >= endTimeMs) break
            endTimeMs = nextEnd
        }
        val out = JSONArray()
        merged.values.toList().takeLast(requested).forEach { out.put(it) }
        return out
    }

    private fun fetchOlderOandaCandles(token: String, host: String, instrument: String, granularity: String, beforeTimeSec: Long, total: Int): JSONArray {
        val requested = total.coerceAtLeast(0)
        val merged = java.util.TreeMap<Long, JSONObject>()
        var cursor = Instant.ofEpochSecond(beforeTimeSec - 1L).toString()
        while (merged.size < requested) {
            val requestCount = minOf(5000, requested - merged.size)
            val page = fetchOandaArray(token, host, instrument, granularity, requestCount, to = cursor)
            if (page.length() == 0) break
            var oldest = Long.MAX_VALUE
            for (i in 0 until page.length()) {
                val candle = page.getJSONObject(i)
                val time = candle.getLong("time")
                if (time < oldest) oldest = time
                merged[time] = candle
            }
            if (page.length() < requestCount || oldest == Long.MAX_VALUE) break
            val nextCursor = Instant.ofEpochSecond(oldest - 1L).toString()
            if (nextCursor == cursor) break
            cursor = nextCursor
        }
        val out = JSONArray()
        merged.values.toList().takeLast(requested).forEach { out.put(it) }
        return out
    }

    private fun loadSeries(
        idx: Int,
        crypto: Boolean,
        token: String,
        host: String,
        instrument: String,
        granularity: String,
        historyCount: Int
    ): JSONArray {
        val gran = when (idx) { 0 -> granularity; 1 -> "M5"; 2 -> "M15"; 3 -> "M30"; 4 -> "H1"; 5 -> "H4"; else -> "D" }
        val count = if (idx == 0) historyCount.coerceIn(1, 100000) else 2000
        val prefix = if (crypto) "B:" else "O:" + host + ":"
        val key = prefix + instrument + ":" + gran
        // Always reconcile the persisted tail with the provider on a refresh;
        // the disk cache is the warm-start source, not a 20-second stale shortcut.
        // Prefer an already parsed in-memory history, then disk. The full
        // persisted history is retained in this cache (not just the visible tail),
        // so increasing the requested chart history never truncates older candles.
        val stored = loadCachedSeries(key)
        val cachedCount = stored?.length() ?: 0
        val fresh: JSONArray
        if (cachedCount >= count) {
            // Warm start: reconcile only new bars and the still-forming tail.
            val lastCachedTime = stored!!.getJSONObject(cachedCount - 1).getLong("time")
            val newBars = if (crypto) {
                fetchNewBinanceCandles(toBinanceSymbol(instrument), toBinanceInterval(gran), lastCachedTime)
            } else {
                fetchNewOandaCandles(token, host, instrument, gran, lastCachedTime)
            }
            val tail = if (crypto) fetchBinanceArray(toBinanceSymbol(instrument), toBinanceInterval(gran), 2)
                       else fetchOandaArray(token, host, instrument, gran, 2)
            val mergedHistory = mergeCandles(stored, mergeCandles(newBars, tail, Int.MAX_VALUE), maxOf(cachedCount, count))
            if (!sameCandleHistory(stored!!, mergedHistory)) writeDiskCache(key, mergedHistory)
            rememberSeries(key, mergedHistory)
            fresh = mergeCandles(mergedHistory, JSONArray(), count)
        } else if (cachedCount > 0) {
            // Deferred backfill: the recent window is already usable. Retrieve
            // only the older bars needed to extend it to the requested history.
            val oldestCachedTime = stored!!.getJSONObject(0).getLong("time")
            val missingCount = count - cachedCount
            val older = if (crypto) {
                fetchOlderBinanceCandles(toBinanceSymbol(instrument), toBinanceInterval(gran), oldestCachedTime, missingCount)
            } else {
                fetchOlderOandaCandles(token, host, instrument, gran, oldestCachedTime, missingCount)
            }
            fresh = mergeCandles(older, stored!!, count)
            if (!sameCandleHistory(stored!!, fresh)) writeDiskCache(key, fresh)
            rememberSeries(key, fresh)
        } else {
            // Cold start: fetch only the requested recent window, then persist it.
            val downloaded = if (crypto) {
                fetchBinanceHistory(toBinanceSymbol(instrument), toBinanceInterval(gran), count)
            } else if (idx == 0) {
                fetchOandaHistory(token, host, instrument, gran, count)
            } else {
                fetchOandaArray(token, host, instrument, gran, count)
            }
            fresh = mergeCandles(null, downloaded, count)
            writeDiskCache(key, fresh)
            rememberSeries(key, fresh)
        }
        return fresh
    }

    suspend fun fetchBundle(
        token: String,
        isLive: Boolean,
        instrument: String,
        granularity: String,
        historyCount: Int = 10000
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val crypto = isCryptoSymbol(instrument)
            val host = if (isLive) "api-fxtrade.oanda.com" else "api-fxpractice.oanda.com"
            // A selected chart timeframe can also be one of the six MTF feeds
            // (for example, M5 is both the main series and the M5 context series).
            // Fetch each distinct provider timeframe once, then fan the result out
            // to the bundle slots. This removes duplicate HTTP work on common charts.
            val timeframeBySlot = (0..6).map { idx ->
                when (idx) { 0 -> granularity; 1 -> "M5"; 2 -> "M15"; 3 -> "M30"; 4 -> "H1"; 5 -> "H4"; else -> "D" }
            }
            val uniqueTimeframes = linkedMapOf<String, Int>()
            timeframeBySlot.forEachIndexed { idx, tf ->
                if (!uniqueTimeframes.containsKey(tf)) uniqueTimeframes[tf] = idx
            }
            val fetchedByTimeframe = coroutineScope {
                uniqueTimeframes.entries.map { entry ->
                    async(Dispatchers.IO) {
                        entry.key to historyRequestSlots.withPermit {
                            runInterruptible {
                                loadSeries(entry.value, crypto, token, host, instrument, granularity, historyCount)
                            }
                        }
                    }
                }.awaitAll().toMap()
            }
            // Preserve the existing 2,000-bar MTF context window even when that
            // timeframe is also selected as the longer main chart history.
            val results = timeframeBySlot.mapIndexed { idx, tf ->
                val series = fetchedByTimeframe.getValue(tf)
                if (idx > 0 && tf == granularity) mergeCandles(series, JSONArray(), 2000) else series
            }
            val payload = JSONObject()
            payload.put("main", results[0])
            payload.put("m5", results[1])
            payload.put("m15", results[2])
            payload.put("m30", results[3])
            payload.put("h1", results[4])
            payload.put("h4", results[5])
            payload.put("d1", results[6])
            val json = payload.toString()
            rememberBundle(isLive, instrument, granularity, historyCount.coerceIn(1, 100000), json)
            Result.success(json)
        } catch (e: CancellationException) {
            // Cancellation is control flow, not a market-data failure. Propagate it
            // so a superseded symbol/timeframe request cannot report an offline error
            // or deliver a stale bundle to the WebView.
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun resolveAccountId(token: String, isLive: Boolean): String {
        val acctKey = token + "|" + isLive
        val known = cachedAccountId
        if (known != null && cachedAccountKey == acctKey) return known
        val host = if (isLive) "api-fxtrade.oanda.com" else "api-fxpractice.oanda.com"
        val req = Request.Builder()
            .url("https://$host/v3/accounts")
            .header("Authorization", "Bearer $token")
            .build()
        executeWithRetry(req).use { resp ->
            val body = resp.body?.string() ?: throw Exception("Empty accounts response")
            if (!resp.isSuccessful) throw Exception("Accounts HTTP " + resp.code + ":" + body)
            val root = JSONObject(body)
            val accounts = root.getJSONArray("accounts")
            if (accounts.length() > 0) {
                val id = accounts.getJSONObject(0).getString("id")
                cachedAccountId = id
                cachedAccountKey = acctKey
                return id
            }
            throw Exception("No accounts found for this token")
        }
    }

    suspend fun streamPrices(
        token: String,
        isLive: Boolean,
        instrument: String,
        onStatus: (Boolean) -> Unit,
        onTick: (price: Double, epochSec: Long, volumeDelta: Double) -> Unit
    ) = withContext(Dispatchers.IO) {
        if (isCryptoSymbol(instrument)) {
            streamBinanceWs(toBinanceSymbol(instrument), onStatus, onTick)
        } else {
            streamOandaHttp(token, isLive, instrument, onStatus, onTick)
        }
    }

    private suspend fun streamBinanceWs(
        symbol: String,
        onStatus: (Boolean) -> Unit,
        onTick: (price: Double, epochSec: Long, volumeDelta: Double) -> Unit
    ) {
        suspendCancellableCoroutine<Unit> { cont ->
            val lower = symbol.lowercase()
            val req = Request.Builder()
                .url("wss://stream.binance.com:9443/ws/$lower@aggTrade")
                .build()
            val ws = streamClient.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    onStatus(true)
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    try {
                        val json = JSONObject(text)
                        val price = json.getString("p").toDouble()
                        val epochSec = json.getLong("T") / 1000L
                        val volumeDelta = json.optString("q", "0").toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
                        onTick(price, epochSec, volumeDelta)
                    } catch (e: Exception) {}
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    onStatus(false)
                    if (cont.isActive) cont.resume(Unit)
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    onStatus(false)
                    if (cont.isActive) cont.resume(Unit)
                }
            })
            cont.invokeOnCancellation {
                ws.cancel()
                onStatus(false)
            }
        }
    }

    private suspend fun streamOandaHttp(
        token: String,
        isLive: Boolean,
        instrument: String,
        onStatus: (Boolean) -> Unit,
        onTick: (price: Double, epochSec: Long, volumeDelta: Double) -> Unit
    ) {
        val accountId = try {
            runInterruptible { resolveAccountId(token, isLive) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onStatus(false)
            return
        }
        // Account lookup is blocking; observe cancellation before opening the stream.
        currentCoroutineContext().ensureActive()

        val host = if (isLive) "stream-fxtrade.oanda.com" else "stream-fxpractice.oanda.com"
        val url = "https://$host/v3/accounts/$accountId/pricing/stream?instruments=$instrument"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .build()
        suspendCancellableCoroutine<Unit> { cont ->
            val call = streamClient.newCall(req)
            cont.invokeOnCancellation {
                call.cancel()
                onStatus(false)
            }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: IOException) {
                    onStatus(false)
                    if (cont.isActive) cont.resume(Unit)
                }

                override fun onResponse(call: okhttp3.Call, response: Response) {
                    try {
                        response.use { resp ->
                            if (!resp.isSuccessful) {
                                onStatus(false)
                                return@use
                            }
                            onStatus(true)
                            val source = resp.body?.source() ?: return@use
                            while (cont.isActive && !source.exhausted()) {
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
                                        // OANDA pricing stream has no centralized traded-volume field; count each PRICE update as tick activity.
                                        onTick(mid, epochSec, 1.0)
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {
                        // A dropped stream is reported as a normal end; the caller reconnects.
                    } finally {
                        onStatus(false)
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
            })
        }
    }
}
