package com.oanda.litechart

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.coroutines.resumeWithException

/**
 * Shared pure-Kotlin network, retry-after, quote, and symbol/alert validation helpers
 * reused across OandaClient, PriceAlertService, and MainActivity.
 */
internal object NetworkUtils {
    private val OANDA_SYMBOL_REGEX = Regex("^[A-Z0-9]{2,10}_[A-Z0-9]{2,10}$")
    private val BINANCE_SYMBOL_REGEX = Regex("^[A-Z0-9]{2,12}(USDT|USDC)$")

    fun parseRetryAfterMs(header: String?, minMs: Long, maxMs: Long): Long? {
        val raw = header?.trim() ?: return null
        if (raw.isEmpty()) return null
        val sec = raw.toLongOrNull()
        if (sec != null && sec > 0L) return (sec * 1000L).coerceIn(minMs, maxMs)
        return try {
            val dt = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME)
            val diff = dt.toInstant().toEpochMilli() - System.currentTimeMillis()
            if (diff > 0L) diff.coerceIn(minMs, maxMs) else null
        } catch (_: Exception) {
            null
        }
    }

    fun isValidOandaBidAsk(bid: Double, ask: Double, tradeable: Boolean): Boolean {
        return tradeable && bid.isFinite() && ask.isFinite() && bid > 0.0 && ask > 0.0 && bid <= ask
    }

    fun validateSymbolFormat(raw: String): String? {
        val sym = raw.trim().uppercase(Locale.US)
        if (sym.isEmpty()) return "Enter a symbol"
        if (sym.contains("_")) {
            return if (OANDA_SYMBOL_REGEX.matches(sym)) null
            else "OANDA format is BASE_QUOTE (letters/digits only), e.g. EUR_USD"
        }
        return if (BINANCE_SYMBOL_REGEX.matches(sym)) null
        else "Use OANDA format (EUR_USD) or Binance format (SOLUSDT)"
    }

    fun sanitizeAlertId(rawId: Long, fallbackId: Long, seenIds: MutableSet<Long>): Long {
        var candidate = if (rawId > 0L && rawId != Long.MIN_VALUE) rawId else fallbackId.coerceAtLeast(1L)
        while (!seenIds.add(candidate)) {
            candidate = if (candidate == Long.MAX_VALUE) 1L else candidate + 1L
        }
        return candidate
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    suspend fun OkHttpClient.executeCancellable(request: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isCancelled) {
                        response.close()
                        return
                    }
                    cont.resume(response) { response.close() }
                }
            })
        }
}
