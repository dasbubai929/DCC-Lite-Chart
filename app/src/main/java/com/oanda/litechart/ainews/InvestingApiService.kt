package com.oanda.litechart.ainews

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.time.LocalDate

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
 * Every outbound call passes through ApiHubPoolExecutor + QuotaManager first.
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

    suspend fun testSpecificKeyCalendar(
        rawKey: String,
        isFirstKey: Boolean,
        dateFrom: String,
        dateTo: String = dateFrom
    ): AiNewsResult<List<CalendarEvent>> = withContext(Dispatchers.IO) {
        val safeFrom = dateFrom.trim()
        val safeTo = clampDateTo31Days(safeFrom, dateTo.trim())
        val url = (BASE_URL + CALENDAR_ECONOMIC_PATH).toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("date_from", safeFrom)
            ?.addQueryParameter("date_to", safeTo)
            ?.addQueryParameter("limit", "100")
            ?.addQueryParameter("edition", DEFAULT_EDITION)
            ?.build()
            ?: return@withContext AiNewsResult.Failure(ProviderErrorKind.UNKNOWN, "Invalid Investing.com URL.")

        when (val raw = ApiHubPoolExecutor.executeSpecificKeyGet(
            ApiHubProvider.INVESTING, rawKey, isFirstKey, "$BASE_URL/", url.toString(), quotaManager, httpClient
        )) {
            is AiNewsResult.Failure -> raw
            is AiNewsResult.Success -> {
                val trimmed = raw.data.trim()
                val apiErr = MarketTextUtils.extractApiError(trimmed)
                if (apiErr != null) AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, "Investing.com error: $apiErr")
                else AiNewsResult.Success(InvestingParser.parseCalendarPage(trimmed, cacheDate = safeFrom).first)
            }
        }
    }

    private suspend fun executeGet(url: String): AiNewsResult<String> =
        ApiHubPoolExecutor.executePoolGet(
            provider = ApiHubProvider.INVESTING,
            keyType = ProviderKeyType.APIHUB_INVESTING,
            allowedPrefix = "$BASE_URL/",
            url = url,
            keyStore = keyStore,
            quotaManager = quotaManager,
            httpClient = httpClient
        )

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
