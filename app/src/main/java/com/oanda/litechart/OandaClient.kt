package com.oanda.litechart

import android.content.Context
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.LinkedHashMap
import java.util.Locale
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.ceil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject

class OandaClient private constructor(context: Context) {

    private val appContext = context.applicationContext

    companion object {
        @Volatile private var instance: OandaClient? = null
        fun getInstance(context: Context): OandaClient {
            return instance ?: synchronized(this) {
                instance ?: OandaClient(context.applicationContext).also { instance = it }
            }
        }
    }

    data class ChartBundlePayload(
        val json: String,
        val lastClose: Double,
        val vpAutoTf: String,
        val hasAllMtf: Boolean,
        val fromCache: Boolean,
        val barCount: Int,
        val changed: Boolean = true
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

    data class CachedCandleBar(
        val timeSec: Long,
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double,
        val volume: Double
    )

    private class CachedSeriesEntry(
        val tuples: JSONArray,
        val lastClose: Double,
        val lastTime: Long,
        var updatedAtMs: Long,
        val approxBytes: Long,
        var historyExhausted: Boolean = false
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

    private val streamClient = restClient.newBuilder()
        .dispatcher(Dispatcher())
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    // OANDA emits HEARTBEAT lines every ~5s; a 20s readTimeout forces automatic
    // reconnect on silent Wi-Fi/cellular drops instead of blocking forever.
    private val oandaStreamClient = restClient.newBuilder()
        .dispatcher(Dispatcher())
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    // Byte-bounded LRU cache of immutable compact tuple arrays:
    // [[timeSec, open, high, low, close, volume], ...]
    // Shared across all chart timeframes for the same (provider, instrument, granularity).
    private val seriesCache = object : LinkedHashMap<String, CachedSeriesEntry>(32, 0.75f, true) {}
    private val seriesCacheMaxEntries = 90
    private val seriesCacheMaxBytes = 36L * 1024L * 1024L
    private var seriesCacheBytes = 0L
    private val keyMutexes = ConcurrentHashMap<String, Mutex>()
    private val cacheEpoch = AtomicLong(0L)

    private val diskCacheDir = File(appContext.filesDir, "dcc_candle_history").apply { mkdirs() }
    private val diskWriteScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val diskWriteLock = Any()
    private val diskWriteSeq = AtomicLong(0L)
    private val diskWriteVersions = ConcurrentHashMap<String, Long>()
    private val digestCache = HashMap<String, String>()

    @Volatile private var cachedAccount: Pair<String, String>? = null
    private val hostCooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val oandaStreamFailCount = AtomicInteger(0)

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
    private val accountMutex = Mutex()
    private val binanceWsFailCount = AtomicInteger(0)
    private val nyZoneId = ZoneId.of("America/New_York")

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
        arr.put(if (open.isFinite()) open else 0.0)
        arr.put(if (high.isFinite()) high else 0.0)
        arr.put(if (low.isFinite()) low else 0.0)
        arr.put(if (close.isFinite()) close else 0.0)
        arr.put(if (volume.isFinite() && volume >= 0.0) volume else 0.0)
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

    private fun isValidOhlc(open: Double, high: Double, low: Double, close: Double): Boolean =
        open.isFinite() && high.isFinite() && low.isFinite() && close.isFinite() &&
            open > 0.0 && high > 0.0 && low > 0.0 && close > 0.0 &&
            high >= low

    // Backwards-compatible reader: seamlessly converts legacy JSONObject candle arrays
    // into compact [t,o,h,l,c,v] tuple arrays on first load.
    private fun normalizeToTuples(raw: JSONArray): Pair<JSONArray, Boolean> {
        val n = raw.length()
        if (n == 0) return Pair(JSONArray(), false)
        val first = raw.opt(0)
        if (first is JSONArray) {
            var allValid = true
            for (i in 0 until n) {
                val row = raw.optJSONArray(i)
                if (row == null || row.length() < 5 || row.optLong(0, 0L) <= 0L ||
                    !isValidOhlc(row.optDouble(1, Double.NaN), row.optDouble(2, Double.NaN), row.optDouble(3, Double.NaN), row.optDouble(4, Double.NaN))
                ) {
                    allValid = false
                    break
                }
            }
            if (allValid) return Pair(raw, false)
            val cleaned = JSONArray()
            for (i in 0 until n) {
                val row = raw.optJSONArray(i) ?: continue
                if (row.length() < 5) continue
                val t = row.optLong(0, 0L)
                val o = row.optDouble(1, Double.NaN)
                val h = row.optDouble(2, Double.NaN)
                val l = row.optDouble(3, Double.NaN)
                val c = row.optDouble(4, Double.NaN)
                if (t <= 0L || !isValidOhlc(o, h, l, c)) continue
                cleaned.put(makeTuple(t, o, h, l, c, row.optDouble(5, 0.0)))
            }
            return Pair(cleaned, true)
        }
        val out = JSONArray()
        for (i in 0 until n) {
            val obj = raw.optJSONObject(i) ?: continue
            val t = obj.optLong("time", 0L)
            val o = obj.optDouble("open", Double.NaN)
            val h = obj.optDouble("high", Double.NaN)
            val l = obj.optDouble("low", Double.NaN)
            val c = obj.optDouble("close", Double.NaN)
            if (t <= 0L || !isValidOhlc(o, h, l, c)) continue
            out.put(makeTuple(t, o, h, l, c, obj.optDouble("volume", 0.0)))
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
        for (i in n - 1 downTo 0) {
            val left = a.optJSONArray(i) ?: return false
            val right = b.optJSONArray(i) ?: return false
            if (!tupleEqual(left, right)) return false
        }
        return true
    }

    private fun getCachedSeries(key: String): CachedSeriesEntry? {
        synchronized(seriesCache) {
            seriesCache[key]?.let { return it }
        }
        return null
    }

    private fun putCachedSeries(
        key: String,
        tuples: JSONArray,
        updatedAtMs: Long,
        historyExhausted: Boolean = false,
        onlyIfAbsent: Boolean = false
    ): CachedSeriesEntry {
        val n = tuples.length()
        val last = if (n > 0) tuples.opt(n - 1) else null
        val lastClose = readTupleClose(last).let { if (it.isFinite()) it else 0.0 }
        val lastTime = readTupleTime(last)
        val approxBytes = n.toLong() * 288L
        val entry = CachedSeriesEntry(tuples, lastClose, lastTime, updatedAtMs, approxBytes, historyExhausted)
        synchronized(seriesCache) {
            if (onlyIfAbsent) {
                seriesCache[key]?.let { return it }
            }
            val previous = seriesCache.remove(key)
            if (previous != null) seriesCacheBytes -= previous.approxBytes
            if (approxBytes <= seriesCacheMaxBytes) {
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
        val gzFile = diskCacheFile(key)
        val legacyFile = legacyDiskCacheFile(key)
        var usedGz = false
        var usedLegacy = false
        return try {
            val (text, fromLegacy) = when {
                gzFile.isFile && gzFile.length() > 2L -> {
                    usedGz = true
                    val content = GZIPInputStream(gzFile.inputStream().buffered()).bufferedReader(Charsets.UTF_8).use { it.readText() }
                    Pair(content, false)
                }
                legacyFile.isFile && legacyFile.length() > 2L -> {
                    usedLegacy = true
                    Pair(legacyFile.readText(Charsets.UTF_8), true)
                }
                else -> return null
            }
            val raw = JSONArray(text)
            val (tuples, migrated) = normalizeToTuples(raw)
            if (tuples.length() == 0) return null
            // Keep updatedAtMs = 0 so disk hits always paint immediately AND delta-sync tail.
            // Use onlyIfAbsent so a slow disk read never clobbers a fresher RAM entry.
            val entry = putCachedSeries(key, tuples, 0L, onlyIfAbsent = true)
            if ((migrated || fromLegacy) && entry.tuples === tuples) scheduleDiskWrite(key, tuples)
            entry
        } catch (_: Exception) {
            try { if (usedGz && gzFile.isFile) gzFile.delete() } catch (_: Exception) {}
            try { if (usedLegacy && legacyFile.isFile) legacyFile.delete() } catch (_: Exception) {}
            null
        }
    }

    private fun getOrReadSeries(key: String): CachedSeriesEntry? =
        getCachedSeries(key) ?: readDiskCache(key)

    // Zero-network, zero-disk-I/O cached last price for watchlist display.
    fun getCachedLastPrice(isLive: Boolean, instrument: String): Double? {
        val prefix = providerPrefix(isCryptoSymbol(instrument), hostFor(isLive)) + instrument + ":"
        synchronized(seriesCache) {
            var bestUpdated = -1L
            var bestTime = -1L
            var bestClose: Double? = null
            for ((k, entry) in seriesCache) {
                if (k.startsWith(prefix) && entry.lastClose.isFinite() && entry.lastClose > 0.0) {
                    val isBetter = entry.updatedAtMs > bestUpdated ||
                        (entry.updatedAtMs == bestUpdated && entry.lastTime >= bestTime)
                    if (isBetter) {
                        bestUpdated = entry.updatedAtMs
                        bestTime = entry.lastTime
                        bestClose = entry.lastClose
                    }
                }
            }
            return bestClose
        }
    }

    /**
     * Zero-network snapshot of the most recent cached OHLCV bars for the active chart.
     */
    fun getRecentCachedCandles(
        isLive: Boolean,
        instrument: String,
        granularity: String,
        maxBars: Int = 40
    ): List<CachedCandleBar> {
        val cleanSym = instrument.trim().uppercase(Locale.US)
        val cleanTf = granularity.trim().uppercase(Locale.US)
        if (cleanSym.isEmpty() || cleanTf.isEmpty()) return emptyList()
        val key = seriesKey(isCryptoSymbol(cleanSym), hostFor(isLive), cleanSym, cleanTf)
        val limit = maxBars.coerceIn(1, 400)
        synchronized(seriesCache) {
            val entry = seriesCache[key] ?: return emptyList()
            val arr = entry.tuples
            val total = arr.length()
            if (total == 0) return emptyList()
            val start = (total - limit).coerceAtLeast(0)
            val out = ArrayList<CachedCandleBar>(total - start)
            for (i in start until total) {
                val t = arr.optJSONArray(i) ?: continue
                if (t.length() < 5) continue
                val timeSec = t.optLong(0, -1L)
                val open = t.optDouble(1, Double.NaN)
                val high = t.optDouble(2, Double.NaN)
                val low = t.optDouble(3, Double.NaN)
                val close = t.optDouble(4, Double.NaN)
                val vol = if (t.length() >= 6) t.optDouble(5, 0.0) else 0.0
                if (timeSec <= 0L || !open.isFinite() || !high.isFinite() || !low.isFinite() || !close.isFinite()) continue
                out.add(CachedCandleBar(timeSec, open, high, low, close, if (vol.isFinite()) vol else 0.0))
            }
            return out
        }
    }

    private fun buildPrevCloseQuote(price: Double, prevClose: Double?, updatedAtMs: Long): WatchlistQuote {
        val validPrev = prevClose?.takeIf { it.isFinite() && it > 0.0 }
        val abs = if (validPrev != null) price - validPrev else null
        val pct = if (validPrev != null) ((price - validPrev) / validPrev) * 100.0 else null
        return WatchlistQuote(price, validPrev, abs, pct, updatedAtMs)
    }

    private fun currentTradingDayOpenSec(crypto: Boolean, nowSec: Long): Long {
        if (crypto) return (nowSec / 86400L) * 86400L
        val zdt = ZonedDateTime.ofInstant(Instant.ofEpochSecond(nowSec), nyZoneId)
        val dayStartDate = if (zdt.hour < 17) zdt.toLocalDate().minusDays(1) else zdt.toLocalDate()
        return dayStartDate.atTime(17, 0).atZone(nyZoneId).toEpochSecond()
    }

    private fun hasDailyBarRolled(crypto: Boolean, latestBarOpenSec: Long, nowSec: Long): Boolean {
        if (latestBarOpenSec <= 0L) return true
        return if (crypto) {
            nowSec - latestBarOpenSec >= 86400L
        } else {
            val zdt = ZonedDateTime.ofInstant(Instant.ofEpochSecond(nowSec), nyZoneId)
            val dow = zdt.dayOfWeek.value // 1=Mon .. 7=Sun
            if (dow == 6 || (dow == 7 && zdt.hour < 17) || (dow == 5 && zdt.hour >= 17)) {
                // Weekend: latest closed FX daily session opened Thursday 17:00 NY.
                val fridayDate = when (dow) {
                    5 -> zdt.toLocalDate()
                    6 -> zdt.toLocalDate().minusDays(1)
                    else -> zdt.toLocalDate().minusDays(2)
                }
                val lastSessionOpenSec = fridayDate.minusDays(1).atTime(17, 0).atZone(nyZoneId).toEpochSecond()
                latestBarOpenSec < lastSessionOpenSec - 3600L
            } else {
                latestBarOpenSec < currentTradingDayOpenSec(false, nowSec) - 3600L
            }
        }
    }

    private fun quoteCacheKey(crypto: Boolean, host: String, instrument: String): String =
        if (crypto) "B|$instrument" else "$host|$instrument"

    // Zero-network, zero-disk-I/O daily % change using TradingView's baseline: previous closed D1 bar close.
    fun getCachedDailyChangePct(isLive: Boolean, instrument: String, currentPrice: Double? = null): Double? {
        val crypto = isCryptoSymbol(instrument)
        val d1Key = seriesKey(crypto, hostFor(isLive), instrument, "D")
        val nowSec = System.currentTimeMillis() / 1000L
        synchronized(seriesCache) {
            val d1 = seriesCache[d1Key] ?: return null
            val len = d1.tuples.length()
            if (len < 2) return null
            val latestBarTime = d1.tuples.optJSONArray(len - 1)?.optLong(0, 0L) ?: 0L
            if (hasDailyBarRolled(crypto, latestBarTime, nowSec)) return null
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
    private val prevCloseFailUntilMs = ConcurrentHashMap<String, Long>()
    private val badWatchlistSymbolUntilMs = ConcurrentHashMap<String, Long>()
    private val badWatchlistSymbolBackoffMs = 5L * 60L * 1000L
    private val prevCloseTtlMs = 10L * 60L * 1000L
    private val prevCloseFailBackoffMs = 2L * 60L * 1000L

    private fun getCachedPrevD1Close(isLive: Boolean, instrument: String, nowMs: Long): Double? {
        val crypto = isCryptoSymbol(instrument)
        val host = hostFor(isLive)
        val nowSec = nowMs / 1000L
        val qKey = quoteCacheKey(crypto, host, instrument)
        val cached = prevDailyCloseCache[qKey]
        if (cached != null && nowMs - cached.third in 0..prevCloseTtlMs && cached.first.isFinite() && cached.first > 0.0) {
            if (!hasDailyBarRolled(crypto, cached.second, nowSec)) return cached.first
        }
        val d1Key = seriesKey(crypto, host, instrument, "D")
        synchronized(seriesCache) {
            val d1 = seriesCache[d1Key]
            val len = d1?.tuples?.length() ?: 0
            if (len >= 2 && d1 != null && d1.updatedAtMs > 0L && nowMs - d1.updatedAtMs in 0..prevCloseTtlMs) {
                val latestBarTime = d1.tuples.optJSONArray(len - 1)?.optLong(0, 0L) ?: 0L
                if (!hasDailyBarRolled(crypto, latestBarTime, nowSec)) {
                    val prevClose = d1.tuples.optJSONArray(len - 2)?.optDouble(4, Double.NaN) ?: Double.NaN
                    if (prevClose.isFinite() && prevClose > 0.0) return prevClose
                }
            }
        }
        return null
    }

    fun getCachedWatchlistQuote(isLive: Boolean, instrument: String): WatchlistQuote? {
        val crypto = isCryptoSymbol(instrument)
        val host = hostFor(isLive)
        val nowMs = System.currentTimeMillis()
        val cached = watchlistQuoteCache[quoteCacheKey(crypto, host, instrument)]
        if (cached != null && cached.price.isFinite() && cached.price > 0.0) {
            val prev = getCachedPrevD1Close(isLive, instrument, nowMs)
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
        val distinct = instruments.map { it.trim().uppercase(Locale.US) }.filter { it.isNotEmpty() }.distinct()
        if (distinct.isEmpty()) return@withContext emptyMap()
        val host = hostFor(isLive)
        val nowFilterMs = System.currentTimeMillis()
        val oandaSyms = distinct.filter { !isCryptoSymbol(it) && nowFilterMs >= (badWatchlistSymbolUntilMs[quoteCacheKey(false, host, it)] ?: 0L) }
        val cryptoSyms = distinct.filter { isCryptoSymbol(it) && nowFilterMs >= (badWatchlistSymbolUntilMs[quoteCacheKey(true, host, it)] ?: 0L) }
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
                        val encoded = URLEncoder.encode(bSyms.toString(), "UTF-8")
                        val req = Request.Builder()
                            .url("https://api.binance.com/api/v3/ticker/price?symbols=$encoded")
                            .build()
                        val livePrices = HashMap<String, Double>()
                        var batchBadRequest = false
                        executeWithRetry(req).use { resp ->
                            if (resp.code == 400) {
                                batchBadRequest = true
                            } else if (resp.isSuccessful) {
                                val arr = JSONArray(resp.body?.string() ?: return@async)
                                for (i in 0 until arr.length()) {
                                    val item = arr.optJSONObject(i) ?: continue
                                    val bSym = item.optString("symbol", "")
                                    val price = item.optString("price", "").toDoubleOrNull() ?: continue
                                    if (!price.isFinite() || price <= 0.0) continue
                                    bToOrig[bSym]?.forEach { orig -> livePrices[orig] = price }
                                }
                            } else return@async
                        }
                        if (batchBadRequest) {
                            // One invalid/delisted symbol poisons Binance's batch endpoint; query individually.
                            bToOrig.entries.map { (bSym, origList) ->
                                async(Dispatchers.IO) {
                                    try {
                                        val sReq = Request.Builder()
                                            .url("https://api.binance.com/api/v3/ticker/price?symbol=${URLEncoder.encode(bSym, "UTF-8")}")
                                            .build()
                                        executeWithRetry(sReq).use { resp ->
                                            if (resp.code == 400 || resp.code == 404) {
                                                val until = System.currentTimeMillis() + badWatchlistSymbolBackoffMs
                                                origList.forEach { orig -> badWatchlistSymbolUntilMs[quoteCacheKey(true, host, orig)] = until }
                                                return@use
                                            }
                                            if (!resp.isSuccessful) return@use
                                            val obj = JSONObject(resp.body?.string() ?: return@use)
                                            val price = obj.optString("price", "").toDoubleOrNull() ?: return@use
                                            if (price.isFinite() && price > 0.0) {
                                                origList.forEach { orig -> badWatchlistSymbolUntilMs.remove(quoteCacheKey(true, host, orig)) }
                                                synchronized(livePrices) {
                                                    origList.forEach { orig -> livePrices[orig] = price }
                                                }
                                            }
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                    }
                                }
                            }.awaitAll()
                        }
                        if (livePrices.isEmpty()) return@async

                        val pricesFetchedAtMs = System.currentTimeMillis()
                        val nowMs = pricesFetchedAtMs
                        // Fetch previous UTC 1d close (limit=2) once per symbol/TTL to match TradingView daily change.
                        val missingPrevByBSym = HashMap<String, MutableList<String>>()
                        for (sym in livePrices.keys) {
                            val qKey = quoteCacheKey(true, host, sym)
                            val failUntil = prevCloseFailUntilMs[qKey] ?: 0L
                            if (nowMs < failUntil) continue
                            if (getCachedPrevD1Close(isLive, sym, nowMs) == null) {
                                missingPrevByBSym.getOrPut(toBinanceSymbol(sym)) { mutableListOf() }.add(sym)
                            }
                        }
                        if (missingPrevByBSym.isNotEmpty()) {
                            missingPrevByBSym.entries.map { (bSym, origList) ->
                                async(Dispatchers.IO) {
                                    try {
                                        val dArr = fetchBinanceArray(bSym, "1d", 2)
                                        val doneMs = System.currentTimeMillis()
                                        var savedFresh = false
                                        if (dArr.length() >= 2) {
                                            val prevClose = dArr.optJSONArray(dArr.length() - 2)?.optDouble(4, Double.NaN) ?: Double.NaN
                                            val lastBarTime = dArr.optJSONArray(dArr.length() - 1)?.optLong(0, 0L) ?: 0L
                                            if (prevClose.isFinite() && prevClose > 0.0) {
                                                val stillRolled = hasDailyBarRolled(true, lastBarTime, doneMs / 1000L)
                                                origList.forEach { sym ->
                                                    val qKey = quoteCacheKey(true, host, sym)
                                                    prevDailyCloseCache[qKey] = Triple(prevClose, lastBarTime, doneMs)
                                                    if (stillRolled) {
                                                        prevCloseFailUntilMs[qKey] = doneMs + prevCloseFailBackoffMs
                                                    } else {
                                                        prevCloseFailUntilMs.remove(qKey)
                                                    }
                                                }
                                                savedFresh = !stillRolled
                                            }
                                        }
                                        if (!savedFresh) {
                                            origList.forEach { sym ->
                                                prevCloseFailUntilMs[quoteCacheKey(true, host, sym)] = doneMs + prevCloseFailBackoffMs
                                            }
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        val failMs = System.currentTimeMillis() + prevCloseFailBackoffMs
                                        origList.forEach { sym ->
                                            prevCloseFailUntilMs[quoteCacheKey(true, host, sym)] = failMs
                                        }
                                    }
                                }
                            }.awaitAll()
                        }

                        val doneMs = System.currentTimeMillis()
                        for ((sym, price) in livePrices) {
                            val prevClose = getCachedPrevD1Close(isLive, sym, doneMs)
                            val quote = buildPrevCloseQuote(price, prevClose, pricesFetchedAtMs)
                            out[sym] = quote
                            watchlistQuoteCache[quoteCacheKey(true, host, sym)] = quote
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                }
            } else null

            val oandaJob = if (oandaSyms.isNotEmpty() && token.isNotBlank()) {
                async(Dispatchers.IO) {
                    try {
                        val accountId = resolveAccountId(token, isLive)
                        val livePrices = HashMap<String, Double>()
                        fun parseOandaPrices(body: String) {
                            val root = JSONObject(body)
                            val prices = root.optJSONArray("prices") ?: JSONArray()
                            for (i in 0 until prices.length()) {
                                val item = prices.optJSONObject(i) ?: continue
                                val sym = item.optString("instrument", "").uppercase(Locale.US)
                                val bids = item.optJSONArray("bids")
                                val asks = item.optJSONArray("asks")
                                if (sym.isNotEmpty() && bids != null && asks != null && bids.length() > 0 && asks.length() > 0) {
                                    val bidObj = bids.optJSONObject(0) ?: continue
                                    val askObj = asks.optJSONObject(0) ?: continue
                                    val bid = bidObj.optString("price", "").toDoubleOrNull() ?: continue
                                    val ask = askObj.optString("price", "").toDoubleOrNull() ?: continue
                                    if (!bid.isFinite() || !ask.isFinite() || bid <= 0.0 || ask <= 0.0) continue
                                    val mid = (bid + ask) / 2.0
                                    if (mid.isFinite() && mid > 0.0) {
                                        synchronized(livePrices) { livePrices[sym] = mid }
                                    }
                                }
                            }
                        }
                        val joined = URLEncoder.encode(oandaSyms.joinToString(","), "UTF-8")
                        val req = Request.Builder()
                            .url("https://$host/v3/accounts/$accountId/pricing?instruments=$joined")
                            .header("Authorization", "Bearer $token")
                            .build()
                        var batchBadRequest = false
                        executeWithRetry(req).use { resp ->
                            if (resp.code == 401 || resp.code == 403) {
                                if (cachedAccount?.first == "$token|$isLive") cachedAccount = null
                                return@async
                            } else if (resp.code == 400) {
                                batchBadRequest = true
                            } else if (resp.isSuccessful) {
                                parseOandaPrices(resp.body?.string() ?: return@async)
                            } else return@async
                        }
                        if (batchBadRequest) {
                            // Fall back to per-symbol pricing when one symbol is invalid.
                            oandaSyms.map { sym ->
                                async(Dispatchers.IO) {
                                    try {
                                        val sReq = Request.Builder()
                                            .url("https://$host/v3/accounts/$accountId/pricing?instruments=${URLEncoder.encode(sym, "UTF-8")}")
                                            .header("Authorization", "Bearer $token")
                                            .build()
                                        executeWithRetry(sReq).use { resp ->
                                            if (resp.code == 401 || resp.code == 403) {
                                                if (cachedAccount?.first == "$token|$isLive") cachedAccount = null
                                                return@use
                                            }
                                            if (resp.code == 400 || resp.code == 404) {
                                                badWatchlistSymbolUntilMs[quoteCacheKey(false, host, sym)] = System.currentTimeMillis() + badWatchlistSymbolBackoffMs
                                                return@use
                                            }
                                            if (!resp.isSuccessful) return@use
                                            badWatchlistSymbolUntilMs.remove(quoteCacheKey(false, host, sym))
                                            parseOandaPrices(resp.body?.string() ?: return@use)
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                    }
                                }
                            }.awaitAll()
                        }
                        if (livePrices.isEmpty()) return@async

                        val pricesFetchedAtMs = System.currentTimeMillis()
                        val nowMs = pricesFetchedAtMs
                        // Fetch previous closed D1 bar (count=2) once per symbol/TTL to match TradingView daily change.
                        val missingPrev = livePrices.keys.filter { sym ->
                            val qKey = quoteCacheKey(false, host, sym)
                            nowMs >= (prevCloseFailUntilMs[qKey] ?: 0L) && getCachedPrevD1Close(isLive, sym, nowMs) == null
                        }
                        if (missingPrev.isNotEmpty()) {
                            missingPrev.map { sym ->
                                async(Dispatchers.IO) {
                                    val qKey = quoteCacheKey(false, host, sym)
                                    try {
                                        val dArr = fetchOandaArray(token, host, sym, "D", 2)
                                        val doneMs = System.currentTimeMillis()
                                        var savedFresh = false
                                        if (dArr.length() >= 2) {
                                            val prevClose = dArr.optJSONArray(dArr.length() - 2)?.optDouble(4, Double.NaN) ?: Double.NaN
                                            val lastBarTime = dArr.optJSONArray(dArr.length() - 1)?.optLong(0, 0L) ?: 0L
                                            if (prevClose.isFinite() && prevClose > 0.0) {
                                                val stillRolled = hasDailyBarRolled(false, lastBarTime, doneMs / 1000L)
                                                prevDailyCloseCache[qKey] = Triple(prevClose, lastBarTime, doneMs)
                                                if (stillRolled) {
                                                    prevCloseFailUntilMs[qKey] = doneMs + prevCloseFailBackoffMs
                                                } else {
                                                    prevCloseFailUntilMs.remove(qKey)
                                                }
                                                savedFresh = !stillRolled
                                            }
                                        }
                                        if (!savedFresh) prevCloseFailUntilMs[qKey] = doneMs + prevCloseFailBackoffMs
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        prevCloseFailUntilMs[qKey] = System.currentTimeMillis() + prevCloseFailBackoffMs
                                    }
                                }
                            }.awaitAll()
                        }

                        val doneMs = System.currentTimeMillis()
                        for ((sym, mid) in livePrices) {
                            val prevClose = getCachedPrevD1Close(isLive, sym, doneMs)
                            val quote = buildPrevCloseQuote(mid, prevClose, pricesFetchedAtMs)
                            out[sym] = quote
                            watchlistQuoteCache[quoteCacheKey(false, host, sym)] = quote
                        }
                    } catch (e: CancellationException) {
                        throw e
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
                f.isFile && (f.name.endsWith(".json.gz") || f.name.endsWith(".json") || f.name.endsWith(".tmp"))
            } ?: return
            val cutoff = nowMs - diskCacheMaxAgeMs
            val tmpCutoff = nowMs - 5L * 60L * 1000L
            val survivors = mutableListOf<File>()
            var totalBytes = 0L
            for (file in files) {
                if (file.name.endsWith(".tmp")) {
                    if (file.lastModified() < tmpCutoff) file.delete()
                } else if (file.lastModified() < cutoff) {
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
        val version = diskWriteSeq.incrementAndGet()
        diskWriteVersions[key] = version
        diskWriteScope.launch {
            try {
                val serialized = tuples.toString()
                synchronized(diskWriteLock) {
                    if (diskWriteVersions[key] != version) return@launch
                    val file = diskCacheFile(key)
                    val temp = File(diskCacheDir, "${file.name}.$version.tmp")
                    GZIPOutputStream(temp.outputStream().buffered()).bufferedWriter(Charsets.UTF_8).use {
                        it.write(serialized)
                    }
                    if (!temp.renameTo(file)) {
                        temp.delete()
                        return@launch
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
        cacheEpoch.incrementAndGet()
        synchronized(seriesCache) {
            seriesCache.values.forEach {
                it.updatedAtMs = 0L
                it.historyExhausted = false
            }
        }
    }

    fun invalidateSeries(isLive: Boolean, instrument: String, granularity: String) {
        val key = seriesKey(isCryptoSymbol(instrument), hostFor(isLive), instrument, granularity)
        synchronized(seriesCache) {
            seriesCache[key]?.let {
                it.updatedAtMs = 0L
                it.historyExhausted = false
            }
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
        vpSourceTf.uppercase(Locale.US).takeIf { secondsByTf.containsKey(it) } ?: granularity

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

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun executeCallCancellable(request: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = restClient.newCall(request)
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

    // Retry transient gateway/server/network failures without asking the user to reconnect.
    private suspend fun executeWithRetry(request: Request): Response {
        var lastError: IOException? = null
        val host = request.url.host
        for (attempt in 0..3) {
            val cooldownRem = (hostCooldownUntilMs[host] ?: 0L) - System.currentTimeMillis()
            if (cooldownRem > 0L) {
                if (attempt == 3 || cooldownRem > 20_000L) {
                    throw IOException("Rate limited on $host; backing off ${cooldownRem / 1000L}s")
                }
                delay(cooldownRem)
            }
            var delayMs = (500L * (1L shl attempt)) + ThreadLocalRandom.current().nextLong(0L, 250L)
            try {
                val response = executeCallCancellable(request)
                if (response.code == 418) {
                    val waitMs = parseRetryAfterMs(response.header("Retry-After"), 60_000L, 300_000L) ?: 120_000L
                    hostCooldownUntilMs[host] = System.currentTimeMillis() + waitMs
                    return response
                }
                val retryable = response.code == 429 || response.code == 500 ||
                    response.code == 502 || response.code == 503 || response.code == 504
                if (response.code == 429) {
                    val waitMs = parseRetryAfterMs(response.header("Retry-After"), 2_000L, 60_000L) ?: delayMs.coerceAtLeast(5_000L)
                    hostCooldownUntilMs[host] = System.currentTimeMillis() + waitMs
                    if (waitMs > 20_000L) return response
                    delayMs = waitMs
                }
                if (!retryable || attempt == 3) return response
                response.close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                lastError = e
                if (attempt == 3) throw e
            }
            delay(delayMs.coerceAtMost(20_000L))
        }
        throw lastError ?: IOException("Request failed after retries")
    }

    fun isCryptoSymbol(instrument: String): Boolean = MarketSymbolUtils.isCryptoSymbol(instrument)

    private fun toBinanceSymbol(instrument: String): String = MarketSymbolUtils.toBinanceSymbol(instrument)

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
        val encSymbol = URLEncoder.encode(symbol, "UTF-8")
        val params = StringBuilder("symbol=$encSymbol&interval=$interval&limit=${limit.coerceIn(1, 1000)}")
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
                val k = raw.optJSONArray(i) ?: continue
                val t = k.optLong(0, 0L) / 1000L
                val o = k.optString(1, "").toDoubleOrNull() ?: continue
                val h = k.optString(2, "").toDoubleOrNull() ?: continue
                val l = k.optString(3, "").toDoubleOrNull() ?: continue
                val c = k.optString(4, "").toDoubleOrNull() ?: continue
                val v = k.optString(5, "0").toDoubleOrNull() ?: 0.0
                if (t <= 0L || !isValidOhlc(o, h, l, c)) continue
                out.put(makeTuple(t, o, h, l, c, v))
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
        val toParam = if (to != null) "&to=" + URLEncoder.encode(to, "UTF-8") else ""
        val fromParam = if (from != null) "&from=" + URLEncoder.encode(from, "UTF-8") else ""
        val encInst = URLEncoder.encode(instrument, "UTF-8")
        val url = "https://$host/v3/instruments/$encInst/candles?granularity=$granularity&count=$count&price=M$toParam$fromParam"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .build()
        executeWithRetry(req).use { resp ->
            val body = resp.body?.string() ?: throw Exception("Empty OANDA response")
            if (resp.code == 401 || resp.code == 403) {
                val liveHost = host.contains("fxtrade")
                if (cachedAccount?.first == "$token|$liveHost") cachedAccount = null
            }
            if (!resp.isSuccessful) throw Exception("OANDA HTTP ${resp.code}:$body")
            val root = JSONObject(body)
            val candles = root.optJSONArray("candles") ?: return JSONArray()
            val out = JSONArray()
            for (i in 0 until candles.length()) {
                val c = candles.optJSONObject(i) ?: continue
                val mid = c.optJSONObject("mid") ?: continue
                val timeStr = c.optString("time", "")
                if (timeStr.isEmpty()) continue
                val epochSec = try { Instant.parse(timeStr).epochSecond } catch (_: Exception) { continue }
                val o = mid.optString("o", "").toDoubleOrNull() ?: continue
                val h = mid.optString("h", "").toDoubleOrNull() ?: continue
                val l = mid.optString("l", "").toDoubleOrNull() ?: continue
                val cl = mid.optString("c", "").toDoubleOrNull() ?: continue
                if (epochSec <= 0L || !isValidOhlc(o, h, l, cl)) continue
                out.put(makeTuple(epochSec, o, h, l, cl, c.optLong("volume", 0L).toDouble()))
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
            val nextCursor = Instant.ofEpochSecond((oldest - 1L).coerceAtLeast(0L)).toString()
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
        var cursorSec = minOf(lastTimeSec, nowSec - 1L).coerceAtLeast(0L)
        while (true) {
            val cursor = Instant.ofEpochSecond(cursorSec).toString()
            val page = fetchOandaArray(token, host, instrument, granularity, 5000, from = cursor)
            if (page.length() == 0) break
            var newest = 0L
            for (i in 0 until page.length()) {
                val tuple = page.getJSONArray(i)
                val time = tuple.getLong(0)
                merged[time] = tuple
                newest = maxOf(newest, time)
            }
            val liveNowSec = Instant.now().epochSecond
            if (page.length() < 5000 || newest <= cursorSec || newest + 1L >= liveNowSec) break
            val nextSec = minOf(newest + 1L, liveNowSec - 1L)
            if (nextSec <= cursorSec) break
            cursorSec = nextSec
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
        val mutex = keyMutexes.getOrPut(key) { Mutex() }
        return mutex.withLock {
            val startEpoch = cacheEpoch.get()
            val cached = getOrReadSeries(key)
            val now = System.currentTimeMillis()
            val cachedLen = cached?.tuples?.length() ?: 0
            val hasEnoughBars = cached != null && (cachedLen >= count || cached.historyExhausted)

            if (!forceRefresh && respectTtl && hasEnoughBars && cached != null && cached.updatedAtMs > 0L) {
                val ageMs = now - cached.updatedAtMs
                if (ageMs in 0..seriesTtlMs(granularity)) {
                    return@withLock Pair(cached, false)
                }
            }

            val tfSec = (secondsByTf[granularity] ?: 300).toLong().coerceAtLeast(1L)
            val gapBars = if (cached != null && cached.lastTime > 0L) {
                ((now / 1000L) - cached.lastTime).coerceAtLeast(0L) / tfSec
            } else Long.MAX_VALUE
            val weekendCushionBars = if (!crypto) (3L * 86400L) / tfSec else 0L
            val maxDeltaGap = maxOf(cachedLen.toLong(), count.toLong()) + weekendCushionBars

            val freshTuples: JSONArray
            val changed: Boolean
            var exhausted = cached?.historyExhausted == true
            if (cached != null && hasEnoughBars && cached.lastTime > 0L && gapBars <= maxDeltaGap) {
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
                val minExpectedFull = (count - maxOf(2, count / 100)).coerceAtLeast(1)
                exhausted = downloaded.length() in 1 until minExpectedFull
                freshTuples = mergeTuples(cached?.tuples, downloaded, maxOf(count, downloaded.length()))
                changed = cached == null || !sameTupleHistory(cached.tuples, freshTuples)
                if (changed) scheduleDiskWrite(key, freshTuples)
            }

            val stampMs = if (cacheEpoch.get() == startEpoch) System.currentTimeMillis() else 0L
            val updated = putCachedSeries(key, freshTuples, stampMs, exhausted && cacheEpoch.get() == startEpoch)
            Pair(updated, changed)
        }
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

            val (mainPair, vpPair) = coroutineScope {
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
                val vpFetchCount = if (selectedVpTf in mtfSlots) maxOf(vpCount, 500) else vpCount
                val vpDeferred = if (needSeparateVp) {
                    async(Dispatchers.IO) {
                        val result = try {
                            loadSeries(
                                crypto, token, host, instrument, selectedVpTf, vpFetchCount,
                                forceRefresh = forceRefresh,
                                respectTtl = !forceRefresh
                            )
                        } catch (e: CancellationException) {
                            throw e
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
            val vpEntry = vpPair?.first
            val anyChanged = mainPair.second || (vpPair?.second == true)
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
                    barCount = mainSlice.length(),
                    changed = anyChanged
                )
            )
        } catch (e: CancellationException) {
            throw e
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
                        try {
                            val pair = loadSeries(
                                crypto, token, host, instrument, tf, 500,
                                forceRefresh = forceRefresh,
                                respectTtl = !forceRefresh
                            )
                            Triple(tf, pair.first, pair.second)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    }
                }.awaitAll().filterNotNull()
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
        } catch (e: CancellationException) {
            throw e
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
            val entry = loadSeries(crypto, token, host, instrument, selectedVpTf, vpCount, forceRefresh = false, respectTtl = true).first
            val slice = tailSliceTuples(entry.tuples, vpCount)
            Result.success(VpPatchPayload(slice.toString(), selectedVpTf))
        } catch (e: CancellationException) {
            throw e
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
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Prefetch is strictly opportunistic and never surfaces errors.
        }
    }

    private suspend fun resolveAccountId(token: String, isLive: Boolean): String {
        if (token.isBlank()) throw Exception("OANDA API token required")
        val acctKey = "$token|$isLive"
        val known = cachedAccount
        if (known != null && known.first == acctKey) return known.second
        return accountMutex.withLock {
            val rechecked = cachedAccount
            if (rechecked != null && rechecked.first == acctKey) return@withLock rechecked.second
            val host = hostFor(isLive)
            val req = Request.Builder()
                .url("https://$host/v3/accounts")
                .header("Authorization", "Bearer $token")
                .build()
            executeWithRetry(req).use { resp ->
                val body = resp.body?.string() ?: throw Exception("Empty accounts response")
                if (resp.code == 401 || resp.code == 403) {
                    if (cachedAccount?.first == acctKey) cachedAccount = null
                }
                if (!resp.isSuccessful) throw Exception("Accounts HTTP ${resp.code}:$body")
                val root = JSONObject(body)
                val accounts = root.optJSONArray("accounts") ?: JSONArray()
                if (accounts.length() > 0) {
                    val id = accounts.optJSONObject(0)?.optString("id", "")?.trim() ?: ""
                    if (id.isNotEmpty()) {
                        cachedAccount = Pair(acctKey, id)
                        return@withLock id
                    }
                }
                throw Exception("No accounts found for this token")
            }
        }
    }

    suspend fun streamPrices(
        token: String,
        isLive: Boolean,
        instrument: String,
        onStatus: (Boolean) -> Unit,
        onAuthError: ((Int) -> Unit)? = null,
        onTick: (price: Double, epochSec: Long, volumeDelta: Double, spread: Double) -> Unit
    ): Long = withContext(Dispatchers.IO) {
        if (isCryptoSymbol(instrument)) {
            streamBinanceWs(toBinanceSymbol(instrument), onStatus, onTick)
        } else {
            streamOandaHttp(token, isLive, instrument, onStatus, onAuthError, onTick)
        }
    }

    private suspend fun streamBinanceWs(
        symbol: String,
        onStatus: (Boolean) -> Unit,
        onTick: (price: Double, epochSec: Long, volumeDelta: Double, spread: Double) -> Unit
    ): Long {
        var openedAtMs = 0L
        var receivedTick = false
        suspendCancellableCoroutine<Unit> { cont ->
            val lower = symbol.lowercase(Locale.US)
            val req = Request.Builder()
                .url("wss://stream.binance.com:9443/ws/$lower@aggTrade")
                .build()
            val ws = streamClient.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    openedAtMs = System.currentTimeMillis()
                    if (cont.isActive) onStatus(true)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (!cont.isActive) return
                    try {
                        val json = JSONObject(text)
                        val price = json.optString("p", "").toDoubleOrNull() ?: return
                        val qty = json.optString("q", "").toDoubleOrNull() ?: return
                        val epochSec = json.optLong("T", 0L) / 1000L
                        if (!price.isFinite() || price <= 0.0 || epochSec <= 0L || !qty.isFinite() || qty < 0.0) return
                        receivedTick = true
                        onTick(price, epochSec, qty, -1.0)
                    } catch (_: Exception) {
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (cont.isActive) {
                        onStatus(false)
                        cont.resume(Unit)
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (cont.isActive) {
                        onStatus(false)
                        cont.resume(Unit)
                    }
                }
            })
            cont.invokeOnCancellation {
                ws.cancel()
            }
        }
        val stayedHealthy = openedAtMs > 0L && (receivedTick || (System.currentTimeMillis() - openedAtMs) >= 15_000L)
        return if (stayedHealthy) {
            binanceWsFailCount.set(0)
            3_000L
        } else {
            val fails = binanceWsFailCount.incrementAndGet().coerceAtMost(5)
            (3_000L shl (fails - 1)).coerceAtMost(30_000L)
        }
    }

    private suspend fun streamOandaHttp(
        token: String,
        isLive: Boolean,
        instrument: String,
        onStatus: (Boolean) -> Unit,
        onAuthError: ((Int) -> Unit)?,
        onTick: (price: Double, epochSec: Long, volumeDelta: Double, spread: Double) -> Unit
    ): Long {
        if (token.isBlank()) {
            onStatus(false)
            return 30_000L
        }
        val accountId = try {
            resolveAccountId(token, isLive)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onStatus(false)
            val msg = e.message ?: ""
            if (msg.contains("HTTP 401")) onAuthError?.invoke(401)
            else if (msg.contains("HTTP 403")) onAuthError?.invoke(403)
            return if (msg.contains("HTTP 401") || msg.contains("HTTP 403") || msg.contains("HTTP 400")) 30_000L else 5_000L
        }

        val host = if (isLive) "stream-fxtrade.oanda.com" else "stream-fxpractice.oanda.com"
        val encInst = URLEncoder.encode(instrument, "UTF-8")
        val url = "https://$host/v3/accounts/$accountId/pricing/stream?instruments=$encInst"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .build()
        val call = oandaStreamClient.newCall(req)
        val handle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        var suggestedDelay = 3_000L
        var cancelled = false
        var openedAtMs = 0L
        var receivedTick = false
        try {
            call.execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) {
                    if (cachedAccount?.first == "$token|$isLive") cachedAccount = null
                    onStatus(false)
                    onAuthError?.invoke(resp.code)
                    suggestedDelay = 30_000L
                    return suggestedDelay
                }
                if (resp.code == 400) {
                    suggestedDelay = 30_000L
                    return suggestedDelay
                }
                if (resp.code == 429) {
                    suggestedDelay = parseRetryAfterMs(resp.header("Retry-After"), 10_000L, 60_000L) ?: 20_000L
                    hostCooldownUntilMs[host] = System.currentTimeMillis() + suggestedDelay
                    return suggestedDelay
                }
                if (!resp.isSuccessful) {
                    val fails = oandaStreamFailCount.incrementAndGet().coerceAtMost(5)
                    suggestedDelay = (3_000L shl (fails - 1)).coerceAtMost(60_000L)
                    return suggestedDelay
                }
                openedAtMs = System.currentTimeMillis()
                if (currentCoroutineContext().isActive) onStatus(true)
                val source = resp.body?.source() ?: return suggestedDelay
                while (currentCoroutineContext().isActive && !source.exhausted()) {
                    val line = source.readUtf8Line() ?: break
                    if (line.isBlank()) continue
                    try {
                        val json = JSONObject(line)
                        if (json.optString("type") == "PRICE") {
                            val bids = json.optJSONArray("bids")
                            val asks = json.optJSONArray("asks")
                            if (bids != null && asks != null && bids.length() > 0 && asks.length() > 0) {
                                val bidObj = bids.optJSONObject(0) ?: continue
                                val askObj = asks.optJSONObject(0) ?: continue
                                val bid = bidObj.optString("price", "").toDoubleOrNull() ?: continue
                                val ask = askObj.optString("price", "").toDoubleOrNull() ?: continue
                                if (!bid.isFinite() || !ask.isFinite() || bid <= 0.0 || ask <= 0.0 || bid > ask) continue
                                val mid = (bid + ask) / 2.0
                                val spread = (ask - bid).coerceAtLeast(0.0)
                                val timeStr = json.optString("time", "")
                                if (timeStr.isEmpty()) continue
                                val epochSec = Instant.parse(timeStr).epochSecond
                                if (mid.isFinite() && mid > 0.0 && epochSec > 0L) {
                                    receivedTick = true
                                    onTick(mid, epochSec, 1.0, spread)
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        } catch (e: Exception) {
            if (!currentCoroutineContext().isActive) {
                cancelled = true
                throw CancellationException("OANDA stream cancelled").apply { initCause(e) }
            }
            val fails = oandaStreamFailCount.incrementAndGet().coerceAtMost(5)
            suggestedDelay = (3_000L shl (fails - 1)).coerceAtMost(60_000L)
        } finally {
            handle?.dispose()
            if (!cancelled && currentCoroutineContext().isActive) {
                onStatus(false)
            }
        }
        val stayedHealthy = openedAtMs > 0L && (receivedTick || (System.currentTimeMillis() - openedAtMs) >= 15_000L)
        if (stayedHealthy) {
            oandaStreamFailCount.set(0)
        } else if (suggestedDelay < 5_000L) {
            val fails = oandaStreamFailCount.incrementAndGet().coerceAtMost(5)
            suggestedDelay = (3_000L shl (fails - 1)).coerceAtMost(60_000L)
        }
        return suggestedDelay
    }
}
