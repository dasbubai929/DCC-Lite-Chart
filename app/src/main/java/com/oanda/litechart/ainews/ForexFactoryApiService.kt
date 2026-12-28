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
 * Provider 1: APIHub Forex Factory ONLY.
 *
 * Every outbound call passes through QuotaManager.reserveApiHubCall() first.
 * No x402 handling, no wallet logic, no automatic paid fallbacks, no aggressive retries.
 */
class ForexFactoryApiService(
    private val keyStore: SecureKeyStore,
    private val quotaManager: QuotaManager,
    private val httpClient: OkHttpClient = defaultHttpClient()
) {

    /**
     * Fetches economic calendar events for [fromDate]..[toDate] in Asia/Kolkata.
     * Deliberately omits any impact query parameter so ALL impact categories are retrieved.
     */
    suspend fun fetchCalendarEvents(
        fromDate: String,
        toDate: String = fromDate
    ): AiNewsResult<List<CalendarEvent>> = withContext(Dispatchers.IO) {
        val url = (BASE_URL + CALENDAR_PATH).toHttpUrlOrNull()
            ?.newBuilder()
            ?.addQueryParameter("from", fromDate)
            ?.addQueryParameter("to", toDate)
            ?.addQueryParameter("timezone", "Asia/Kolkata")
            ?.build()
            ?: return@withContext AiNewsResult.Failure(ProviderErrorKind.UNKNOWN, "Invalid APIHub URL")

        when (val raw = executeGet(url.toString())) {
            is AiNewsResult.Failure -> raw
            is AiNewsResult.Success -> {
                val trimmed = raw.data.trim()
                if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
                    AiNewsResult.Failure(ProviderErrorKind.PARSE_ERROR, "APIHub returned an unexpected calendar format.")
                } else {
                    val apiErr = ForexFactoryParser.extractApiError(trimmed)
                    if (apiErr != null) {
                        AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, "APIHub error: $apiErr")
                    } else {
                        val events = ForexFactoryParser.parseCalendarEvents(trimmed, cacheDate = fromDate)
                        AiNewsResult.Success(events)
                    }
                }
            }
        }
    }

    /**
     * Fetches Forex Factory news stories list from the verified marketplace path.
     * If the user's subscription does not include /v1/news/stories, returns ENDPOINT_UNAVAILABLE cleanly.
     */
    suspend fun fetchNewsStories(page: Int? = null, limit: Int? = null): AiNewsResult<List<NewsStory>> =
        withContext(Dispatchers.IO) {
            val builder = (BASE_URL + NEWS_STORIES_PATH).toHttpUrlOrNull()?.newBuilder()
                ?: return@withContext AiNewsResult.Failure(ProviderErrorKind.UNKNOWN, "Invalid APIHub URL")
            if (page != null && page >= 1) builder.addQueryParameter("page", page.toString())
            if (limit != null && limit in 1..50) builder.addQueryParameter("limit", limit.toString())

            when (val raw = executeGet(builder.build().toString())) {
                is AiNewsResult.Failure -> raw
                is AiNewsResult.Success -> {
                    val trimmed = raw.data.trim()
                    if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
                        return@withContext AiNewsResult.Failure(
                            ProviderErrorKind.PARSE_ERROR,
                            "APIHub returned an unexpected news format."
                        )
                    }
                    val apiErr = ForexFactoryParser.extractApiError(trimmed)
                    if (apiErr != null) {
                        return@withContext AiNewsResult.Failure(
                            ProviderErrorKind.NETWORK_ERROR,
                            "APIHub error: $apiErr"
                        )
                    }
                    AiNewsResult.Success(ForexFactoryParser.parseNewsStories(trimmed))
                }
            }
        }

    /**
     * Fetches individual story details if the endpoint is available on the user's plan.
     */
    suspend fun fetchStoryDetail(storyId: String): AiNewsResult<NewsStory> = withContext(Dispatchers.IO) {
        val safeId = storyId.trim()
        if (safeId.isEmpty()) {
            return@withContext AiNewsResult.Failure(ProviderErrorKind.UNKNOWN, "Missing story ID")
        }
        val url = (BASE_URL + NEWS_STORY_PATH).toHttpUrlOrNull()
            ?.newBuilder()
            ?.addQueryParameter("id", safeId)
            ?.build()
            ?: return@withContext AiNewsResult.Failure(ProviderErrorKind.UNKNOWN, "Invalid APIHub URL")

        when (val raw = executeGet(url.toString())) {
            is AiNewsResult.Failure -> raw
            is AiNewsResult.Success -> {
                val parsed = ForexFactoryParser.parseSingleStory(raw.data)
                if (parsed != null) {
                    AiNewsResult.Success(parsed)
                } else {
                    AiNewsResult.Failure(
                        ProviderErrorKind.PARSE_ERROR,
                        "Story detail response did not match a readable story format."
                    )
                }
            }
        }
    }

    /**
     * Tests connectivity using a single real calendar request for today (counts toward the 80/month cap).
     */
    suspend fun testConnection(): AiNewsResult<Int> {
        val today = ForexFactoryParser.todayIstDateString()
        return when (val res = fetchCalendarEvents(today, today)) {
            is AiNewsResult.Success -> AiNewsResult.Success(res.data.size)
            is AiNewsResult.Failure -> res
        }
    }

    private suspend fun executeGet(url: String): AiNewsResult<String> {
        // Strict HTTPS-only host enforcement for Provider 1.
        if (!url.startsWith("https://proxy.apihub.io/forexfactory/")) {
            return AiNewsResult.Failure(
                ProviderErrorKind.BLOCKED_POLICY,
                "Blocked unexpected host outside APIHub Forex Factory."
            )
        }
        val apiKey = keyStore.getKey(ProviderKeyType.APIHUB_FOREX_FACTORY)
            ?: return AiNewsResult.Failure(
                ProviderErrorKind.MISSING_KEY,
                "APIHub Forex Factory API key is not configured. Add it in Settings → AI & Data Providers."
            )

        // Single centralized quota gate — increments BEFORE outbound request.
        when (val reservation = quotaManager.reserveApiHubCall()) {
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
                        quotaManager.recordApiHubSuccess()
                        AiNewsResult.Success(body)
                    }
                    code == 401 -> {
                        val msg = "APIHub authentication failed (HTTP 401). Please check your API key."
                        quotaManager.recordApiHubError(ProviderErrorKind.INVALID_KEY, msg)
                        AiNewsResult.Failure(ProviderErrorKind.INVALID_KEY, msg, httpCode = 401)
                    }
                    code == 402 -> {
                        // Permanent hard stop — never attempt x402 or payments.
                        val msg = "APIHub returned HTTP 402 (payment required). Outbound requests are paused to prevent charges."
                        quotaManager.recordApiHubError(ProviderErrorKind.PAYMENT_REQUIRED_402, msg)
                        AiNewsResult.Failure(ProviderErrorKind.PAYMENT_REQUIRED_402, msg, httpCode = 402)
                    }
                    code == 403 -> {
                        val lower = body.lowercase()
                        val isQuota = lower.contains("quota") || lower.contains("limit") || lower.contains("credit")
                        val kind = if (isQuota) ProviderErrorKind.QUOTA_EXHAUSTED else ProviderErrorKind.ENDPOINT_UNAVAILABLE
                        val msg = if (isQuota) {
                            "APIHub quota exhausted or limit reached (HTTP 403)."
                        } else {
                            "Access denied for this APIHub endpoint (HTTP 403). Your plan may not include it."
                        }
                        quotaManager.recordApiHubError(kind, msg)
                        AiNewsResult.Failure(kind, msg, httpCode = 403)
                    }
                    code == 404 || code == 405 || code == 501 -> {
                        val msg = "This APIHub Forex Factory endpoint is unavailable on your subscription (HTTP $code)."
                        quotaManager.recordApiHubError(ProviderErrorKind.ENDPOINT_UNAVAILABLE, msg)
                        AiNewsResult.Failure(ProviderErrorKind.ENDPOINT_UNAVAILABLE, msg, httpCode = code)
                    }
                    code == 429 -> {
                        val retryMs = parseRetryAfterMs(resp.header("Retry-After"))
                        val msg = "APIHub rate limit reached (HTTP 429). Cooldown started — no automatic retry."
                        quotaManager.recordApiHubError(ProviderErrorKind.RATE_LIMITED_429, msg, retryMs)
                        AiNewsResult.Failure(ProviderErrorKind.RATE_LIMITED_429, msg, httpCode = 429, retryAfterMs = retryMs)
                    }
                    else -> {
                        val msg = "APIHub request failed (HTTP $code)."
                        quotaManager.recordApiHubError(ProviderErrorKind.NETWORK_ERROR, msg)
                        AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, msg, httpCode = code)
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            // Refund local quota ONLY when request never reached the server (DNS/connect failure).
            if (e is UnknownHostException || e is java.net.ConnectException) {
                quotaManager.refundApiHubCallOffline()
            }
            // Never include exception messages that might leak headers/tokens.
            val reason = when (e) {
                is SocketTimeoutException -> "Timed out contacting APIHub Forex Factory"
                is UnknownHostException -> "No internet or DNS error contacting APIHub (quota refunded)"
                is java.net.ConnectException -> "Could not connect to APIHub (quota refunded)"
                is SSLException -> "TLS/SSL error contacting APIHub (${e.javaClass.simpleName})"
                else -> "Network error contacting APIHub (${e.javaClass.simpleName})"
            }
            val msg = "$reason. Cached data preserved."
            quotaManager.recordApiHubError(ProviderErrorKind.NETWORK_ERROR, msg)
            AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, msg)
        }
    }

    private fun parseRetryAfterMs(header: String?): Long? {
        val seconds = header?.trim()?.toLongOrNull() ?: return null
        if (seconds <= 0L) return null
        return seconds.coerceAtMost(21_600L) * 1000L
    }

    companion object {
        const val BASE_URL = "https://proxy.apihub.io/forexfactory"
        const val CALENDAR_PATH = "/v1/calendar/events"
        const val NEWS_STORIES_PATH = "/v1/news/stories"
        const val NEWS_STORY_PATH = "/v1/news/story"

        fun defaultHttpClient(): OkHttpClient = AiNetworkHelper.apiHubClient
    }
}
