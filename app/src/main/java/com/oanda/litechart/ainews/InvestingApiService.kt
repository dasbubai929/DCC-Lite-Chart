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
import java.time.LocalDate
import javax.net.ssl.SSLException

/**
 * Provider: Investing.com via APIHub (`https://proxy.apihub.io/investing`).
 *
 * Uses ONLY the approved Investing.com endpoints:
 * - GET /v1/calendar/economic
 * - GET /v1/calendar/economic-event
 * - GET /v1/calendar/economic-event-history
 * - GET /v1/news/latest
 * - GET /v1/news/article
 * - GET /v1/news/analysis
 * - GET /v1/news/analysis-article
 *
 * Every outbound call passes through QuotaManager.reserveInvestingCall() first.
 * Zero paid fallbacks, zero x402 handling, zero automatic retries.
 */
class InvestingApiService(
    private val keyStore: SecureKeyStore,
    private val quotaManager: QuotaManager,
    private val httpClient: OkHttpClient = AiNetworkHelper.apiHubClient
) {
    suspend fun fetchEconomicCalendar(
        dateFrom: String,
        dateTo: String = dateFrom,
        countryIds: String? = null,
        importance: String? = null,
        limit: Int = 200,
        cursor: String? = null,
        edition: String = DEFAULT_EDITION
    ): AiNewsResult<Pair<List<CalendarEvent>, String?>> = withContext(Dispatchers.IO) {
        val safeFrom = dateFrom.trim()
        val safeTo = clampDateTo31Days(safeFrom, dateTo.trim())
        val builder = (BASE_URL + CALENDAR_ECONOMIC_PATH).toHttpUrlOrNull()?.newBuilder()
            ?: return@withContext AiNewsResult.Failure(ProviderErrorKind.UNKNOWN, "Invalid Investing.com URL.")
        builder.addQueryParameter("date_from", safeFrom)
        builder.addQueryParameter("date_to", safeTo)
        builder.addQueryParameter("limit", limit.coerceIn(1, 500).toString())
        builder.addQueryParameter("edition", edition.ifBlank { DEFAULT_EDITION })
        if (!countryIds.isNullOrBlank()) builder.addQueryParameter("country_ids", countryIds.trim())
        if (!importance.isNullOrBlank()) builder.addQueryParameter("importance", importance.trim())
        if (!cursor.isNullOrBlank()) builder.addQueryParameter("cursor", cursor.trim())

        when (val raw = executeGet(builder.build().toString())) {
            is AiNewsResult.Failure -> raw
            is AiNewsResult.Success -> {
                val trimmed = raw.data.trim()
                if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
                    AiNewsResult.Failure(ProviderErrorKind.PARSE_ERROR, "Investing.com returned an unexpected calendar format.")
                } else {
                    val apiErr = MarketTextUtils.extractApiError(trimmed)
                    if (apiErr != null) {
                        AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, "Investing.com error: $apiErr")
                    } else {
                        AiNewsResult.Success(InvestingParser.parseCalendarPage(trimmed, cacheDate = safeFrom))
                    }
                }
            }
        }
    }

    suspend fun fetchEconomicEventDetail(
        eventId: String,
        edition: String = DEFAULT_EDITION
    ): AiNewsResult<CalendarEventDetail> = withContext(Dispatchers.IO) {
        val safeId = InvestingParser.extractNumericEventId(eventId)
            ?: return@withContext AiNewsResult.Failure(
                ProviderErrorKind.PARSE_ERROR,
                "This calendar event does not include a valid Investing.com indicator ID."
            )
        val url = (BASE_URL + CALENDAR_EVENT_PATH).toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("event_id", safeId)
            ?.addQueryParameter("edition", edition.ifBlank { DEFAULT_EDITION })
            ?.build()
            ?: return@withContext AiNewsResult.Failure(ProviderErrorKind.UNKNOWN, "Invalid Investing.com URL.")

        when (val raw = executeGet(url.toString())) {
            is AiNewsResult.Failure -> raw
            is AiNewsResult.Success -> {
                val trimmed = raw.data.trim()
                val apiErr = MarketTextUtils.extractApiError(trimmed)
                if (apiErr != null) return@withContext AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, "Investing.com error: $apiErr")
                val parsed = InvestingParser.parseEventDetail(trimmed)
                if (parsed != null) AiNewsResult.Success(parsed)
                else AiNewsResult.Failure(ProviderErrorKind.PARSE_ERROR, "Investing.com event detail format could not be parsed.")
            }
        }
    }

    suspend fun fetchEconomicEventHistory(
        eventId: String,
        limit: Int = 20,
        cursor: String? = null,
        edition: String = DEFAULT_EDITION
    ): AiNewsResult<CalendarEventHistoryPage> = withContext(Dispatchers.IO) {
        val safeId = InvestingParser.extractNumericEventId(eventId)
            ?: return@withContext AiNewsResult.Failure(
                ProviderErrorKind.PARSE_ERROR,
                "This calendar event does not include a valid Investing.com indicator ID."
            )
        val builder = (BASE_URL + CALENDAR_EVENT_HISTORY_PATH).toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("event_id", safeId)
            ?.addQueryParameter("limit", limit.coerceIn(1, 100).toString())
            ?.addQueryParameter("edition", edition.ifBlank { DEFAULT_EDITION })
            ?: return@withContext AiNewsResult.Failure(ProviderErrorKind.UNKNOWN, "Invalid Investing.com URL.")
        if (!cursor.isNullOrBlank()) builder.addQueryParameter("cursor", cursor.trim())

        when (val raw = executeGet(builder.build().toString())) {
            is AiNewsResult.Failure -> raw
            is AiNewsResult.Success -> {
                val trimmed = raw.data.trim()
                val apiErr = MarketTextUtils.extractApiError(trimmed)
                if (apiErr != null) return@withContext AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, "Investing.com error: $apiErr")
                AiNewsResult.Success(InvestingParser.parseEventHistory(trimmed, safeId))
            }
        }
    }

    suspend fun fetchLatestNews(
        categoryId: Int = DEFAULT_NEWS_CATEGORY_ID,
        page: Int = 1,
        edition: String = DEFAULT_EDITION
    ): AiNewsResult<Pair<List<NewsStory>, Int?>> = withContext(Dispatchers.IO) {
        val url = (BASE_URL + NEWS_LATEST_PATH).toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("category_id", categoryId.toString())
            ?.addQueryParameter("page", page.coerceIn(1, 100).toString())
            ?.addQueryParameter("edition", edition.ifBlank { DEFAULT_EDITION })
            ?.build()
            ?: return@withContext AiNewsResult.Failure(ProviderErrorKind.UNKNOWN, "Invalid Investing.com URL.")

        when (val raw = executeGet(url.toString())) {
            is AiNewsResult.Failure -> raw
            is AiNewsResult.Success -> {
                val trimmed = raw.data.trim()
                if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
                    AiNewsResult.Failure(ProviderErrorKind.PARSE_ERROR, "Investing.com returned an unexpected news format.")
                } else {
                    val apiErr = MarketTextUtils.extractApiError(trimmed)
                    if (apiErr != null) AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, "Investing.com error: $apiErr")
                    else AiNewsResult.Success(InvestingParser.parseLatestNews(trimmed))
                }
            }
        }
    }

    suspend fun fetchNewsArticle(
        newsId: String,
        edition: String = DEFAULT_EDITION
    ): AiNewsResult<NewsStory> = withContext(Dispatchers.IO) {
        val remoteId = InvestingParser.extractRemoteId(newsId)
            ?: return@withContext AiNewsResult.Failure(
                ProviderErrorKind.PARSE_ERROR,
                "This story does not have a valid Investing.com article ID. Refresh first or open Source."
            )
        val url = (BASE_URL + NEWS_ARTICLE_PATH).toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("news_id", remoteId)
            ?.addQueryParameter("edition", edition.ifBlank { DEFAULT_EDITION })
            ?.build()
            ?: return@withContext AiNewsResult.Failure(ProviderErrorKind.UNKNOWN, "Invalid Investing.com URL.")

        when (val raw = executeGet(url.toString())) {
            is AiNewsResult.Failure -> raw
            is AiNewsResult.Success -> {
                val trimmed = raw.data.trim()
                val apiErr = MarketTextUtils.extractApiError(trimmed)
                if (apiErr != null) return@withContext AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, "Investing.com error: $apiErr")
                val parsed = InvestingParser.parseSingleArticle(trimmed, isAnalysis = false)
                if (parsed != null) AiNewsResult.Success(parsed)
                else AiNewsResult.Failure(ProviderErrorKind.PARSE_ERROR, "Investing.com article response could not be parsed.")
            }
        }
    }

    suspend fun fetchAnalysisList(
        page: Int = 1,
        edition: String = DEFAULT_EDITION
    ): AiNewsResult<Pair<List<NewsStory>, Int?>> = withContext(Dispatchers.IO) {
        val url = (BASE_URL + NEWS_ANALYSIS_PATH).toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("page", page.coerceIn(1, 100).toString())
            ?.addQueryParameter("edition", edition.ifBlank { DEFAULT_EDITION })
            ?.build()
            ?: return@withContext AiNewsResult.Failure(ProviderErrorKind.UNKNOWN, "Invalid Investing.com URL.")

        when (val raw = executeGet(url.toString())) {
            is AiNewsResult.Failure -> raw
            is AiNewsResult.Success -> {
                val trimmed = raw.data.trim()
                if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
                    AiNewsResult.Failure(ProviderErrorKind.PARSE_ERROR, "Investing.com returned an unexpected analysis format.")
                } else {
                    val apiErr = MarketTextUtils.extractApiError(trimmed)
                    if (apiErr != null) AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, "Investing.com error: $apiErr")
                    else AiNewsResult.Success(InvestingParser.parseAnalysisList(trimmed))
                }
            }
        }
    }

    suspend fun fetchAnalysisArticle(
        articleId: String,
        edition: String = DEFAULT_EDITION
    ): AiNewsResult<NewsStory> = withContext(Dispatchers.IO) {
        val remoteId = InvestingParser.extractRemoteId(articleId)
            ?: return@withContext AiNewsResult.Failure(
                ProviderErrorKind.PARSE_ERROR,
                "This analysis does not have a valid Investing.com article ID. Refresh first or open Source."
            )
        val url = (BASE_URL + NEWS_ANALYSIS_ARTICLE_PATH).toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("article_id", remoteId)
            ?.addQueryParameter("edition", edition.ifBlank { DEFAULT_EDITION })
            ?.build()
            ?: return@withContext AiNewsResult.Failure(ProviderErrorKind.UNKNOWN, "Invalid Investing.com URL.")

        when (val raw = executeGet(url.toString())) {
            is AiNewsResult.Failure -> raw
            is AiNewsResult.Success -> {
                val trimmed = raw.data.trim()
                val apiErr = MarketTextUtils.extractApiError(trimmed)
                if (apiErr != null) return@withContext AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, "Investing.com error: $apiErr")
                val parsed = InvestingParser.parseSingleArticle(trimmed, isAnalysis = true)
                if (parsed != null) AiNewsResult.Success(parsed)
                else AiNewsResult.Failure(ProviderErrorKind.PARSE_ERROR, "Investing.com analysis article response could not be parsed.")
            }
        }
    }

    private fun clampDateTo31Days(fromStr: String, toStr: String): String {
        return try {
            val from = LocalDate.parse(fromStr)
            val to = LocalDate.parse(toStr)
            when {
                to.isBefore(from) -> fromStr
                to.isAfter(from.plusDays(31)) -> from.plusDays(31).toString()
                else -> toStr
            }
        } catch (_: Exception) {
            fromStr
        }
    }

    private suspend fun executeGet(url: String): AiNewsResult<String> {
        if (!url.startsWith("$BASE_URL/")) {
            return AiNewsResult.Failure(
                ProviderErrorKind.BLOCKED_POLICY,
                "Blocked unexpected host outside APIHub Investing.com."
            )
        }
        val apiKey = keyStore.getKey(ProviderKeyType.APIHUB_INVESTING)
            ?: return AiNewsResult.Failure(
                ProviderErrorKind.MISSING_KEY,
                "Investing.com API key is not configured. Add it in AI Settings."
            )

        when (val reservation = quotaManager.reserveInvestingCall()) {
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
                        quotaManager.recordInvestingSuccess()
                        AiNewsResult.Success(body)
                    }
                    code == 401 -> {
                        val msg = "Investing.com authentication failed (HTTP 401). Check your API key."
                        quotaManager.recordInvestingError(ProviderErrorKind.INVALID_KEY, msg)
                        AiNewsResult.Failure(ProviderErrorKind.INVALID_KEY, msg, httpCode = 401)
                    }
                    code == 402 -> {
                        val msg = "Investing.com returned HTTP 402 (payment required). Hard stop active — no paid requests."
                        quotaManager.recordInvestingError(ProviderErrorKind.PAYMENT_REQUIRED_402, msg)
                        AiNewsResult.Failure(ProviderErrorKind.PAYMENT_REQUIRED_402, msg, httpCode = 402)
                    }
                    code == 403 -> {
                        val lower = body.lowercase()
                        val isQuota = lower.contains("quota") || lower.contains("limit") || lower.contains("credit")
                        val kind = if (isQuota) ProviderErrorKind.QUOTA_EXHAUSTED else ProviderErrorKind.ENDPOINT_UNAVAILABLE
                        val msg = if (isQuota) {
                            "Investing.com quota exhausted (HTTP 403)."
                        } else {
                            "Access denied for Investing.com endpoint (HTTP 403)."
                        }
                        quotaManager.recordInvestingError(kind, msg)
                        AiNewsResult.Failure(kind, msg, httpCode = 403)
                    }
                    code == 404 || code == 405 || code == 501 -> {
                        val msg = "Investing.com endpoint unavailable (HTTP $code)."
                        quotaManager.recordInvestingError(ProviderErrorKind.ENDPOINT_UNAVAILABLE, msg)
                        AiNewsResult.Failure(ProviderErrorKind.ENDPOINT_UNAVAILABLE, msg, httpCode = code)
                    }
                    code == 429 -> {
                        val retryMs = MarketTextUtils.parseRetryAfterMs(resp.header("Retry-After"))
                        val msg = "Investing.com rate limit reached (HTTP 429). Cooldown started — no automatic retry."
                        quotaManager.recordInvestingError(ProviderErrorKind.RATE_LIMITED_429, msg, retryMs)
                        AiNewsResult.Failure(ProviderErrorKind.RATE_LIMITED_429, msg, httpCode = 429, retryAfterMs = retryMs)
                    }
                    code == 400 -> {
                        val detail = MarketTextUtils.extractSafeErrorDetail(body)
                        val msg = if (detail != null) "Investing.com rejected request (HTTP 400): $detail"
                        else "Investing.com rejected request (HTTP 400)."
                        quotaManager.recordInvestingError(ProviderErrorKind.PARSE_ERROR, msg)
                        AiNewsResult.Failure(ProviderErrorKind.PARSE_ERROR, msg, httpCode = 400)
                    }
                    else -> {
                        val detail = MarketTextUtils.extractSafeErrorDetail(body)
                        val msg = if (detail != null) "Investing.com request failed (HTTP $code): $detail"
                        else "Investing.com request failed (HTTP $code)."
                        quotaManager.recordInvestingError(ProviderErrorKind.NETWORK_ERROR, msg)
                        AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, msg, httpCode = code)
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (e is UnknownHostException || e is java.net.ConnectException) {
                quotaManager.refundInvestingCallOffline()
            }
            val reason = when (e) {
                is SocketTimeoutException -> "Timed out contacting Investing.com API"
                is UnknownHostException -> "No internet or DNS error contacting Investing.com (quota refunded)"
                is java.net.ConnectException -> "Could not connect to Investing.com (quota refunded)"
                is SSLException -> "TLS/SSL error contacting Investing.com (${e.javaClass.simpleName})"
                else -> "Network error contacting Investing.com (${e.javaClass.simpleName})"
            }
            val msg = "$reason. Cached data preserved."
            quotaManager.recordInvestingError(ProviderErrorKind.NETWORK_ERROR, msg)
            AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, msg)
        }
    }

    companion object {
        const val BASE_URL = "https://proxy.apihub.io/investing"
        const val CALENDAR_ECONOMIC_PATH = "/v1/calendar/economic"
        const val CALENDAR_EVENT_PATH = "/v1/calendar/economic-event"
        const val CALENDAR_EVENT_HISTORY_PATH = "/v1/calendar/economic-event-history"
        const val NEWS_LATEST_PATH = "/v1/news/latest"
        const val NEWS_ARTICLE_PATH = "/v1/news/article"
        const val NEWS_ANALYSIS_PATH = "/v1/news/analysis"
        const val NEWS_ANALYSIS_ARTICLE_PATH = "/v1/news/analysis-article"
        const val DEFAULT_EDITION = "www"
        const val DEFAULT_NEWS_CATEGORY_ID = 37
    }
}
