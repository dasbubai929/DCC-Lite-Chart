package com.oanda.litechart

import android.content.Context
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.util.LinkedHashMap
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.math.ceil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject

class OandaClient(private val context: Context) {

    data class ChartBundlePayload(
        val json: String,
        val lastClose: Double,
        val vpAutoTf: String,
        val hasAllMtf: Boolean,
        val fromCache: Boolean,
        val barCount: Int
    )

    data class MtfPatchPayload(
        val json: String,
        val updatedCount: Int
    )

    data class VpPatchPayload(
        val json: String,
        val vpAutoTf: String
    )

    data class WatchlistQuote(
        val price: Double,
        val prevClose: Double?,
        val changeAbs: Double?,
        val changePct: Double?,
        val updatedAtMs: Long
    )

    private class CachedSeriesEntry(
        val tuples: JSONArray,
        val lastClose: Double,
        val lastTime: Long,
        var updatedAtMs: Long,
        val approxBytes: Long
    )

    private val restDispatcher = Dispatcher().apply {
        maxRequests = 32
        maxRequestsPerHost = 12
    }

    private val restClient = OkHttpClient.Builder()
        .dispatcher(restDispatcher)
        .connectionPool(ConnectionPool(12, 5, TimeUnit.MINUTES))
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    private val streamClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    // OANDA emits HEARTBEAT lines every ~5s; a 20s readTimeout forces automatic
    // reconnect on silent Wi-Fi/cellular drops instead of blocking forever.
    private val oandaStreamClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    // Byte-bounded LRU cache of immutable compact tuple arrays:
    // [[timeSec, open, high, low, close, volume], ...]
    // Shared across all chart timeframes for the same (provider, instrument, granularity).
    private val seriesCache = object : LinkedHashMap<String, CachedSeriesEntry>(32, 0.75f, true) {}
    private val seriesCacheMaxEntries = 90
    private val seriesCacheMaxBytes = 24L * 1024L * 1024L
    private var seriesCacheBytes = 0L

    private val diskCacheDir = File(context.filesDir, "dcc_candle_history").apply { mkdirs() }
    private val diskWriteScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val diskWriteLock = Any()
    private val digestCache = HashMap<String, String>()

    private var cachedAccountId: String? = null
    private var cachedAccountKey: String = ""

    private val secondsByTf = mapOf(
        "M1" to 60,
        "M5" to 300,
        "M15" to 900,
        "M30" to 1800,
        "H1" to 3600,
        "H4" to 14400,
        "D" to 86400
    )

    private val mtfSlots = listOf("M5", "M15", "M30", "H1", "H4", "D")

    private fun seriesTtlMs(granularity: String): Long = when (granularity) {
        "M1" -> 4_000L
        "M5" -> 8_000L
        "M15" -> 20_000L
        "M30" -> 30_000L
        "H1" -> 60_000L
        "H4" -> 180_000L
        else -> 300_000L
    }

    private fun providerPrefix(crypto: Boolean, host: String): String =
        if (crypto) "B:" else "O:$host:"

    private fun seriesKey(crypto: Boolean, host: String, instrument: String, granularity: String): String =
        providerPrefix(crypto, host) + instrument + ":" + granularity

    private fun hostFor(isLive: Boolean): String =
        if (isLive) "api-fxtrade.oanda.com" else "api-fxpractice.oanda.com"

    private fun diskCacheDigest(key: String): String = synchronized(digestCache) {
        digestCache.getOrPut(key) {
            MessageDigest.getInstance("SHA-256")
                .digest(key.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
    }

    private fun diskCacheFile(key: String): File =
        File(diskCacheDir, "${diskCacheDigest(key)}.json.gz")

    private fun legacyDiskCacheFile(key: String): File =
        File(diskCacheDir, "${diskCacheDigest(key)}.json")

    private fun makeTuple(time: Long, open: Double, high: Double, low: Double, close: Double, volume: Double): JSONArray {
        val arr = JSONArray()
        arr.put(time)
        arr.put(open)
        arr.put(high)
        arr.put(low)
        arr.put(close)
        arr.put(volume)
        return arr
    }

    private fun readTupleTime(entry: Any?): Long = when (entry) {
        is JSONArray -> entry.optLong(0, 0L)
        is JSONObject -> entry.optLong("time", 0L)
        else -> 0L
    }

    private fun readTupleClose(entry: Any?): Double = when (entry) {
        is JSONArray -> entry.optDouble(4, Double.NaN)
        is JSONObject -> entry.optDouble("close", Double.NaN)
        else -> Double.NaN
    }

    private fun tupleEqual(left: JSONArray, right: JSONArray): Boolean {
        if (left.optLong(0, Long.MIN_VALUE) != right.optLong(0, Long.MIN_VALUE)) return false
        for (i in 1..5) {
            if (left.optDouble(i, Double.NaN) != right.optDouble(i, Double.NaN)) return false
        }
        return true
    }

    // Backwards-compatible reader: seamlessly converts legacy JSONObject candle arrays
    // into compact [t,o,h,l,c,v] tuple arrays on first load.
    private fun normalizeToTuples(raw: JSONArray): Pair<JSONArray, Boolean> {
        val n = raw.length()
        if (n == 0) return Pair(JSONArray(), false)
        val first = raw.opt(0)
        if (first is JSONArray) return Pair(raw, false)
        val out = JSONArray()
        for (i in 0 until n) {
            val obj = raw.optJSONObject(i) ?: continue
            out.put(
                makeTuple(
                    obj.optLong("time", 0L),
                    obj.optDouble("open", 0.0),
                    obj.optDouble("high", 0.0),
                    obj.optDouble("low", 0.0),
                    obj.optDouble("close", 0.0),
                    obj.optDouble("volume", 0.0)
                )
            )
        }
        return Pair(out, true)
    }

    private fun tailSliceTuples(source: JSONArray, limit: Int): JSONArray {
        val n = source.length()
        val safeLimit = limit.coerceAtLeast(1)
        if (n <= safeLimit) return source
        val out = JSONArray()
        for (i in (n - safeLimit) until n) {
            out.put(source.get(i))
        }
        return out
    }

    private fun mergeTuples(old: JSONArray?, latest: JSONArray, limit: Int): JSONArray {
        val latestLen = latest.length()
        if (old == null || old.length() == 0) return tailSliceTuples(latest, limit)
        if (latestLen == 0) return tailSliceTuples(old, limit)
        val oldLen = old.length()
        val oldLastTime = readTupleTime(old.opt(oldLen - 1))
        val firstNewTime = readTupleTime(latest.opt(0))
        // Fast path: typical delta sync only replaces the forming tail bar and/or appends newer bars.
        if (firstNewTime >= oldLastTime && oldLastTime > 0L) {
            var sorted = true
            var prev = firstNewTime
            for (i in 1 until latestLen) {
                val t = readTupleTime(latest.opt(i))
                if (t <= prev) { sorted = false; break }
                prev = t
            }
            if (sorted) {
                val prefixLen = if (firstNewTime == oldLastTime) oldLen - 1 else oldLen
                val total = prefixLen + latestLen
                val safeLimit = limit.coerceAtLeast(1)
                val skip = (total - safeLimit).coerceAtLeast(0)
                val out = JSONArray()
                for (i in skip until prefixLen) out.put(old.get(i))
                val newStart = (skip - prefixLen).coerceAtLeast(0)
                for (i in newStart until latestLen) out.put(latest.get(i))
                return out
            }
        }
        val merged = TreeMap<Long, JSONArray>()
        for (i in 0 until oldLen) {
            val item = old.optJSONArray(i) ?: continue
            merged[item.optLong(0, 0L)] = item
        }
        for (i in 0 until latestLen) {
            val item = latest.optJSONArray(i) ?: continue
            merged[item.optLong(0, 0L)] = item
        }
        val out = JSONArray()
        val safeLimit = limit.coerceAtLeast(1)
        val start = (merged.size - safeLimit).coerceAtLeast(0)
        var idx = 0
        for (entry in merged.values) {
            if (idx >= start) out.put(entry)
            idx++
        }
        return out
    }

    private fun sameTupleHistory(a: JSONArray, b: JSONArray): Boolean {
        val n = a.length()
        if (n != b.length()) return false
        if (n == 0) return true
        if (n <= 64) {
            for (i in 0 until n) {
                val left = a.optJSONArray(i) ?: return false
                val right = b.optJSONArray(i) ?: return false
                if (!tupleEqual(left, right)) return false
            }
            return true
        }
        val lastIdx = n - 1
        if (!tupleEqual(a.getJSONArray(0), b.getJSONArray(0))) return false
        if (!tupleEqual(a.getJSONArray(lastIdx), b.getJSONArray(lastIdx))) return false
        if (!tupleEqual(a.getJSONArray(lastIdx - 1), b.getJSONArray(lastIdx - 1))) return false
        val step = maxOf(1, n / 12)
        var i = step
        while (i < lastIdx - 1) {
            if (!tupleEqual(a.getJSONArray(i), b.getJSONArray(i))) return false
            i += step
        }
        return true
    }

    private fun getCachedSeries(key: String): CachedSeriesEntry? {
        synchronized(seriesCache) {
            seriesCache[key]?.let { return it }
        }
        return null
    }

    private fun putCachedSeries(key: String, tuples: JSONArray, updatedAtMs: Long): CachedSeriesEntry {
        val n = tuples.length()
        val last = if (n > 0) tuples.opt(n - 1) else null
        val lastClose = readTupleClose(last).let { if (it.isFinite()) it else 0.0 }
        val lastTime = readTupleTime(last)
        val approxBytes = n.toLong() * 88L
        val entry = CachedSeriesEntry(tuples, lastClose, lastTime, updatedAtMs, approxBytes)
        if (approxBytes <= seriesCacheMaxBytes) {
            synchronized(seriesCache) {
                val previous = seriesCache.remove(key)
                if (previous != null) seriesCacheBytes -= previous.approxBytes
                seriesCache[key] = entry
                seriesCacheBytes += approxBytes
                val it = seriesCache.entries.iterator()
                while ((seriesCache.size > seriesCacheMaxEntries || seriesCacheBytes > seriesCacheMaxBytes) && it.hasNext()) {
                    val eldest = it.next()
                    seriesCacheBytes -= eldest.value.approxBytes
                    it.remove()
                }
            }
        }
        return entry
    }

    private fun readDiskCache(key: String): CachedSeriesEntry? {
        return try {
            val gzFile = diskCacheFile(key)
            val legacyFile = legacyDiskCacheFile(key)
            val (text, fromLegacy) = when {
                gzFile.isFile && gzFile.length() > 2L -> {
                    val content = GZIPInputStream(gzFile.inputStream().buffered()).bufferedReader(Charsets.UTF_8).use { it.readText() }
                    Pair(content, false)
                }
                legacyFile.isFile && legacyFile.length() > 2L -> {
                    Pair(legacyFile.readText(Charsets.UTF_8), true)
                }
                else -> return null
            }
            val raw = JSONArray(text)
            val (tuples, migrated) = normalizeToTuples(raw)
            if (tuples.length() == 0) return null
            // Keep updatedAtMs = 0 so disk hits always paint immediately AND delta-sync tail.
            val entry = putCachedSeries(key, tuples, 0L)
            if (migrated || fromLegacy) scheduleDiskWrite(key, tuples)
            entry
        } catch (_: Exception) {
            null
        }
    }

    private fun getOrReadSeries(key: String): CachedSeriesEntry? =
        getCachedSeries(key) ?: readDiskCache(key)

    // Zero-network, zero-disk-I/O cached last price for watchlist display.
    fun getCachedLastPrice(isLive: Boolean, instrument: String): Double? {
        val prefix = providerPrefix(isCryptoSymbol(instrument), hostFor(isLive)) + instrument + ":"
        synchronized(seriesCache) {
            var bestTime = -1L
            var bestClose: Double? = null
            for ((k, entry) in seriesCache) {
                if (k.startsWith(prefix) && entry.lastClose.isFinite() && entry.lastClose > 0.0 && entry.lastTime >= bestTime) {
                    bestTime = entry.lastTime
                    bestClose = entry.lastClose
                }
            }
            return bestClose
        }
    }

    private fun buildPrevCloseQuote(price: Double, prevClose: Double?, updatedAtMs: Long): WatchlistQuote {
        val validPrev = prevClose?.takeIf { it.isFinite() && it > 0.0 }
        val abs = if (validPrev != null) price - validPrev else null
        val pct = if (validPrev != null) ((price - validPrev) / validPrev) * 100.0 else null
        return WatchlistQuote(price, validPrev, abs, pct, updatedAtMs)
    }

    // Zero-network, zero-disk-I/O daily % change using TradingView's baseline: previous closed D1 bar close.
    fun getCachedDailyChangePct(isLive: Boolean, instrument: String, currentPrice: Double? = null): Double? {
        val d1Key = seriesKey(isCryptoSymbol(instrument), hostFor(isLive), instrument, "D")
        synchronized(seriesCache) {
            val d1 = seriesCache[d1Key] ?: return null
            val len = d1.tuples.length()
            if (len < 2) return null
            val prevBar = d1.tuples.optJSONArray(len - 2) ?: return null
            val prevClose = prevBar.optDouble(4, Double.NaN)
            val price = currentPrice?.takeIf { it.isFinite() && it > 0.0 } ?: d1.lastClose
            if (!prevClose.isFinite() || prevClose <= 0.0 || !price.isFinite() || price <= 0.0) return null
            return ((price - prevClose) / prevClose) * 100.0
        }
    }

    private val watchlistQuoteCache = ConcurrentHashMap<String, WatchlistQuote>()
    // (prevClose, latestBarOpenSec, fetchedAtMs)
    private val prevDailyCloseCache = ConcurrentHashMap<String, Triple<Double, Long, Long>>()
    private val prevCloseTtlMs = 10L * 60L * 1000L

    private fun getCachedPrevD1Close(isLive: Boolean, instrument: String, nowMs: Long): Double? {
        val crypto = isCryptoSymbol(instrument)
        val host = hostFor(isLive)
        val nowSec = nowMs / 1000L
        val cached = prevDailyCloseCache["$host|$instrument"]
        if (cached != null && nowMs - cached.third in 0..prevCloseTtlMs && cached.first.isFinite() && cached.first > 0.0) {
            val cryptoRolled = crypto && (nowSec - cached.second >= 86400L)
            if (!cryptoRolled) return cached.first
        }
        val d1Key = seriesKey(crypto, host, instrument, "D")
        synchronized(seriesCache) {
            val d1 = seriesCache[d1Key]
            val len = d1?.tuples?.length() ?: 0
            if (len >= 2) {
                val latestBarTime = d1!!.tuples.optJSONArray(len - 1)?.optLong(0, 0L) ?: 0L
                val cryptoRolled = crypto && latestBarTime > 0L && (nowSec - latestBarTime >= 86400L)
                if (!cryptoRolled) {
                    val prevClose = d1.tuples.optJSONArray(len - 2)?.optDouble(4, Double.NaN) ?: Double.NaN
                    if (prevClose.isFinite() && prevClose > 0.0) return prevClose
                }
            }
        }
        return null
    }

    fun getCachedWatchlistQuote(isLive: Boolean, instrument: String): WatchlistQuote? {
        val host = hostFor(isLive)
        val nowMs = System.currentTimeMillis()
        val cached = watchlistQuoteCache["$host|$instrument"]
        if (cached != null && cached.price.isFinite() && cached.price > 0.0) {
            val prev = cached.prevClose ?: getCachedPrevD1Close(isLive, instrument, nowMs)
            return buildPrevCloseQuote(cached.price, prev, cached.updatedAtMs)
        }
        val price = getCachedLastPrice(isLive, instrument) ?: return null
        return buildPrevCloseQuote(price, getCachedPrevD1Close(isLive, instrument, nowMs), 0L)
    }

    suspend fun fetchWatchlistQuotes(
        token: String,
        isLive: Boolean,
        instruments: List<String>
    ): Map<String, WatchlistQuote> = withContext(Dispatchers.IO) {
        val distinct = instruments.map { it.trim().uppercase() }.filter { it.isNotEmpty() }.distinct()
        if (distinct.isEmpty()) return@withContext emptyMap()
        val host = hostFor(isLive)
        val nowMs = System.currentTimeMillis()
        val oandaSyms = distinct.filter { !isCryptoSymbol(it) }
        val cryptoSyms = distinct.filter { isCryptoSymbol(it) }
        val out = ConcurrentHashMap<String, WatchlistQuote>()

        coroutineScope {
            val binanceJob = if (cryptoSyms.isNotEmpty()) {
                async(Dispatchers.IO) {
                    try {
                        val bToOrig = HashMap<String, MutableList<String>>()
                        val bSyms = JSONArray()
                        for (sym in cryptoSyms) {
                            val bSym = toBinanceSymbol(sym)
                            val list = bToOrig.getOrPut(bSym) { mutableListOf() }
                            if (list.isEmpty()) bSyms.put(bSym)
                            list.add(sym)
                        }
                        val encoded = java.net.URLEncoder.encode(bSyms.toString(), "UTF-8")
                        val req = Request.Builder()
                            .url("https://api.binance.com/api/v3/ticker/price?symbols=$encoded")
                            .build()
                        val livePrices = HashMap<String, Double>()
                        executeWithRetry(req).use { resp ->
                            if (!resp.isSuccessful) return@async
                            val arr = JSONArray(resp.body?.string() ?: return@async)
                            for (i in 0 until arr.length()) {
                                val item = arr.optJSONObject(i) ?: continue
                                val bSym = item.optString("symbol", "")
                                val price = item.optString("price", "").toDoubleOrNull() ?: continue
                                if (!price.isFinite() || price <= 0.0) continue
                                bToOrig[bSym]?.forEach { orig -> livePrices[orig] = price }
                            }
                        }
                        if (livePrices.isEmpty()) return@async

                        // Fetch previous UTC 1d close (limit=2) once per symbol/TTL to match TradingView daily change.
                        val missingPrev = livePrices.keys.filter { getCachedPrevD1Close(isLive, it, nowMs) == null }
                        if (missingPrev.isNotEmpty()) {
                            missingPrev.map { sym ->
                                async(Dispatchers.IO) {
                                    try {
                                        val dArr = fetchBinanceArray(toBinanceSymbol(sym), "1d", 2)
                                        if (dArr.length() >= 2) {
                                            val prevClose = dArr.optJSONArray(dArr.length() - 2)?.optDouble(4, Double.NaN) ?: Double.NaN
                                            val lastBarTime = dArr.optJSONArray(dArr.length() - 1)?.optLong(0, 0L) ?: 0L
                                            if (prevClose.isFinite() && prevClose > 0.0) {
                                                prevDailyCloseCache["$host|$sym"] = Triple(prevClose, lastBarTime, nowMs)
                                            }
                                        }
                                    } catch (_: Exception) {
                                    }
                                }
                            }.awaitAll()
                        }

                        for ((sym, price) in livePrices) {
                            val prevClose = getCachedPrevD1Close(isLive, sym, nowMs)
                            val quote = buildPrevCloseQuote(price, prevClose, nowMs)
                            out[sym] = quote
                            watchlistQuoteCache["$host|$sym"] = quote
                        }
                    } catch (_: Exception) {
                    }
                }
            } else null

            val oandaJob = if (oandaSyms.isNotEmpty() && token.isNotBlank()) {
                async(Dispatchers.IO) {
                    try {
                        val accountId = resolveAccountId(token, isLive)
                        val joined = java.net.URLEncoder.encode(oandaSyms.joinToString(","), "UTF-8")
                        val req = Request.Builder()
                            .url("https://$host/v3/accounts/$accountId/pricing?instruments=$joined")
                            .header("Authorization", "Bearer $token")
                            .build()
                        val livePrices = HashMap<String, Double>()
                        executeWithRetry(req).use { resp ->
                            if (!resp.isSuccessful) return@async
                            val root = JSONObject(resp.body?.string() ?: return@async)
                            val prices = root.optJSONArray("prices") ?: JSONArray()
                            for (i in 0 until prices.length()) {
                                val item = prices.optJSONObject(i) ?: continue
                                val sym = item.optString("instrument", "")
                                val bids = item.optJSONArray("bids")
                                val asks = item.optJSONArray("asks")
                                if (sym.isNotEmpty() && bids != null && asks != null && bids.length() > 0 && asks.length() > 0) {
                                    val bid = bids.getJSONObject(0).optString("price", "").toDoubleOrNull() ?: continue
                                    val ask = asks.getJSONObject(0).optString("price", "").toDoubleOrNull() ?: continue
                                    val mid = (bid + ask) / 2.0
                                    if (mid.isFinite() && mid > 0.0) livePrices[sym] = mid
                                }
                            }
                        }
                        if (livePrices.isEmpty()) return@async

                        // Fetch previous closed D1 bar (count=2) once per symbol/TTL to match TradingView daily change.
                        val missingPrev = livePrices.keys.filter { getCachedPrevD1Close(isLive, it, nowMs) == null }
                        if (missingPrev.isNotEmpty()) {
                            missingPrev.map { sym ->
                                async(Dispatchers.IO) {
                                    try {
                                        val dArr = fetchOandaArray(token, host, sym, "D", 2)
                                        if (dArr.length() >= 2) {
                                            val prevClose = dArr.optJSONArray(dArr.length() - 2)?.optDouble(4, Double.NaN) ?: Double.NaN
                                            val lastBarTime = dArr.optJSONArray(dArr.length() - 1)?.optLong(0, 0L) ?: 0L
                                            if (prevClose.isFinite() && prevClose > 0.0) {
                                                prevDailyCloseCache["$host|$sym"] = Triple(prevClose, lastBarTime, nowMs)
                                            }
                                        }
                                    } catch (_: Exception) {
                                    }
                                }
                            }.awaitAll()
                        }

                        for ((sym, mid) in livePrices) {
                            val prevClose = getCachedPrevD1Close(isLive, sym, nowMs)
                            val quote = buildPrevCloseQuote(mid, prevClose, nowMs)
                            out[sym] = quote
                            watchlistQuoteCache["$host|$sym"] = quote
                        }
                    } catch (_: Exception) {
                    }
                }
            } else null

            binanceJob?.await()
            oandaJob?.await()
        }
        out
    }

    private val diskCacheMaxBytes = 72L * 1024L * 1024L
    private val diskCacheMaxAgeMs = 30L * 24L * 3600L * 1000L
    private var lastDiskPruneMs = 0L

    private fun pruneDiskCacheIfNeeded(nowMs: Long) {
        if (nowMs - lastDiskPruneMs < 30L * 60L * 1000L) return
        lastDiskPruneMs = nowMs
        try {
            val files = diskCacheDir.listFiles { f ->
                f.isFile && (f.name.endsWith(".json.gz") || f.name.endsWith(".json"))
            } ?: return
            val cutoff = nowMs - diskCacheMaxAgeMs
            val survivors = mutableListOf<File>()
            var totalBytes = 0L
            for (file in files) {
                if (file.lastModified() < cutoff) {
                    file.delete()
                } else {
                    survivors.add(file)
                    totalBytes += file.length()
                }
            }
            if (totalBytes > diskCacheMaxBytes) {
                survivors.sortBy { it.lastModified() }
                for (file in survivors) {
                    if (totalBytes <= diskCacheMaxBytes) break
                    val len = file.length()
                    if (file.delete()) totalBytes -= len
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun scheduleDiskWrite(key: String, tuples: JSONArray) {
        diskWriteScope.launch {
            try {
                val serialized = tuples.toString()
                synchronized(diskWriteLock) {
                    val file = diskCacheFile(key)
                    val temp = File(diskCacheDir, file.name + ".tmp")
                    GZIPOutputStream(temp.outputStream().buffered()).bufferedWriter(Charsets.UTF_8).use {
                        it.write(serialized)
                    }
                    if (!temp.renameTo(file)) {
                        GZIPOutputStream(file.outputStream().buffered()).bufferedWriter(Charsets.UTF_8).use {
                            it.write(serialized)
                        }
                        temp.delete()
                    }
                    val legacy = legacyDiskCacheFile(key)
                    if (legacy.isFile) legacy.delete()
                    pruneDiskCacheIfNeeded(System.currentTimeMillis())
                }
            } catch (_: Exception) {
            }
        }
    }

    // Mark cached series stale while preserving their warm bars so forced reloads
    // delta-sync the newest candles in 1 HTTP call instead of redownloading 10,000 bars.
    fun clearCache() {
        synchronized(seriesCache) {
            seriesCache.values.forEach { it.updatedAtMs = 0L }
        }
    }

    private fun computeVpSourceCount(chartTf: String, selectedVpTf: String, vpLookbackBars: Int): Int {
        val chartSeconds = secondsByTf[chartTf] ?: 300
        val sourceSeconds = secondsByTf[selectedVpTf] ?: chartSeconds
        return ceil(chartSeconds.toDouble() * vpLookbackBars.coerceIn(1, 100000).toDouble() / sourceSeconds.toDouble())
            .toInt()
            .plus(2)
            .coerceIn(1, 100000)
    }

    private fun resolveVpTf(vpSourceTf: String, granularity: String): String =
        vpSourceTf.uppercase().takeIf { secondsByTf.containsKey(it) } ?: granularity

    private fun buildPayloadJson(
        main: JSONArray,
        vpAuto: JSONArray,
        selectedVpTf: String,
        mtfMap: Map<String, JSONArray>
    ): String {
        val payload = JSONObject()
        payload.put("main", main)
        payload.put("vpAuto", vpAuto)
        payload.put("vpAutoTf", selectedVpTf)
        payload.put("m5", mtfMap["M5"] ?: JSONArray())
        payload.put("m15", mtfMap["M15"] ?: JSONArray())
        payload.put("m30", mtfMap["M30"] ?: JSONArray())
        payload.put("h1", mtfMap["H1"] ?: JSONArray())
        payload.put("h4", mtfMap["H4"] ?: JSONArray())
        payload.put("d1", mtfMap["D"] ?: JSONArray())
        return payload.toString()
    }

    // Retry transient gateway/server/network failures without asking the user to reconnect.
    private suspend fun executeWithRetry(request: Request): Response {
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
            delay(500L * (1L shl attempt))
        }
        throw lastError ?: IOException("Request failed after retries")
    }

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

    private fun toBinanceInterval(granularity: String): String = when (granularity) {
        "M1" -> "1m"
        "M5" -> "5m"
        "M15" -> "15m"
        "M30" -> "30m"
        "H1" -> "1h"
        "H4" -> "4h"
        "D" -> "1d"
        else -> "5m"
    }

    private suspend fun fetchBinanceArray(
        symbol: String,
        interval: String,
        limit: Int,
        startTime: Long? = null,
        endTime: Long? = null
    ): JSONArray {
        val params = StringBuilder("symbol=$symbol&interval=$interval&limit=${limit.coerceIn(1, 1000)}")
        if (startTime != null) params.append("&startTime=").append(startTime)
        if (endTime != null) params.append("&endTime=").append(endTime)
        val url = "https://api.binance.com/api/v3/klines?$params"
        val req = Request.Builder().url(url).build()
        executeWithRetry(req).use { resp ->
            val body = resp.body?.string() ?: throw Exception("Empty Binance response")
            if (!resp.isSuccessful) throw Exception("Binance HTTP ${resp.code}:$body")
            val raw = JSONArray(body)
            val out = JSONArray()
            for (i in 0 until raw.length()) {
                val k = raw.getJSONArray(i)
                out.put(
                    makeTuple(
                        k.getLong(0) / 1000L,
                        k.getString(1).toDouble(),
                        k.getString(2).toDouble(),
                        k.getString(3).toDouble(),
                        k.getString(4).toDouble(),
                        k.getString(5).toDouble()
                    )
                )
            }
            return out
        }
    }

    private suspend fun fetchBinanceHistory(symbol: String, interval: String, total: Int): JSONArray {
        val requested = total.coerceIn(1, 100000)
        val merged = TreeMap<Long, JSONArray>()
        var endTime: Long? = null
        while (merged.size < requested) {
            val batchSize = minOf(1000, requested - merged.size)
            val page = fetchBinanceArray(symbol, interval, batchSize, endTime = endTime)
            if (page.length() == 0) break
            var oldestMs = Long.MAX_VALUE
            for (i in 0 until page.length()) {
                val tuple = page.getJSONArray(i)
                val openSec = tuple.getLong(0)
                val openMs = openSec * 1000L
                if (openMs < oldestMs) oldestMs = openMs
                merged[openSec] = tuple
            }
            if (page.length() < batchSize || oldestMs == Long.MAX_VALUE) break
            val nextEnd = oldestMs - 1L
            if (nextEnd == endTime) break
            endTime = nextEnd
        }
        val out = JSONArray()
        val start = (merged.size - requested).coerceAtLeast(0)
        var idx = 0
        for (entry in merged.values) {
            if (idx >= start) out.put(entry)
            idx++
        }
        return out
    }

    private suspend fun fetchOandaArray(
        token: String,
        host: String,
        instrument: String,
        granularity: String,
        count: Int,
        to: String? = null,
        from: String? = null
    ): JSONArray {
        if (token.isBlank()) throw Exception("OANDA API token required")
        val toParam = if (to != null) "&to=" + java.net.URLEncoder.encode(to, "UTF-8") else ""
        val fromParam = if (from != null) "&from=" + java.net.URLEncoder.encode(from, "UTF-8") else ""
        val url = "https://$host/v3/instruments/$instrument/candles?granularity=$granularity&count=$count&price=M$toParam$fromParam"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .build()
        executeWithRetry(req).use { resp ->
            val body = resp.body?.string() ?: throw Exception("Empty OANDA response")
            if (!resp.isSuccessful) throw Exception("OANDA HTTP ${resp.code}:$body")
            val root = JSONObject(body)
            val candles = root.getJSONArray("candles")
            val out = JSONArray()
            for (i in 0 until candles.length()) {
                val c = candles.getJSONObject(i)
                val mid = c.getJSONObject("mid")
                val epochSec = Instant.parse(c.getString("time")).epochSecond
                out.put(
                    makeTuple(
                        epochSec,
                        mid.getString("o").toDouble(),
                        mid.getString("h").toDouble(),
                        mid.getString("l").toDouble(),
                        mid.getString("c").toDouble(),
                        c.optLong("volume", 1L).toDouble()
                    )
                )
            }
            return out
        }
    }

    private suspend fun fetchOandaHistory(
        token: String,
        host: String,
        instrument: String,
        granularity: String,
        total: Int
    ): JSONArray {
        val merged = TreeMap<Long, JSONArray>()
        var cursor: String? = null
        val requestedTotal = total.coerceIn(1, 100000)
        while (merged.size < requestedTotal) {
            val requestCount = minOf(5000, requestedTotal - merged.size)
            val page = fetchOandaArray(token, host, instrument, granularity, requestCount, cursor)
            if (page.length() == 0) break
            var oldest = Long.MAX_VALUE
            for (i in 0 until page.length()) {
                val tuple = page.getJSONArray(i)
                val time = tuple.getLong(0)
                if (time < oldest) oldest = time
                merged[time] = tuple
            }
            if (page.length() < requestCount || oldest == Long.MAX_VALUE) break
            val nextCursor = Instant.ofEpochSecond(oldest).toString()
            if (nextCursor == cursor) break
            cursor = nextCursor
        }
        val out = JSONArray()
        val start = (merged.size - requestedTotal).coerceAtLeast(0)
        var idx = 0
        for (entry in merged.values) {
            if (idx >= start) out.put(entry)
            idx++
        }
        return out
    }

    // Inclusive delta fetch: grabs the still-forming candle AND every newer candle in 1 HTTP call.
    private suspend fun fetchNewBinanceCandles(symbol: String, interval: String, lastTimeSec: Long): JSONArray {
        val merged = TreeMap<Long, JSONArray>()
        var startMs = lastTimeSec.coerceAtLeast(0L) * 1000L
        while (true) {
            val page = fetchBinanceArray(symbol, interval, 1000, startTime = startMs)
            if (page.length() == 0) break
            var newestMs = 0L
            for (i in 0 until page.length()) {
                val tuple = page.getJSONArray(i)
                val time = tuple.getLong(0)
                merged[time] = tuple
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

    // Inclusive delta fetch clamped safely behind now() so OANDA never rejects a future `from`.
    private suspend fun fetchNewOandaCandles(
        token: String,
        host: String,
        instrument: String,
        granularity: String,
        lastTimeSec: Long
    ): JSONArray {
        val merged = TreeMap<Long, JSONArray>()
        val nowSec = Instant.now().epochSecond
        val safeFrom = minOf(lastTimeSec, nowSec - 1L).coerceAtLeast(0L)
        var cursor = Instant.ofEpochSecond(safeFrom).toString()
        while (true) {
            val page = fetchOandaArray(token, host, instrument, granularity, 5000, from = cursor)
            if (page.length() == 0) break
            var newest = 0L
            for (i in 0 until page.length()) {
                val tuple = page.getJSONArray(i)
                val time = tuple.getLong(0)
                merged[time] = tuple
                newest = maxOf(newest, time)
            }
            if (page.length() < 5000 || newest <= safeFrom) break
            val nextSec = minOf(newest + 1L, Instant.now().epochSecond - 1L)
            val nextCursor = Instant.ofEpochSecond(nextSec).toString()
            if (nextCursor == cursor) break
            cursor = nextCursor
        }
        val out = JSONArray()
        merged.values.forEach { out.put(it) }
        return out
    }

    private suspend fun loadSeries(
        crypto: Boolean,
        token: String,
        host: String,
        instrument: String,
        granularity: String,
        requestedCount: Int,
        forceRefresh: Boolean,
        respectTtl: Boolean
    ): Pair<CachedSeriesEntry, Boolean> {
        val count = requestedCount.coerceIn(1, 100000)
        val key = seriesKey(crypto, host, instrument, granularity)
        val cached = getOrReadSeries(key)
        val now = System.currentTimeMillis()
        val cachedLen = cached?.tuples?.length() ?: 0

        if (!forceRefresh && respectTtl && cached != null && cachedLen >= count && cached.updatedAtMs > 0L) {
            val ageMs = now - cached.updatedAtMs
            if (ageMs in 0..seriesTtlMs(granularity)) {
                return Pair(cached, false)
            }
        }

        val freshTuples: JSONArray
        val changed: Boolean
        if (cached != null && cachedLen >= count && cached.lastTime > 0L) {
            // Warm delta sync: 1 HTTP call refreshes the forming bar + any missed bars.
            val newBars = if (crypto) {
                fetchNewBinanceCandles(toBinanceSymbol(instrument), toBinanceInterval(granularity), cached.lastTime)
            } else {
                fetchNewOandaCandles(token, host, instrument, granularity, cached.lastTime)
            }
            val merged = mergeTuples(cached.tuples, newBars, maxOf(cachedLen, count))
            changed = !sameTupleHistory(cached.tuples, merged)
            if (changed) scheduleDiskWrite(key, merged)
            freshTuples = merged
        } else {
            val downloaded = if (crypto) {
                fetchBinanceHistory(toBinanceSymbol(instrument), toBinanceInterval(granularity), count)
            } else if (count > 5000) {
                fetchOandaHistory(token, host, instrument, granularity, count)
            } else {
                fetchOandaArray(token, host, instrument, granularity, count)
            }
            freshTuples = mergeTuples(cached?.tuples, downloaded, maxOf(count, downloaded.length()))
            changed = cached == null || !sameTupleHistory(cached.tuples, freshTuples)
            if (changed) scheduleDiskWrite(key, freshTuples)
        }

        val updated = putCachedSeries(key, freshTuples, now)
        return Pair(updated, changed)
    }

    // Zero-network warm-start loader: checks RAM LRU first, then persisted disk files.
    // Returns immediately whenever `main` has cached candles so the chart renders in <100ms.
    suspend fun loadWarmBundle(
        isLive: Boolean,
        instrument: String,
        granularity: String,
        historyCount: Int,
        vpSourceTf: String,
        vpLookbackBars: Int
    ): ChartBundlePayload? = withContext(Dispatchers.IO) {
        val crypto = isCryptoSymbol(instrument)
        val host = hostFor(isLive)
        val safeHistory = historyCount.coerceIn(1, 100000)
        val mainEntry = getOrReadSeries(seriesKey(crypto, host, instrument, granularity)) ?: return@withContext null
        if (mainEntry.tuples.length() == 0) return@withContext null

        val mainSlice = tailSliceTuples(mainEntry.tuples, safeHistory)
        val selectedVpTf = resolveVpTf(vpSourceTf, granularity)
        val vpCount = computeVpSourceCount(granularity, selectedVpTf, vpLookbackBars)
        val vpSlice = if (selectedVpTf == granularity) {
            tailSliceTuples(mainSlice, vpCount)
        } else {
            getOrReadSeries(seriesKey(crypto, host, instrument, selectedVpTf))
                ?.let { tailSliceTuples(it.tuples, vpCount) }
                ?: JSONArray()
        }

        val mtfMap = HashMap<String, JSONArray>(mtfSlots.size)
        var allMtfPresent = true
        for (tf in mtfSlots) {
            val cached = if (tf == granularity) mainEntry else getOrReadSeries(seriesKey(crypto, host, instrument, tf))
            if (cached != null && cached.tuples.length() > 0) {
                mtfMap[tf] = tailSliceTuples(cached.tuples, 500)
            } else {
                mtfMap[tf] = JSONArray()
                allMtfPresent = false
            }
        }

        ChartBundlePayload(
            json = buildPayloadJson(mainSlice, vpSlice, selectedVpTf, mtfMap),
            lastClose = mainEntry.lastClose,
            vpAutoTf = selectedVpTf,
            hasAllMtf = allMtfPresent,
            fromCache = true,
            barCount = mainSlice.length()
        )
    }

    // Stage A (critical path): fetch/delta-sync `main` + `vpAuto` in parallel so live
    // candles and Volume Profile appear immediately without waiting on 6 MTF requests.
    suspend fun fetchPrimaryStage(
        token: String,
        isLive: Boolean,
        instrument: String,
        granularity: String,
        historyCount: Int = 10000,
        vpSourceTf: String = "M1",
        vpLookbackBars: Int = 360,
        forceRefresh: Boolean = false,
        onProgress: ((done: Int, total: Int, detail: String) -> Unit)? = null
    ): Result<ChartBundlePayload> = withContext(Dispatchers.IO) {
        try {
            val crypto = isCryptoSymbol(instrument)
            val host = hostFor(isLive)
            val safeHistory = historyCount.coerceIn(1, 100000)
            val selectedVpTf = resolveVpTf(vpSourceTf, granularity)
            val vpCount = computeVpSourceCount(granularity, selectedVpTf, vpLookbackBars)
            val needSeparateVp = selectedVpTf != granularity
            val totalSteps = if (needSeparateVp) 2 else 1
            val doneSteps = AtomicInteger(0)

            val (mainPair, vpEntry) = coroutineScope {
                val mainDeferred = async(Dispatchers.IO) {
                    val result = loadSeries(
                        crypto, token, host, instrument, granularity, safeHistory,
                        forceRefresh = forceRefresh,
                        respectTtl = !forceRefresh
                    )
                    val done = doneSteps.incrementAndGet()
                    onProgress?.invoke(done, totalSteps, "$granularity ready · $done/$totalSteps")
                    result
                }
                val vpDeferred = if (needSeparateVp) {
                    async(Dispatchers.IO) {
                        val result = try {
                            loadSeries(
                                crypto, token, host, instrument, selectedVpTf, vpCount,
                                forceRefresh = forceRefresh,
                                respectTtl = !forceRefresh
                            ).first
                        } catch (_: Exception) {
                            null
                        }
                        val done = doneSteps.incrementAndGet()
                        onProgress?.invoke(done, totalSteps, "VP $selectedVpTf ready · $done/$totalSteps")
                        result
                    }
                } else {
                    null
                }
                Pair(mainDeferred.await(), vpDeferred?.await())
            }

            val mainEntry = mainPair.first
            val mainSlice = tailSliceTuples(mainEntry.tuples, safeHistory)
            val vpSlice = when {
                !needSeparateVp -> tailSliceTuples(mainSlice, vpCount)
                vpEntry != null -> tailSliceTuples(vpEntry.tuples, vpCount)
                else -> JSONArray()
            }

            // Include any already-cached MTF slots (RAM or disk) so Stage A renders indicators instantly.
            val mtfMap = HashMap<String, JSONArray>(mtfSlots.size)
            var hasAllMtf = true
            for (tf in mtfSlots) {
                val entry = if (tf == granularity) mainEntry else getOrReadSeries(seriesKey(crypto, host, instrument, tf))
                if (entry != null && entry.tuples.length() > 0) {
                    mtfMap[tf] = tailSliceTuples(entry.tuples, 500)
                } else {
                    mtfMap[tf] = JSONArray()
                    hasAllMtf = false
                }
            }

            Result.success(
                ChartBundlePayload(
                    json = buildPayloadJson(mainSlice, vpSlice, selectedVpTf, mtfMap),
                    lastClose = mainEntry.lastClose,
                    vpAutoTf = selectedVpTf,
                    hasAllMtf = hasAllMtf,
                    fromCache = false,
                    barCount = mainSlice.length()
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // Stage B (background): refresh only secondary MTF context series that are missing or past TTL.
    suspend fun fetchMtfStage(
        token: String,
        isLive: Boolean,
        instrument: String,
        granularity: String,
        forceRefresh: Boolean = false,
        includeUnchanged: Boolean = false
    ): Result<MtfPatchPayload> = withContext(Dispatchers.IO) {
        try {
            val crypto = isCryptoSymbol(instrument)
            val host = hostFor(isLive)
            val targets = mtfSlots.filter { it != granularity }
            val results = coroutineScope {
                targets.map { tf ->
                    async(Dispatchers.IO) {
                        val pair = loadSeries(
                            crypto, token, host, instrument, tf, 500,
                            forceRefresh = forceRefresh,
                            respectTtl = !forceRefresh
                        )
                        Triple(tf, pair.first, pair.second)
                    }
                }.awaitAll()
            }

            val patch = JSONObject()
            var updatedCount = 0
            for ((tf, entry, changed) in results) {
                if ((changed || includeUnchanged) && entry.tuples.length() > 0) {
                    val slotName = when (tf) {
                        "M5" -> "m5"
                        "M15" -> "m15"
                        "M30" -> "m30"
                        "H1" -> "h1"
                        "H4" -> "h4"
                        else -> "d1"
                    }
                    patch.put(slotName, tailSliceTuples(entry.tuples, 500))
                    updatedCount++
                }
            }
            Result.success(MtfPatchPayload(patch.toString(), updatedCount))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // Dedicated fast path when VP mode/lookback changes: never cancels or reloads main/MTF.
    suspend fun fetchVpOnly(
        token: String,
        isLive: Boolean,
        instrument: String,
        granularity: String,
        vpSourceTf: String,
        vpLookbackBars: Int
    ): Result<VpPatchPayload> = withContext(Dispatchers.IO) {
        try {
            val crypto = isCryptoSymbol(instrument)
            val host = hostFor(isLive)
            val selectedVpTf = resolveVpTf(vpSourceTf, granularity)
            val vpCount = computeVpSourceCount(granularity, selectedVpTf, vpLookbackBars)
            val entry = if (selectedVpTf == granularity) {
                getOrReadSeries(seriesKey(crypto, host, instrument, granularity))
                    ?: loadSeries(crypto, token, host, instrument, granularity, vpCount, forceRefresh = false, respectTtl = true).first
            } else {
                loadSeries(crypto, token, host, instrument, selectedVpTf, vpCount, forceRefresh = false, respectTtl = true).first
            }
            val slice = tailSliceTuples(entry.tuples, vpCount)
            Result.success(VpPatchPayload(slice.toString(), selectedVpTf))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // Low-priority speculative pre-warm for adjacent markets/timeframes.
    suspend fun prefetchMarketSeries(
        token: String,
        isLive: Boolean,
        instrument: String,
        granularity: String,
        historyCount: Int,
        vpSourceTf: String,
        vpLookbackBars: Int
    ) = withContext(Dispatchers.IO) {
        try {
            val crypto = isCryptoSymbol(instrument)
            val host = hostFor(isLive)
            val safeHistory = historyCount.coerceIn(1, 100000)
            loadSeries(
                crypto, token, host, instrument, granularity, safeHistory,
                forceRefresh = false,
                respectTtl = true
            )
            val selectedVpTf = resolveVpTf(vpSourceTf, granularity)
            if (selectedVpTf != granularity) {
                val vpCount = computeVpSourceCount(granularity, selectedVpTf, vpLookbackBars)
                loadSeries(
                    crypto, token, host, instrument, selectedVpTf, vpCount,
                    forceRefresh = false,
                    respectTtl = true
                )
            }
        } catch (_: Exception) {
            // Prefetch is strictly opportunistic and never surfaces errors.
        }
    }

    private suspend fun resolveAccountId(token: String, isLive: Boolean): String {
        if (token.isBlank()) throw Exception("OANDA API token required")
        val acctKey = "$token|$isLive"
        val known = cachedAccountId
        if (known != null && cachedAccountKey == acctKey) return known
        val host = hostFor(isLive)
        val req = Request.Builder()
            .url("https://$host/v3/accounts")
            .header("Authorization", "Bearer $token")
            .build()
        executeWithRetry(req).use { resp ->
            val body = resp.body?.string() ?: throw Exception("Empty accounts response")
            if (!resp.isSuccessful) throw Exception("Accounts HTTP ${resp.code}:$body")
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
        onTick: (price: Double, epochSec: Long, volumeDelta: Double, spread: Double) -> Unit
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
        onTick: (price: Double, epochSec: Long, volumeDelta: Double, spread: Double) -> Unit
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
                        onTick(price, epochSec, json.getString("q").toDouble(), -1.0)
                    } catch (_: Exception) {
                    }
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
        onTick: (price: Double, epochSec: Long, volumeDelta: Double, spread: Double) -> Unit
    ) {
        if (token.isBlank()) {
            onStatus(false)
            return
        }
        val accountId = try {
            resolveAccountId(token, isLive)
        } catch (_: Exception) {
            onStatus(false)
            return
        }

        val host = if (isLive) "stream-fxtrade.oanda.com" else "stream-fxpractice.oanda.com"
        val url = "https://$host/v3/accounts/$accountId/pricing/stream?instruments=$instrument"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .build()
        try {
            oandaStreamClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    onStatus(false)
                    return
                }
                onStatus(true)
                val source = resp.body?.source() ?: return
                while (currentCoroutineContext().isActive && !source.exhausted()) {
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
                            val spread = (ask - bid).coerceAtLeast(0.0)
                            val epochSec = Instant.parse(json.getString("time")).epochSecond
                            onTick(mid, epochSec, 1.0, spread)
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
