package com.oanda.litechart.ainews

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

/**
 * Provider: TradingView via APIHub (`https://proxy.apihub.io/tradingview`).
 *
 * Strictly integrates ONLY the approved TradingView endpoints:
 * - GET /v1/symbol/news
 * - GET /v1/symbol/ideas
 * - GET /v1/idea/details (on-demand when full idea text is requested)
 *
 * Every outbound call passes through ApiHubPoolExecutor + QuotaManager first.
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
        val cleanTv = tvSymbol.trim().uppercase(java.util.Locale.US)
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
        val cleanTv = tvSymbol.trim().uppercase(java.util.Locale.US)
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

    suspend fun testSpecificKeyNews(
        rawKey: String,
        isFirstKey: Boolean,
        tvSymbol: String,
        dccSymbol: String?
    ): AiNewsResult<List<NewsStory>> = withContext(Dispatchers.IO) {
        val cleanTv = tvSymbol.trim().uppercase(java.util.Locale.US)
        if (!TradingViewSymbolMapper.isValidTradingViewSymbol(cleanTv)) {
            return@withContext AiNewsResult.Failure(ProviderErrorKind.PARSE_ERROR, "Unsupported TradingView symbol format.")
        }
        val url = (BASE_URL + SYMBOL_NEWS_PATH).toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("symbol", cleanTv)
            ?.addQueryParameter("language", "en")
            ?.addQueryParameter("page", "1")
            ?.addQueryParameter("page_size", "20")
            ?.build()
            ?: return@withContext AiNewsResult.Failure(ProviderErrorKind.UNKNOWN, "Invalid TradingView URL.")

        when (val raw = ApiHubPoolExecutor.executeSpecificKeyGet(
            ApiHubProvider.TRADINGVIEW, rawKey, isFirstKey, "$BASE_URL/", url.toString(), quotaManager, httpClient
        )) {
            is AiNewsResult.Failure -> raw
            is AiNewsResult.Success -> {
                val trimmed = raw.data.trim()
                val apiErr = MarketTextUtils.extractApiError(trimmed)
                if (apiErr != null) AiNewsResult.Failure(ProviderErrorKind.NETWORK_ERROR, "TradingView error: $apiErr")
                else AiNewsResult.Success(TradingViewParser.parseSymbolNews(trimmed, cleanTv, dccSymbol).first)
            }
        }
    }

    private suspend fun executeGet(url: String): AiNewsResult<String> =
        ApiHubPoolExecutor.executePoolGet(
            provider = ApiHubProvider.TRADINGVIEW,
            keyType = ProviderKeyType.APIHUB_TRADINGVIEW,
            allowedPrefix = "$BASE_URL/",
            url = url,
            keyStore = keyStore,
            quotaManager = quotaManager,
            httpClient = httpClient
        )

    companion object {
        const val BASE_URL = "https://proxy.apihub.io/tradingview"
        const val SYMBOL_NEWS_PATH = "/v1/symbol/news"
        const val SYMBOL_IDEAS_PATH = "/v1/symbol/ideas"
        const val IDEA_DETAILS_PATH = "/v1/idea/details"
    }
}
