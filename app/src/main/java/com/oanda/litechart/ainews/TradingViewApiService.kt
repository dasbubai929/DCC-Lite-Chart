package com.oanda.litechart.ainews

import com.oanda.litechart.ainews.AiNetworkHelper.awaitExecute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Provider: TradingView via APIHub (`https://proxy.apihub.io/tradingview`).
 *
 * Strictly integrates ONLY the approved TradingView endpoints:
 * - GET /v1/symbol/news
 * - GET /v1/symbol/ideas
 * - GET /v1/idea/details (on-demand when full idea text is requested)
 *
 * Every outbound call passes through QuotaManager.reserveTradingViewCall() first.
 * Zero paid fallbacks, zero x402 handling, zero automatic retries.
 */
class TradingViewApiService(
    private val keyStore: SecureKeyStore,
    private val quotaManager: QuotaManager,
    private val httpClient: OkHttpClient = AiNetworkHelper.apiHubClient
) {
    suspend fun fetchSymbolNews(
        tvSymbol: String,
        dccSymbol: String?,
        language: String = "en",
        page: Int = 1,
        pageSize: Int = 20
    ): AiNewsResult<Pair<List<NewsStory>, Int?>> = withContext(Dispatchers.IO) {
        val cleanTv = tvSymbol.trim().uppercase()
        if (!TradingViewSymbolMapper.isValidTradingViewSymbol(cleanTv)) {
            return@withContext AiNewsResult.Failure(
                ProviderErrorKind.PARSE_ERROR,
                "Unsupported TradingView symbol format."
            )
        }
        val url = (BASE_URL + SYMBOL_NEWS_PATH).toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("symbol", cleanTv)
            ?.addQueryParameter("language", language.ifBlank { "en" })
            ?.addQueryParameter("page", page.coerceAtLeast(1).toString())
            ?.addQueryParameter("page_size", pageSize.coerceIn(1, 100).toString())
            ?.build()
            ?: return@withContext AiNewsResult.Failure(ProviderErrorKind.UNKNOWN, "Invalid TradingView URL.")

        when (val raw = executeGet(url.toString())) {
            is AiNewsResult.Failure -> raw
            is AiNewsResult.Success -> {
                val trimmed = raw.data.trim()
                if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
                    AiNewsResult.Failure(ProviderErrorKind.PARSE_ERROR, "TradingView returned an unexpected news format.")
                } else {
                    val apiErr = MarketTextUtils.extractApiError(trimmed)
                    if (apiErr != null) AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, "TradingView error: $apiErr")
                    else AiNewsResult.Success(TradingViewParser.parseSymbolNews(trimmed, cleanTv, dccSymbol))
                }
            }
        }
    }

    suspend fun fetchSymbolIdeas(
        tvSymbol: String,
        dccSymbol: String?,
        sort: String = "recent",
        type: String = "all",
        page: Int = 1
    ): AiNewsResult<Pair<List<TradingViewIdea>, Int?>> = withContext(Dispatchers.IO) {
        val cleanTv = tvSymbol.trim().uppercase()
        if (!TradingViewSymbolMapper.isValidTradingViewSymbol(cleanTv)) {
            return@withContext AiNewsResult.Failure(
                ProviderErrorKind.PARSE_ERROR,
                "Unsupported TradingView symbol format."
            )
        }
        val safeType = if (type in setOf("all", "video", "education")) type else "all"
        val url = (BASE_URL + SYMBOL_IDEAS_PATH).toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("symbol", cleanTv)
            ?.addQueryParameter("sort", sort.ifBlank { "recent" })
            ?.addQueryParameter("type", safeType)
            ?.addQueryParameter("page", page.coerceIn(1, 50).toString())
            ?.build()
            ?: return@withContext AiNewsResult.Failure(ProviderErrorKind.UNKNOWN, "Invalid TradingView URL.")

        when (val raw = executeGet(url.toString())) {
            is AiNewsResult.Failure -> raw
            is AiNewsResult.Success -> {
                val trimmed = raw.data.trim()
                if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
                    AiNewsResult.Failure(ProviderErrorKind.PARSE_ERROR, "TradingView returned an unexpected ideas format.")
                } else {
                    val apiErr = MarketTextUtils.extractApiError(trimmed)
                    if (apiErr != null) AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, "TradingView error: $apiErr")
                    else AiNewsResult.Success(TradingViewParser.parseSymbolIdeas(trimmed, cleanTv, dccSymbol))
                }
            }
        }
    }

    suspend fun fetchIdeaDetails(
        ideaId: String,
        fallbackTvSymbol: String,
        fallbackDccSymbol: String?
    ): AiNewsResult<TradingViewIdea> = withContext(Dispatchers.IO) {
        val cleanId = ideaId.trim()
        if (cleanId.isEmpty() || cleanId.startsWith("tv_i_")) {
            return@withContext AiNewsResult.Failure(
                ProviderErrorKind.PARSE_ERROR,
                "This idea does not have a valid TradingView idea ID. Open the original link instead."
            )
        }
        val url = (BASE_URL + IDEA_DETAILS_PATH).toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("idea_id", cleanId)
            ?.build()
            ?: return@withContext AiNewsResult.Failure(ProviderErrorKind.UNKNOWN, "Invalid TradingView URL.")

        when (val raw = executeGet(url.toString())) {
            is AiNewsResult.Failure -> raw
            is AiNewsResult.Success -> {
                val trimmed = raw.data.trim()
                val apiErr = MarketTextUtils.extractApiError(trimmed)
                if (apiErr != null) return@withContext AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, "TradingView error: $apiErr")
                val parsed = TradingViewParser.parseIdeaDetails(trimmed, fallbackTvSymbol, fallbackDccSymbol)
                if (parsed != null) AiNewsResult.Success(parsed)
                else AiNewsResult.Failure(ProviderErrorKind.PARSE_ERROR, "TradingView idea details response could not be parsed.")
            }
        }
    }

    private suspend fun executeGet(url: String): AiNewsResult<String> {
        if (!url.startsWith("$BASE_URL/")) {
            return AiNewsResult.Failure(
                ProviderErrorKind.BLOCKED_POLICY,
                "Blocked unexpected host outside APIHub TradingView."
            )
        }
        val apiKey = keyStore.getKey(ProviderKeyType.APIHUB_TRADINGVIEW)
            ?: return AiNewsResult.Failure(
                ProviderErrorKind.MISSING_KEY,
                "TradingView API key is not configured. Add it in AI Settings."
            )

        when (val reservation = quotaManager.reserveTradingViewCall()) {
            is QuotaReservation.Denied -> {
                return AiNewsResult.Failure(reservation.kind, reservation.message, retryAfterMs = reservation.retryAfterMs)
            }
            QuotaReservation.Allowed -> {}
        }

        val req = Request.Builder()
            .url(url)
            .get()
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Accept", "application/json")
            .build()

        return try {
            httpClient.awaitExecute(req).use { resp ->
                val code = resp.code
                val body = resp.body?.string().orEmpty()
                when {
                    code in 200..299 -> {
                        quotaManager.recordTradingViewSuccess()
                        AiNewsResult.Success(body)
                    }
                    code == 401 -> {
                        val msg = "TradingView authentication failed (HTTP 401). Check your API key."
                        quotaManager.recordTradingViewError(ProviderErrorKind.INVALID_KEY, msg)
                        AiNewsResult.Failure(ProviderErrorKind.INVALID_KEY, msg, httpCode = 401)
                    }
                    code == 402 -> {
                        val msg = "TradingView returned HTTP 402 (payment required). Hard stop active — no paid requests."
                        quotaManager.recordTradingViewError(ProviderErrorKind.PAYMENT_REQUIRED_402, msg)
                        AiNewsResult.Failure(ProviderErrorKind.PAYMENT_REQUIRED_402, msg, httpCode = 402)
                    }
                    code == 403 -> {
                        val lower = body.lowercase()
                        val isQuota = lower.contains("quota") || lower.contains("limit") || lower.contains("credit")
                        val kind = if (isQuota) ProviderErrorKind.QUOTA_EXHAUSTED else ProviderErrorKind.ENDPOINT_UNAVAILABLE
                        val msg = if (isQuota) {
                            "TradingView quota exhausted (HTTP 403)."
                        } else {
                            "Access denied for TradingView endpoint (HTTP 403)."
                        }
                        quotaManager.recordTradingViewError(kind, msg)
                        AiNewsResult.Failure(kind, msg, httpCode = 403)
                    }
                    code == 404 || code == 405 || code == 501 -> {
                        val msg = "TradingView endpoint unavailable (HTTP $code)."
                        quotaManager.recordTradingViewError(ProviderErrorKind.ENDPOINT_UNAVAILABLE, msg)
                        AiNewsResult.Failure(ProviderErrorKind.ENDPOINT_UNAVAILABLE, msg, httpCode = code)
                    }
                    code == 429 -> {
                        val retryMs = MarketTextUtils.parseRetryAfterMs(resp.header("Retry-After"))
                        val msg = "TradingView rate limit reached (HTTP 429). Cooldown started — no automatic retry."
                        quotaManager.recordTradingViewError(ProviderErrorKind.RATE_LIMITED_429, msg, retryMs)
                        AiNewsResult.Failure(ProviderErrorKind.RATE_LIMITED_429, msg, httpCode = 429, retryAfterMs = retryMs)
                    }
                    code == 400 -> {
                        val detail = MarketTextUtils.extractSafeErrorDetail(body)
                        val msg = if (detail != null) "TradingView rejected request (HTTP 400): $detail"
                        else "TradingView rejected request (HTTP 400)."
                        quotaManager.recordTradingViewError(ProviderErrorKind.PARSE_ERROR, msg)
                        AiNewsResult.Failure(ProviderErrorKind.PARSE_ERROR, msg, httpCode = 400)
                    }
                    else -> {
                        val detail = MarketTextUtils.extractSafeErrorDetail(body)
                        val msg = if (detail != null) "TradingView request failed (HTTP $code): $detail"
                        else "TradingView request failed (HTTP $code)."
                        quotaManager.recordTradingViewError(ProviderErrorKind.NETWORK_ERROR, msg)
                        AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, msg, httpCode = code)
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (e is UnknownHostException || e is java.net.ConnectException) {
                quotaManager.refundTradingViewCallOffline()
            }
            val reason = when (e) {
                is SocketTimeoutException -> "Timed out contacting TradingView API"
                is UnknownHostException -> "No internet or DNS error contacting TradingView (quota refunded)"
                is java.net.ConnectException -> "Could not connect to TradingView (quota refunded)"
                is SSLException -> "TLS/SSL error contacting TradingView (${e.javaClass.simpleName})"
                else -> "Network error contacting TradingView (${e.javaClass.simpleName})"
            }
            val msg = "$reason. Cached data preserved."
            quotaManager.recordTradingViewError(ProviderErrorKind.NETWORK_ERROR, msg)
            AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, msg)
        }
    }

    companion object {
        const val BASE_URL = "https://proxy.apihub.io/tradingview"
        const val SYMBOL_NEWS_PATH = "/v1/symbol/news"
        const val SYMBOL_IDEAS_PATH = "/v1/symbol/ideas"
        const val IDEA_DETAILS_PATH = "/v1/idea/details"
    }
}
