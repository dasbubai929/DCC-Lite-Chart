package com.oanda.litechart.ainews

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

data class PagedFeedResult<T>(
    val items: List<T>,
    val nextPage: Int?
)

data class GeminiDiagnostic(
    val modelId: String,
    val ok: Boolean,
    val elapsedMs: Long,
    val promptTokens: Int? = null,
    val candidateTokens: Int? = null,
    val thoughtTokens: Int? = null,
    val totalTokens: Int? = null,
    val finishReason: String? = null,
    val httpCode: Int? = null,
    val errorKind: ProviderErrorKind? = null,
    val message: String,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Unified repository coordinating THREE independent providers:
 * 1. Investing.com (APIHub): economic calendar, event details/history, latest news, market analysis
 * 2. TradingView (APIHub): symbol news, symbol trading ideas, idea details
 * 3. Google Gemini API (Free Tier ONLY)
 *
 * Guarantees:
 * - Independent quotas and keys for every provider (zero cross-contamination).
 * - Hybrid auto-fetch for TradingView: reads cache first; only fetches when user actively opens
 *   TV News or Ideas and cache is missing or stale.
 * - Switching Gemini API key invalidates in-flight catalogue refresh via generation token
 *   and clears stale selected model + per-model cooldowns.
 */
class AiNewsRepository(
    context: Context,
    val keyStore: SecureKeyStore = SecureKeyStore.getInstance(context),
    val quotaManager: QuotaManager = QuotaManager.getInstance(context),
    val db: AiNewsDatabase = AiNewsDatabase.getInstance(context),
    private val investingApi: InvestingApiService = InvestingApiService(keyStore, quotaManager),
    private val tradingViewApi: TradingViewApiService = TradingViewApiService(keyStore, quotaManager),
    private val geminiApi: GeminiApiService = GeminiApiService(keyStore, quotaManager),
    val groqApi: GroqApiService = GroqApiService(keyStore, quotaManager),
    val aiGateway: AiGateway = AiGateway(keyStore, quotaManager, geminiApi, groqApi),
    val modelCatalogue: GeminiModelCatalogue = GeminiModelCatalogue(
        File(context.applicationContext.filesDir, "dcc_ai_gemini_models_cache.json")
    )
) {
    private val settingsPrefs = context.applicationContext.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
    private val inFlightKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val unavailableModelIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val geminiKeyGeneration = AtomicLong(0L)
    @Volatile var lastGeminiDiagnostic: GeminiDiagnostic? = null
        private set

    private fun recordDiagnostic(
        requestedModel: String,
        res: AiNewsResult<GeminiCompletion>,
        fallbackElapsedMs: Long = 0L
    ) {
        when (res) {
            is AiNewsResult.Success -> {
                val c = res.data
                unavailableModelIds.remove(GeminiModelEligibility.normalizeModelId(c.modelId))
                unavailableModelIds.remove(GeminiModelEligibility.normalizeModelId(requestedModel))
                lastGeminiDiagnostic = GeminiDiagnostic(
                    modelId = c.modelId,
                    ok = true,
                    elapsedMs = c.elapsedMs.takeIf { it > 0L } ?: fallbackElapsedMs,
                    promptTokens = c.promptTokens,
                    candidateTokens = c.candidateTokens,
                    thoughtTokens = c.thoughtTokens,
                    totalTokens = c.totalTokens,
                    finishReason = c.finishReason,
                    message = "OK"
                )
            }
            is AiNewsResult.Failure -> {
                if (res.kind == ProviderErrorKind.MODEL_UNAVAILABLE || res.httpCode == 404 || res.kind == ProviderErrorKind.BLOCKED_POLICY) {
                    unavailableModelIds.add(GeminiModelEligibility.normalizeModelId(requestedModel))
                }
                lastGeminiDiagnostic = GeminiDiagnostic(
                    modelId = requestedModel,
                    ok = false,
                    elapsedMs = fallbackElapsedMs,
                    httpCode = res.httpCode,
                    errorKind = res.kind,
                    message = res.message
                )
            }
        }
    }

    fun getWorkingProjectModels(): List<GeminiFreeModelInfo> =
        modelCatalogue.loadCached().models.filter {
            it.eligibilityConfirmedFree && it.availableInProject && !unavailableModelIds.contains(it.id)
        }

    private inline fun <T> withNonReentrantLock(key: String, busyMessage: String, block: () -> AiNewsResult<T>): AiNewsResult<T> {
        if (!inFlightKeys.add(key)) {
            return AiNewsResult.Failure(ProviderErrorKind.REQUEST_IN_FLIGHT, busyMessage)
        }
        return try {
            block()
        } finally {
            inFlightKeys.remove(key)
        }
    }

    // ---------------- Settings Flags ----------------

    var autoChartContextEnabled: Boolean
        get() = settingsPrefs.getBoolean(KEY_AUTO_CHART_CONTEXT, true)
        set(value) { settingsPrefs.edit().putBoolean(KEY_AUTO_CHART_CONTEXT, value).apply() }

    var gatewaySelectionMode: GatewaySelectionMode
        get() = GatewaySelectionMode.fromRaw(settingsPrefs.getString(KEY_GATEWAY_SELECTION, GatewaySelectionMode.AUTO.name))
        set(value) { settingsPrefs.edit().putString(KEY_GATEWAY_SELECTION, value.name).apply() }

    var autoFallbackEnabled: Boolean
        get() = settingsPrefs.getBoolean(KEY_AUTO_FALLBACK, true)
        set(value) { settingsPrefs.edit().putBoolean(KEY_AUTO_FALLBACK, value).apply() }

    var lastUsedGatewayModelId: String?
        get() = settingsPrefs.getString(KEY_LAST_GATEWAY_MODEL, null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) settingsPrefs.edit().remove(KEY_LAST_GATEWAY_MODEL).apply()
            else settingsPrefs.edit().putString(KEY_LAST_GATEWAY_MODEL, value).apply()
        }

    var advancedGeminiCatalogueExpanded: Boolean
        get() = settingsPrefs.getBoolean(KEY_ADV_GEMINI_EXPANDED, false)
        set(value) { settingsPrefs.edit().putBoolean(KEY_ADV_GEMINI_EXPANDED, value).apply() }

    fun getGroqVerifiedAvailableModels(): Set<String> =
        settingsPrefs.getStringSet(KEY_GROQ_VERIFIED_MODELS, emptySet())?.toSet().orEmpty()

    private fun setGroqVerifiedAvailableModels(models: Set<String>) {
        settingsPrefs.edit().putStringSet(KEY_GROQ_VERIFIED_MODELS, models).apply()
    }

    fun hasAnyAiKey(): Boolean =
        keyStore.hasKey(ProviderKeyType.GEMINI) || keyStore.hasKey(ProviderKeyType.GROQ)

    fun getActiveGatewayShortLabel(): String = when (gatewaySelectionMode) {
        GatewaySelectionMode.AUTO -> "Auto"
        GatewaySelectionMode.GEMINI -> AiGatewayModels.displayNameFor(getActiveModelIdDisplay())
        GatewaySelectionMode.GPT_OSS_120B -> "GPT-OSS 120B"
        GatewaySelectionMode.QWEN_3_8_27B -> "Qwen 3.8 27B"
    }

    var chartSnapshotTimeframe: String
        get() = ChartSnapshotConfig.normalize(settingsPrefs.getString(KEY_SNAPSHOT_TF, "AUTO"))
        set(value) { settingsPrefs.edit().putString(KEY_SNAPSHOT_TF, ChartSnapshotConfig.normalize(value)).apply() }

    var modelSelectionMode: GeminiModelMode
        get() = when (settingsPrefs.getString(KEY_MODEL_MODE, GeminiModelMode.AUTOMATIC.name)) {
            GeminiModelMode.INDIVIDUAL.name -> GeminiModelMode.INDIVIDUAL
            else -> GeminiModelMode.AUTOMATIC
        }
        set(value) { settingsPrefs.edit().putString(KEY_MODEL_MODE, value.name).apply() }

    var selectedIndividualModelId: String?
        get() = settingsPrefs.getString(KEY_SELECTED_MODEL_ID, null)
            ?.trim()
            ?.takeIf { GeminiModelEligibility.isVerifiedFreeModelId(it) }
        set(value) {
            val clean = value?.trim()?.let { GeminiModelEligibility.normalizeModelId(it) }
            if (clean.isNullOrEmpty() || !GeminiModelEligibility.isVerifiedFreeModelId(clean)) {
                settingsPrefs.edit().remove(KEY_SELECTED_MODEL_ID).apply()
            } else {
                settingsPrefs.edit().putString(KEY_SELECTED_MODEL_ID, clean).apply()
            }
        }

    fun getCachedModelCatalogue(): GeminiCatalogueState = modelCatalogue.loadCached()

    fun getActiveModelIdDisplay(): String = when (modelSelectionMode) {
        GeminiModelMode.AUTOMATIC -> {
            val nowMs = System.currentTimeMillis()
            val working = getWorkingProjectModels()
            val ready = working.filter { quotaManager.getGeminiModelCooldownUntilMs(it.id) <= nowMs }
            val rec = GeminiModelEligibility.pickRecommendedFreeModel(ready)
                ?: GeminiModelEligibility.pickRecommendedFreeModel(working)
                ?: GeminiModelEligibility.pickRecommendedFreeModel(modelCatalogue.loadCached().models)
            rec?.id ?: GeminiModelEligibility.DEFAULT_RECOMMENDED_MODEL_ID
        }
        GeminiModelMode.INDIVIDUAL -> selectedIndividualModelId ?: "None selected"
    }

    /**
     * Never returns UI placeholder text like "None selected"; always yields a valid Gemini model ID.
     */
    private fun resolveActiveGeminiModelIdOrDefault(): String =
        getActiveModelIdDisplay()
            .takeIf { GeminiModelEligibility.isVerifiedFreeModelId(it) }
            ?: GeminiModelEligibility.DEFAULT_RECOMMENDED_MODEL_ID

    suspend fun refreshModelCatalogue(): AiNewsResult<GeminiCatalogueState> =
        withNonReentrantLock("models:gemini_catalogue", "Model catalogue refresh already in progress.") {
            val startGen = geminiKeyGeneration.get()
            val key = keyStore.getKey(ProviderKeyType.GEMINI)
            val res = modelCatalogue.refreshFromNetwork(key)
            if (geminiKeyGeneration.get() != startGen) {
                // Gemini key changed while refresh was in flight — drop stale result!
                modelCatalogue.clearCache()
                return@withNonReentrantLock AiNewsResult.Failure(
                    ProviderErrorKind.REQUEST_IN_FLIGHT,
                    "Gemini key changed during model refresh. Please tap Refresh again."
                )
            }
            if (res is AiNewsResult.Success) {
                unavailableModelIds.clear()
            }
            res
        }

    private suspend fun resolveValidatedModelForRequest(): AiNewsResult<Pair<String, Set<String>>> {
        var cat = modelCatalogue.loadCached()
        if (cat.models.isEmpty() || modelCatalogue.isStale(cat)) {
            val refreshed = refreshModelCatalogue()
            if (refreshed is AiNewsResult.Success) {
                cat = refreshed.data
            } else if (refreshed is AiNewsResult.Failure && refreshed.kind == ProviderErrorKind.INVALID_KEY) {
                return refreshed
            }
        }
        val projectFreeIds = cat.models.map { it.id }.toSet()

        if (modelSelectionMode == GeminiModelMode.AUTOMATIC) {
            val nowMs = System.currentTimeMillis()
            val working = cat.models.filter { !unavailableModelIds.contains(it.id) }
            val ready = working.filter { quotaManager.getGeminiModelCooldownUntilMs(it.id) <= nowMs }
            val picked = GeminiModelEligibility.pickRecommendedFreeModel(ready)
                ?: GeminiModelEligibility.pickRecommendedFreeModel(working)
            if (picked != null) return AiNewsResult.Success(picked.id to projectFreeIds)
            if (cat.lastRefreshedMs <= 0L) {
                return AiNewsResult.Success(GeminiModelEligibility.DEFAULT_RECOMMENDED_MODEL_ID to emptySet())
            }
            return AiNewsResult.Failure(
                ProviderErrorKind.MODEL_UNAVAILABLE,
                "No working Gemini Flash/Flash-Lite models available. Refresh models or wait for cooldown."
            )
        }

        val chosen = selectedIndividualModelId
            ?: return AiNewsResult.Failure(
                ProviderErrorKind.MODEL_UNAVAILABLE,
                "No Gemini model selected. Pick an active model or switch to Auto in AI Settings."
            )
        if (!GeminiModelEligibility.isVerifiedFreeModelId(chosen)) {
            return AiNewsResult.Failure(ProviderErrorKind.BLOCKED_POLICY, "Model '$chosen' is not supported.")
        }
        if (cat.lastRefreshedMs > 0L && !projectFreeIds.contains(chosen)) {
            return AiNewsResult.Failure(
                ProviderErrorKind.MODEL_UNAVAILABLE,
                "Selected model '$chosen' is unavailable on your project. Pick another active model or switch to Auto."
            )
        }
        return AiNewsResult.Success(chosen to projectFreeIds)
    }

    // ---------------- Quota & Keys ----------------

    fun getGeminiDailyLimit(): Int = quotaManager.getGeminiState().configuredLimit
    fun setGeminiDailyLimit(limit: Int): Int = quotaManager.setGeminiDailyLimit(limit)
    fun isGeminiProviderEnforced(): Boolean = quotaManager.isGeminiProviderEnforced()
    fun setGeminiProviderEnforced(enabled: Boolean) = quotaManager.setGeminiProviderEnforced(enabled)

    fun addProviderKeysBatch(type: ProviderKeyType, rawInput: String): Int {
        val parsed = SecureKeyStore.parseKeyBatch(rawInput)
        val added = keyStore.addKeysBatch(type, rawInput)
        // Always clear authInvalid when a user explicitly adds/re-pastes keys.
        when (type) {
            ProviderKeyType.GEMINI -> {
                for (k in parsed) {
                    quotaManager.clearGatewayKeyAuthFlag(GatewayProvider.GEMINI, k)
                }
                if (added > 0) {
                    geminiKeyGeneration.incrementAndGet()
                    modelCatalogue.clearCache()
                    unavailableModelIds.clear()
                    quotaManager.clearAllGeminiModelCooldowns()
                }
            }
            ProviderKeyType.GROQ -> {
                for (k in parsed) {
                    quotaManager.clearGatewayKeyAuthFlag(GatewayProvider.GROQ, k)
                }
            }
            else -> {}
        }
        return added
    }

    fun removeProviderKeyAt(type: ProviderKeyType, index: Int): Boolean {
        val ok = keyStore.removeKeyAt(type, index)
        if (ok && type == ProviderKeyType.GEMINI && !keyStore.hasKey(ProviderKeyType.GEMINI)) {
            geminiKeyGeneration.incrementAndGet()
            modelCatalogue.clearCache()
            unavailableModelIds.clear()
            selectedIndividualModelId = null
            quotaManager.clearAllGeminiModelCooldowns()
            lastGeminiDiagnostic = null
        } else if (ok && type == ProviderKeyType.GROQ && !keyStore.hasKey(ProviderKeyType.GROQ)) {
            setGroqVerifiedAvailableModels(emptySet())
        }
        return ok
    }

    fun moveProviderKey(type: ProviderKeyType, fromIndex: Int, toIndex: Int): Boolean =
        keyStore.moveKey(type, fromIndex, toIndex)

    fun removeApiKey(type: ProviderKeyType) {
        keyStore.removeKey(type)
        if (type == ProviderKeyType.GEMINI) {
            geminiKeyGeneration.incrementAndGet()
            modelCatalogue.clearCache()
            unavailableModelIds.clear()
            selectedIndividualModelId = null
            quotaManager.clearAllGeminiModelCooldowns()
            lastGeminiDiagnostic = null
        } else if (type == ProviderKeyType.GROQ) {
            setGroqVerifiedAvailableModels(emptySet())
        }
    }

    suspend fun getCacheCounts(): Triple<Int, Int, Int> = withContext(Dispatchers.IO) { db.getCacheCounts() }

    fun clearCachedContent(includeBookmarks: Boolean = false) {
        db.clearCachedContent(includeBookmarks)
    }

    // ---------------- Cached Reads (Zero quota cost) ----------------

    suspend fun getCachedCalendarForDate(dateStr: String): List<CalendarEvent> = withContext(Dispatchers.IO) {
        db.getCalendarForDate(dateStr)
    }

    suspend fun getUpcomingCalendarEvents(daysAhead: Long = 6L): List<CalendarEvent> = withContext(Dispatchers.IO) {
        val today = java.time.LocalDate.now(MarketTextUtils.IST_ZONE)
        db.getCalendarForDateRange(today.toString(), today.plusDays(daysAhead.coerceAtLeast(0L)).toString())
    }

    suspend fun getCachedCalendarFetchMs(dateStr: String): Long = withContext(Dispatchers.IO) {
        db.getLastCalendarFetchMs(dateStr)
    }

    suspend fun getCachedEventDetail(eventId: String): CalendarEventDetail? = withContext(Dispatchers.IO) {
        InvestingParser.extractNumericEventId(eventId)?.let { db.getEventDetail(it) }
    }

    suspend fun getCachedEventHistory(eventId: String): CalendarEventHistoryPage? = withContext(Dispatchers.IO) {
        InvestingParser.extractNumericEventId(eventId)?.let { db.getEventHistory(it) }
    }

    suspend fun getCachedInvestingNews(): List<NewsStory> = withContext(Dispatchers.IO) {
        db.getNewsStories(200, provider = "investing")
    }

    suspend fun getCachedInvestingAnalysis(): List<NewsStory> = withContext(Dispatchers.IO) {
        db.getNewsStories(200, provider = "investing_analysis")
    }

    suspend fun getCachedTradingViewNews(tvSymbol: String): List<NewsStory> = withContext(Dispatchers.IO) {
        db.getTradingViewNewsForSymbol(tvSymbol, 100)
    }

    suspend fun getCachedTradingViewIdeas(tvSymbol: String): List<TradingViewIdea> = withContext(Dispatchers.IO) {
        db.getTradingViewIdeasForSymbol(tvSymbol, 80)
    }

    suspend fun getLastInvestingNewsFetchMs(): Long = withContext(Dispatchers.IO) {
        db.getFetchMeta(META_INV_NEWS)
    }

    suspend fun getLastInvestingAnalysisFetchMs(): Long = withContext(Dispatchers.IO) {
        db.getFetchMeta(META_INV_ANALYSIS)
    }

    var lastActiveTabName: String
        get() = settingsPrefs.getString(KEY_LAST_TAB, "NEWS") ?: "NEWS"
        set(value) { settingsPrefs.edit().putString(KEY_LAST_TAB, value).apply() }

    var lastNewsSectionName: String
        get() = settingsPrefs.getString(KEY_LAST_NEWS_SECTION, "INVESTING") ?: "INVESTING"
        set(value) { settingsPrefs.edit().putString(KEY_LAST_NEWS_SECTION, value).apply() }

    var lastCalDateStr: String?
        get() = settingsPrefs.getString(KEY_LAST_CAL_DATE, null)?.takeIf { it.matches(Regex("^\\d{4}-\\d{2}-\\d{2}$")) }
        set(value) {
            if (value.isNullOrBlank()) settingsPrefs.edit().remove(KEY_LAST_CAL_DATE).apply()
            else settingsPrefs.edit().putString(KEY_LAST_CAL_DATE, value).apply()
        }

    suspend fun getLastTvNewsFetchMs(tvSymbol: String): Long = withContext(Dispatchers.IO) {
        db.getFetchMeta("tv_news:${tvSymbol.uppercase(java.util.Locale.US)}")
    }

    suspend fun getLastTvIdeasFetchMs(tvSymbol: String): Long = withContext(Dispatchers.IO) {
        db.getFetchMeta("tv_ideas:${tvSymbol.uppercase(java.util.Locale.US)}")
    }

    suspend fun getRecentAnalyses(): List<AiAnalysis> = withContext(Dispatchers.IO) {
        db.getRecentAnalyses(50)
    }

    suspend fun toggleBookmark(storyId: String, bookmarked: Boolean) = withContext(Dispatchers.IO) {
        db.setBookmarked(storyId, bookmarked)
    }

    // ---------------- Investing.com Refreshes ----------------

    suspend fun refreshCalendarForDate(dateStr: String, force: Boolean = false): AiNewsResult<List<CalendarEvent>> {
        val (weekStart, weekEnd) = MarketTextUtils.weekRangeIst(dateStr)
        return withNonReentrantLock("inv:cal:$weekStart", "Calendar week refresh already in progress.") {
            val cached = withContext(Dispatchers.IO) { db.getCalendarForDate(dateStr) }
            val lastMs = withContext(Dispatchers.IO) { db.getLastCalendarFetchMs(dateStr) }
            if (!force && lastMs > 0L && (System.currentTimeMillis() - lastMs) < CALENDAR_TTL_MS) {
                return@withNonReentrantLock AiNewsResult.Success(cached, fromCache = true)
            }
            when (val res = investingApi.fetchEconomicCalendar(weekStart, weekEnd, limit = 300)) {
                is AiNewsResult.Success -> {
                    val dayEvents = withContext(Dispatchers.IO) {
                        db.replaceCalendarRange(weekStart, weekEnd, res.data.first)
                        db.getCalendarForDate(dateStr)
                    }
                    AiNewsResult.Success(dayEvents)
                }
                is AiNewsResult.Failure -> res
            }
        }
    }

    suspend fun fetchEventDetail(indicatorId: String, force: Boolean = false): AiNewsResult<CalendarEventDetail> =
        withNonReentrantLock("inv:ev_det:$indicatorId", "Loading event details…") {
            val cleanId = InvestingParser.extractNumericEventId(indicatorId)
                ?: return@withNonReentrantLock AiNewsResult.Failure(ProviderErrorKind.PARSE_ERROR, "Invalid event ID.")
            val cached = withContext(Dispatchers.IO) { db.getEventDetail(cleanId) }
            if (!force && cached != null) {
                return@withNonReentrantLock AiNewsResult.Success(cached, fromCache = true)
            }
            when (val res = investingApi.fetchEconomicEventDetail(cleanId)) {
                is AiNewsResult.Success -> {
                    withContext(Dispatchers.IO) { db.saveEventDetail(res.data) }
                    AiNewsResult.Success(res.data)
                }
                is AiNewsResult.Failure -> res
            }
        }

    suspend fun fetchEventHistory(
        indicatorId: String,
        cursor: String? = null,
        force: Boolean = false
    ): AiNewsResult<CalendarEventHistoryPage> =
        withNonReentrantLock("inv:ev_hist:$indicatorId:${cursor.orEmpty()}", "Loading event history…") {
            val cleanId = InvestingParser.extractNumericEventId(indicatorId)
                ?: return@withNonReentrantLock AiNewsResult.Failure(ProviderErrorKind.PARSE_ERROR, "Invalid event ID.")
            val cached = withContext(Dispatchers.IO) { db.getEventHistory(cleanId) }
            if (!force && cursor == null && cached != null && (System.currentTimeMillis() - cached.fetchedAtMs) < EVENT_HISTORY_TTL_MS) {
                return@withNonReentrantLock AiNewsResult.Success(cached, fromCache = true)
            }
            when (val res = investingApi.fetchEconomicEventHistory(cleanId, limit = 20, cursor = cursor)) {
                is AiNewsResult.Success -> {
                    val saved = if (cursor != null && cached != null) {
                        val merged = (cached.occurrences + res.data.occurrences).distinctBy { o ->
                            "${o.epochMs ?: o.timeIso.orEmpty()}|${o.referencePeriod.orEmpty()}"
                        }
                        CalendarEventHistoryPage(
                            eventId = cleanId,
                            occurrences = merged,
                            nextCursor = res.data.nextCursor,
                            fetchedAtMs = res.data.fetchedAtMs
                        )
                    } else res.data
                    withContext(Dispatchers.IO) { db.saveEventHistory(saved) }
                    AiNewsResult.Success(saved)
                }
                is AiNewsResult.Failure -> res
            }
        }

    suspend fun getStoryById(storyId: String): NewsStory? = withContext(Dispatchers.IO) {
        db.getStoryById(storyId)
    }

    suspend fun getCachedCalendarEventsForIds(ids: Set<String>): List<CalendarEvent> = withContext(Dispatchers.IO) {
        val today = java.time.LocalDate.now(MarketTextUtils.IST_ZONE)
        db.getCalendarForDateRange(today.minusDays(14).toString(), today.plusDays(14).toString())
            .filter { ids.contains(it.eventId) }
    }

    suspend fun getHighImpactDatesForWeek(weekStart: String, weekEnd: String): Set<String> = withContext(Dispatchers.IO) {
        db.getCalendarForDateRange(weekStart, weekEnd)
            .filter { it.impact == CalendarImpact.HIGH }
            .map { it.date }
            .toSet()
    }

    suspend fun refreshInvestingNews(force: Boolean = false, page: Int = 1): AiNewsResult<PagedFeedResult<NewsStory>> =
        withNonReentrantLock("inv:news:$page", "Investing.com news refresh already in progress.") {
            val cached = withContext(Dispatchers.IO) { db.getNewsStories(300, provider = "investing") }
            val lastMs = withContext(Dispatchers.IO) { db.getFetchMeta(META_INV_NEWS) }
            if (page == 1 && !force && cached.isNotEmpty() && lastMs > 0L && (System.currentTimeMillis() - lastMs) < NEWS_TTL_MS) {
                return@withNonReentrantLock AiNewsResult.Success(PagedFeedResult(cached, nextPage = 2), fromCache = true)
            }
            when (val res = investingApi.fetchLatestNews(page = page)) {
                is AiNewsResult.Success -> {
                    val merged = withContext(Dispatchers.IO) {
                        db.upsertStories(res.data.first)
                        if (page == 1) db.setFetchMeta(META_INV_NEWS)
                        db.getNewsStories(300, provider = "investing")
                    }
                    AiNewsResult.Success(PagedFeedResult(merged, res.data.second))
                }
                is AiNewsResult.Failure -> res
            }
        }

    suspend fun refreshInvestingAnalysis(force: Boolean = false, page: Int = 1): AiNewsResult<PagedFeedResult<NewsStory>> =
        withNonReentrantLock("inv:analysis:$page", "Investing.com analysis refresh already in progress.") {
            val cached = withContext(Dispatchers.IO) { db.getNewsStories(300, provider = "investing_analysis") }
            val lastMs = withContext(Dispatchers.IO) { db.getFetchMeta(META_INV_ANALYSIS) }
            if (page == 1 && !force && cached.isNotEmpty() && lastMs > 0L && (System.currentTimeMillis() - lastMs) < ANALYSIS_TTL_MS) {
                return@withNonReentrantLock AiNewsResult.Success(PagedFeedResult(cached, nextPage = 2), fromCache = true)
            }
            when (val res = investingApi.fetchAnalysisList(page = page)) {
                is AiNewsResult.Success -> {
                    val merged = withContext(Dispatchers.IO) {
                        db.upsertStories(res.data.first)
                        if (page == 1) db.setFetchMeta(META_INV_ANALYSIS)
                        db.getNewsStories(300, provider = "investing_analysis")
                    }
                    AiNewsResult.Success(PagedFeedResult(merged, res.data.second))
                }
                is AiNewsResult.Failure -> res
            }
        }

    suspend fun fetchStoryDetail(story: NewsStory): AiNewsResult<NewsStory> =
        withNonReentrantLock("inv:article:${story.storyId}", "Already loading article details.") {
            val existing = withContext(Dispatchers.IO) { db.getStoryById(story.storyId) }
            if (existing != null && MarketTextUtils.hasStoryDetail(existing)) {
                return@withNonReentrantLock AiNewsResult.Success(existing, fromCache = true)
            }
            val res = if (story.isAnalysis) {
                investingApi.fetchAnalysisArticle(story.storyId)
            } else {
                investingApi.fetchNewsArticle(story.storyId)
            }
            when (res) {
                is AiNewsResult.Success -> {
                    val stamped = res.data.copy(detailFetchedAtMs = System.currentTimeMillis())
                    val saved = withContext(Dispatchers.IO) {
                        db.upsertStories(listOf(stamped))
                        db.getStoryById(story.storyId) ?: stamped
                    }
                    AiNewsResult.Success(saved)
                }
                is AiNewsResult.Failure -> res
            }
        }

    suspend fun testInvestingKey(rawKey: String, isFirstKey: Boolean): AiNewsResult<Int> {
        val today = MarketTextUtils.todayIstDateString()
        val (weekStart, weekEnd) = MarketTextUtils.weekRangeIst(today)
        return when (val res = investingApi.testSpecificKeyCalendar(rawKey, isFirstKey, weekStart, weekEnd)) {
            is AiNewsResult.Success -> {
                withContext(Dispatchers.IO) { db.replaceCalendarRange(weekStart, weekEnd, res.data) }
                AiNewsResult.Success(res.data.size)
            }
            is AiNewsResult.Failure -> res
        }
    }

    suspend fun testTradingViewKey(rawKey: String, isFirstKey: Boolean, activeDccSymbol: String?): AiNewsResult<Pair<String, Int>> {
        val tvSym = TradingViewSymbolMapper.mapToTradingViewSymbol(activeDccSymbol)
            ?: TradingViewSymbolMapper.DEFAULT_TEST_SYMBOL
        return when (val res = tradingViewApi.testSpecificKeyNews(rawKey, isFirstKey, tvSym, activeDccSymbol ?: "EUR_USD")) {
            is AiNewsResult.Success -> {
                withContext(Dispatchers.IO) {
                    db.upsertStories(res.data)
                    db.setFetchMeta("tv_news:$tvSym")
                }
                AiNewsResult.Success(tvSym to res.data.size)
            }
            is AiNewsResult.Failure -> res
        }
    }

    // ---------------- TradingView Hybrid Refreshes ----------------

    suspend fun loadOrFetchTradingViewNews(
        dccSymbol: String?,
        force: Boolean = false,
        page: Int = 1
    ): AiNewsResult<PagedFeedResult<NewsStory>> {
        val tvSymbol = TradingViewSymbolMapper.mapToTradingViewSymbol(dccSymbol)
            ?: return AiNewsResult.Failure(
                ProviderErrorKind.ENDPOINT_UNAVAILABLE,
                "No verified TradingView symbol mapping for ${dccSymbol ?: "this instrument"}."
            )
        return withNonReentrantLock("tv:news:$tvSymbol:$page", "TradingView news refresh already in progress.") {
            val cached = withContext(Dispatchers.IO) { db.getTradingViewNewsForSymbol(tvSymbol, 200) }
            val metaKey = "tv_news:$tvSymbol"
            val lastMs = withContext(Dispatchers.IO) { db.getFetchMeta(metaKey) }
            val fresh = lastMs > 0L && (System.currentTimeMillis() - lastMs) < TV_NEWS_TTL_MS
            if (page == 1 && !force && fresh) {
                return@withNonReentrantLock AiNewsResult.Success(PagedFeedResult(cached, nextPage = 2), fromCache = true)
            }
            when (val res = tradingViewApi.fetchSymbolNews(tvSymbol, dccSymbol, page = page)) {
                is AiNewsResult.Success -> {
                    val saved = withContext(Dispatchers.IO) {
                        db.upsertStories(res.data.first)
                        if (page == 1) db.setFetchMeta(metaKey)
                        db.getTradingViewNewsForSymbol(tvSymbol, 200)
                    }
                    AiNewsResult.Success(PagedFeedResult(saved, res.data.second))
                }
                is AiNewsResult.Failure -> {
                    if (page == 1 && cached.isNotEmpty() && (res.kind == ProviderErrorKind.QUOTA_EXHAUSTED || res.kind == ProviderErrorKind.COOLDOWN_ACTIVE || res.kind == ProviderErrorKind.NETWORK_ERROR)) {
                        AiNewsResult.Success(PagedFeedResult(cached, null), fromCache = true)
                    } else res
                }
            }
        }
    }

    suspend fun loadOrFetchTradingViewIdeas(
        dccSymbol: String?,
        force: Boolean = false,
        page: Int = 1
    ): AiNewsResult<PagedFeedResult<TradingViewIdea>> {
        val tvSymbol = TradingViewSymbolMapper.mapToTradingViewSymbol(dccSymbol)
            ?: return AiNewsResult.Failure(
                ProviderErrorKind.ENDPOINT_UNAVAILABLE,
                "No verified TradingView symbol mapping for ${dccSymbol ?: "this instrument"}."
            )
        return withNonReentrantLock("tv:ideas:$tvSymbol:$page", "TradingView ideas refresh already in progress.") {
            val cached = withContext(Dispatchers.IO) { db.getTradingViewIdeasForSymbol(tvSymbol, 200) }
            val metaKey = "tv_ideas:$tvSymbol"
            val lastMs = withContext(Dispatchers.IO) { db.getFetchMeta(metaKey) }
            val fresh = lastMs > 0L && (System.currentTimeMillis() - lastMs) < TV_IDEAS_TTL_MS
            if (page == 1 && !force && fresh) {
                return@withNonReentrantLock AiNewsResult.Success(PagedFeedResult(cached, nextPage = 2), fromCache = true)
            }
            when (val res = tradingViewApi.fetchSymbolIdeas(tvSymbol, dccSymbol, page = page)) {
                is AiNewsResult.Success -> {
                    val saved = withContext(Dispatchers.IO) {
                        db.upsertTradingViewIdeas(res.data.first)
                        if (page == 1) db.setFetchMeta(metaKey)
                        db.getTradingViewIdeasForSymbol(tvSymbol, 200)
                    }
                    AiNewsResult.Success(PagedFeedResult(saved, res.data.second))
                }
                is AiNewsResult.Failure -> {
                    if (page == 1 && cached.isNotEmpty() && (res.kind == ProviderErrorKind.QUOTA_EXHAUSTED || res.kind == ProviderErrorKind.COOLDOWN_ACTIVE || res.kind == ProviderErrorKind.NETWORK_ERROR)) {
                        AiNewsResult.Success(PagedFeedResult(cached, null), fromCache = true)
                    } else res
                }
            }
        }
    }

    suspend fun fetchTradingViewIdeaDetail(idea: TradingViewIdea): AiNewsResult<TradingViewIdea> =
        withNonReentrantLock("tv:idea_det:${idea.ideaId}", "Loading idea details…") {
            val existing = withContext(Dispatchers.IO) { db.getTradingViewIdeaById(idea.ideaId) }
            if (existing != null && !existing.fullText.isNullOrBlank()) {
                return@withNonReentrantLock AiNewsResult.Success(existing, fromCache = true)
            }
            when (val res = tradingViewApi.fetchIdeaDetails(idea.ideaId, idea.tvSymbol, idea.dccSymbol)) {
                is AiNewsResult.Success -> {
                    val saved = withContext(Dispatchers.IO) {
                        db.upsertTradingViewIdeas(listOf(res.data))
                        db.getTradingViewIdeaById(idea.ideaId) ?: res.data
                    }
                    AiNewsResult.Success(saved)
                }
                is AiNewsResult.Failure -> res
            }
        }

    // ---------------- Gemini & Groq Connection Tests & Gateway Execution ----------------

    suspend fun testGeminiConnection(explicitApiKey: String? = null): AiNewsResult<GeminiCompletion> {
        val modelId: String
        val availableSet: Set<String>
        if (!explicitApiKey.isNullOrBlank()) {
            // Test the exact key clicked without refreshing catalogue using Key #1.
            modelId = resolveActiveGeminiModelIdOrDefault()
            availableSet = emptySet()
        } else {
            val resolved = resolveValidatedModelForRequest()
            if (resolved is AiNewsResult.Success) {
                modelId = resolved.data.first
                availableSet = resolved.data.second
            } else {
                modelId = GeminiModelEligibility.DEFAULT_RECOMMENDED_MODEL_ID
                availableSet = emptySet()
            }
        }
        val startedMs = System.currentTimeMillis()
        val res = geminiApi.testConnection(
            modelId = modelId,
            projectAvailableIds = availableSet,
            explicitApiKey = explicitApiKey
        )
        recordDiagnostic(modelId, res, (System.currentTimeMillis() - startedMs).coerceAtLeast(0L))
        if (res is AiNewsResult.Success) {
            lastUsedGatewayModelId = modelId
            val rid = quotaManager.recordModelRequestStart(modelId, 20)
            quotaManager.recordModelSuccess(modelId, res.data.promptTokens, res.data.candidateTokens, res.data.totalTokens, rid)
        } else if (res is AiNewsResult.Failure) {
            val isLocalBlock = res.kind == ProviderErrorKind.MISSING_KEY ||
                res.kind == ProviderErrorKind.COOLDOWN_ACTIVE ||
                res.kind == ProviderErrorKind.QUOTA_EXHAUSTED ||
                res.kind == ProviderErrorKind.BLOCKED_POLICY
            if (!isLocalBlock) {
                quotaManager.recordModelRequestStart(modelId, 20)
                quotaManager.recordModelFailure(modelId, res.kind, res.message, res.retryAfterMs, suppressCooldown = !explicitApiKey.isNullOrBlank())
            }
        }
        return res
    }

    suspend fun testGroqModels(explicitApiKey: String? = null): AiNewsResult<GroqModelsCheckResult> {
        val res = groqApi.checkModelsAvailability(explicitApiKey = explicitApiKey)
        if (res is AiNewsResult.Success) {
            setGroqVerifiedAvailableModels(res.data.availableTargetModels)
        }
        return res
    }

    suspend fun testGroqCompletion(
        modelId: String = AiGatewayModels.GROQ_GPT_OSS_120B_ID,
        explicitApiKey: String? = null
    ): AiNewsResult<GroqCompletion> {
        val res = groqApi.testCompletion(modelId = modelId, explicitApiKey = explicitApiKey)
        when (res) {
            is AiNewsResult.Success -> {
                lastUsedGatewayModelId = modelId
                quotaManager.recordModelSuccess(modelId, res.data.promptTokens, res.data.completionTokens, res.data.totalTokens, res.data.reservationId)
            }
            is AiNewsResult.Failure -> {
                val isLocalBlock = res.kind == ProviderErrorKind.MISSING_KEY ||
                    res.kind == ProviderErrorKind.COOLDOWN_ACTIVE ||
                    res.kind == ProviderErrorKind.QUOTA_EXHAUSTED
                if (!isLocalBlock) {
                    quotaManager.recordModelFailure(modelId, res.kind, res.message, res.retryAfterMs, suppressCooldown = !explicitApiKey.isNullOrBlank())
                }
            }
        }
        return res
    }

    suspend fun analyzeStory(
        story: NewsStory,
        chartContext: ChartContext?,
        forceRefresh: Boolean = false
    ): AiNewsResult<AiAnalysis> {
        val effectiveCtx = if (autoChartContextEnabled) chartContext else null
        val analysisType = "story_summary"
        val bodyText = story.body.orEmpty()
        val summaryText = story.summary.orEmpty()
        val version = AiContextBuilder.computeContextVersion(
            listOf(
                story.storyId,
                story.headline,
                analysisType,
                "v4_detailed",
                "${bodyText.length}:${bodyText.hashCode()}",
                "${summaryText.length}:${summaryText.hashCode()}",
                effectiveCtx?.symbol.orEmpty()
            )
        )
        if (!forceRefresh) {
            val cached = withContext(Dispatchers.IO) {
                db.findCachedAnalysis(story.storyId, analysisType, version)
            }
            if (cached != null) return AiNewsResult.Success(cached, fromCache = true, modelId = cached.modelId)
        }
        val (prompt, ids) = AiContextBuilder.buildStoryAnalysisPrompt(story, effectiveCtx)
        return runStructuredAnalysis(
            prompt = prompt,
            targetId = story.storyId,
            targetType = "story",
            analysisType = analysisType,
            contextVersion = version,
            allowedSourceIds = ids,
            maxTokens = 4096,
            thinkingMode = GeminiThinkingMode.LOW,
            systemPromptOverride = AiContextBuilder.systemPromptForStructuredJson(),
            taskComplexity = AiTaskComplexity.COMPLEX
        )
    }

    suspend fun explainEvent(
        event: CalendarEvent,
        chartContext: ChartContext?,
        forceRefresh: Boolean = false
    ): AiNewsResult<AiAnalysis> {
        val effectiveCtx = if (autoChartContextEnabled) chartContext else null
        val version = AiContextBuilder.computeContextVersion(
            listOf(
                event.eventId,
                event.actual.orEmpty(),
                event.forecast.orEmpty(),
                event.previous.orEmpty(),
                event.revisedPrevious.orEmpty(),
                effectiveCtx?.symbol.orEmpty()
            )
        )
        if (!forceRefresh) {
            val cached = withContext(Dispatchers.IO) {
                db.findCachedAnalysis(event.eventId, "event_explain", version)
            }
            if (cached != null) return AiNewsResult.Success(cached, fromCache = true, modelId = cached.modelId)
        }
        val (prompt, ids) = AiContextBuilder.buildEventExplainPrompt(event, effectiveCtx)
        return runStructuredAnalysis(
            prompt = prompt,
            targetId = event.eventId,
            targetType = "event",
            analysisType = "event_explain",
            contextVersion = version,
            allowedSourceIds = ids,
            maxTokens = 2400,
            taskComplexity = AiTaskComplexity.COMPLEX
        )
    }

    suspend fun analyzeLatestOverview(
        chartContext: ChartContext?,
        chartSnapshot: ChartSnapshot? = null,
        forceRefresh: Boolean = false
    ): AiNewsResult<AiAnalysis> {
        val effectiveCtx = if (autoChartContextEnabled) chartContext else null
        val effectiveSnapshot = if (autoChartContextEnabled) chartSnapshot else null
        val stories = withContext(Dispatchers.IO) { db.getNewsStories(20) }
        val events = getUpcomingCalendarEvents(6L)
        if (stories.isEmpty() && events.isEmpty() && effectiveSnapshot == null) {
            return AiNewsResult.Failure(
                ProviderErrorKind.UNKNOWN,
                "No cached news, calendar events, or chart snapshot available yet. Refresh News/Calendar or open a loaded chart first."
            )
        }
        val today = MarketTextUtils.todayIstDateString()
        val snapKey = effectiveSnapshot?.let { snap ->
            val maKey = snap.mas.joinToString(",") { "${it.slot}:${it.type}${it.length}@${it.timeframe}" }
            val vpKey = snap.vpLevels?.let { "${it.mode}:${it.poc}:${it.vah}:${it.valueAreaLow}" }.orEmpty()
            val lvlKey = snap.keyLevels.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }
            "${snap.symbol}:${snap.timeframe}:${snap.htfTimeframe.orEmpty()}:${snap.bars.lastOrNull()?.timeSec ?: 0L}:${snap.adx.orEmpty()}:${snap.maBias.orEmpty()}:${snap.vwapBias.orEmpty()}:${snap.tsm.orEmpty()}:${snap.sqz.orEmpty()}:$maKey:$vpKey:$lvlKey"
        }.orEmpty()
        val version = AiContextBuilder.computeContextVersion(
            stories.map {
                "${it.storyId}:${it.headline.hashCode()}:${it.summary.orEmpty().hashCode()}:${it.body.orEmpty().hashCode()}:${it.detailFetchedAtMs ?: 0L}"
            } +
                events.map { "${it.eventId}:${it.actual.orEmpty()}:${it.forecast.orEmpty()}" } +
                listOf(effectiveCtx?.symbol.orEmpty(), snapKey)
        )
        val targetId = "overview_${today}_${effectiveCtx?.symbol ?: "ALL"}"
        if (!forceRefresh) {
            val cached = withContext(Dispatchers.IO) {
                db.findCachedAnalysis(targetId, "batch", version)
            }
            if (cached != null) return AiNewsResult.Success(cached, fromCache = true, modelId = cached.modelId)
        }
        val task = if (effectiveCtx != null) {
            "Analyze the active chart (${effectiveCtx.displayName} / ${effectiveCtx.symbol} · ${effectiveCtx.timeframe}) using the supplied 24h <chart_data> snapshot (window stats, sessions, hourly structure, recent candles, indicators, Volume Profile, DWM AVWAPs, and MAs) alongside relevant macro/news developments and upcoming week calendar events in <untrusted_evidence>. Highlight confluence, conflicts/divergences, key levels, and missing information."
        } else {
            "Synthesize the most important market developments across available chart data, news stories, and upcoming week's economic calendar. Highlight any conflicting claims and missing data."
        }
        val (prompt, ids) = AiContextBuilder.buildContextPrompt(task, stories, events, effectiveCtx, effectiveSnapshot)
        return runStructuredAnalysis(
            prompt = prompt,
            targetId = targetId,
            targetType = "batch",
            analysisType = "batch",
            contextVersion = version,
            allowedSourceIds = ids,
            maxTokens = 4096
        )
    }

    private suspend fun runStructuredAnalysis(
        prompt: String,
        targetId: String,
        targetType: String,
        analysisType: String,
        contextVersion: String,
        allowedSourceIds: Set<String>,
        maxTokens: Int,
        thinkingMode: GeminiThinkingMode = GeminiThinkingMode.LOW,
        systemPromptOverride: String? = null,
        taskComplexity: AiTaskComplexity = AiTaskComplexity.ORDINARY
    ): AiNewsResult<AiAnalysis> {
        val activeGemini = resolveActiveGeminiModelIdOrDefault()
        val catIds = if (keyStore.hasKey(ProviderKeyType.GEMINI)) {
            modelCatalogue.loadCached().models.map { it.id }.toSet()
        } else emptySet()
        val startedMs = System.currentTimeMillis()
        val res = aiGateway.execute(
            request = AiGatewayRequest(
                requestKey = "ai:$analysisType:$targetId",
                systemPrompt = systemPromptOverride ?: AiContextBuilder.systemPromptForStructuredJson(),
                messages = listOf("user" to prompt),
                maxOutputTokens = maxTokens.coerceAtLeast(1024),
                temperature = 0.2,
                thinkingMode = thinkingMode,
                requireStructuredJson = true,
                isAssistantChat = false,
                geminiProjectAvailableIds = catIds,
                activeGeminiModelId = activeGemini,
                taskComplexity = taskComplexity
            ),
            selection = gatewaySelectionMode,
            autoFallbackEnabled = autoFallbackEnabled
        )
        val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
        return when (res) {
            is AiNewsResult.Failure -> {
                if (gatewaySelectionMode == GatewaySelectionMode.GEMINI) {
                    lastGeminiDiagnostic = GeminiDiagnostic(
                        modelId = activeGemini,
                        ok = false,
                        elapsedMs = elapsed,
                        httpCode = res.httpCode,
                        errorKind = res.kind,
                        message = res.message
                    )
                }
                res
            }
            is AiNewsResult.Success -> {
                val c = res.data
                lastUsedGatewayModelId = c.modelId
                if (c.provider == GatewayProvider.GEMINI) {
                    lastGeminiDiagnostic = GeminiDiagnostic(
                        modelId = c.modelId,
                        ok = true,
                        elapsedMs = c.elapsedMs.takeIf { it > 0L } ?: elapsed,
                        promptTokens = c.promptTokens,
                        candidateTokens = c.outputTokens,
                        thoughtTokens = c.thoughtTokens,
                        totalTokens = c.totalTokens,
                        finishReason = c.finishReason,
                        message = "OK"
                    )
                }
                val parsed = GeminiPolicy.parseAnalysis(
                    rawText = c.text,
                    targetId = targetId,
                    targetType = targetType,
                    analysisType = analysisType,
                    contextVersion = contextVersion,
                    modelId = c.modelId,
                    allowedSourceIds = allowedSourceIds
                ).copy(fallbackNotice = c.fallbackNotice)
                withContext(Dispatchers.IO) { db.saveAnalysis(parsed) }
                AiNewsResult.Success(parsed, fromCache = false, modelId = c.modelId)
            }
        }
    }

    // ---------------- Conversational Assistant ----------------

    suspend fun getConversations(): List<AiChatConversation> = withContext(Dispatchers.IO) { db.getConversations(100) }
    suspend fun getMessages(conversationId: String): List<AiChatMessage> = withContext(Dispatchers.IO) { db.getMessagesForConversation(conversationId) }
    suspend fun deleteAnalysis(analysisId: String) = withContext(Dispatchers.IO) { db.deleteAnalysis(analysisId) }
    suspend fun clearAllAnalyses() = withContext(Dispatchers.IO) { db.clearAllAnalyses() }
    suspend fun clearAllConversations() = withContext(Dispatchers.IO) { db.clearAllConversations() }

    suspend fun sendAssistantMessage(
        conversation: AiChatConversation,
        userQuestion: String,
        chartContext: ChartContext?,
        chartSnapshot: ChartSnapshot? = null,
        persistConversationIfMissing: Boolean = false
    ): AiNewsResult<AiChatMessage> {
        val question = userQuestion.trim()
        if (question.isEmpty()) return AiNewsResult.Failure(ProviderErrorKind.UNKNOWN, "Enter a question first.")
        return withNonReentrantLock("assistant:${conversation.conversationId}", "Waiting for the previous response to finish.") {
            val now = System.currentTimeMillis()
            val effectiveCtx = if (autoChartContextEnabled) chartContext else null
            val effectiveSnapshot = if (autoChartContextEnabled) chartSnapshot else null
            val priorMessages = withContext(Dispatchers.IO) { db.getMessagesForConversation(conversation.conversationId) }
            val stories = withContext(Dispatchers.IO) { db.getNewsStories(16) }
            val events = getUpcomingCalendarEvents(6L)
            val (groundedTurn, sourceIds) = AiContextBuilder.buildAssistantTurnPrompt(
                question, stories, events, effectiveCtx, effectiveSnapshot
            )
            val historyPairs = ArrayList<Pair<String, String>>()
            for (m in priorMessages.takeLast(6)) {
                historyPairs.add(m.role to m.content.take(800))
            }
            historyPairs.add("user" to groundedTurn)
            val normalizedHistory = GeminiPolicy.normalizeContentsRoles(historyPairs)
            val activeGemini = resolveActiveGeminiModelIdOrDefault()
            val catIds = if (keyStore.hasKey(ProviderKeyType.GEMINI)) {
                modelCatalogue.loadCached().models.map { it.id }.toSet()
            } else emptySet()
            val startedMs = System.currentTimeMillis()
            val res = aiGateway.execute(
                request = AiGatewayRequest(
                    requestKey = "assistant:${conversation.conversationId}:turn",
                    systemPrompt = AiContextBuilder.systemPromptForAssistant(),
                    messages = normalizedHistory,
                    maxOutputTokens = 4096,
                    temperature = 0.25,
                    thinkingMode = GeminiThinkingMode.LOW,
                    requireStructuredJson = false,
                    isAssistantChat = true,
                    geminiProjectAvailableIds = catIds,
                    activeGeminiModelId = activeGemini
                ),
                selection = gatewaySelectionMode,
                autoFallbackEnabled = autoFallbackEnabled
            )
            val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
            when (res) {
                is AiNewsResult.Failure -> {
                    if (gatewaySelectionMode == GatewaySelectionMode.GEMINI) {
                        lastGeminiDiagnostic = GeminiDiagnostic(
                            modelId = activeGemini,
                            ok = false,
                            elapsedMs = elapsed,
                            httpCode = res.httpCode,
                            errorKind = res.kind,
                            message = res.message
                        )
                    }
                    res
                }
                is AiNewsResult.Success -> {
                    val c = res.data
                    lastUsedGatewayModelId = c.modelId
                    if (c.provider == GatewayProvider.GEMINI) {
                        lastGeminiDiagnostic = GeminiDiagnostic(
                            modelId = c.modelId,
                            ok = true,
                            elapsedMs = c.elapsedMs.takeIf { it > 0L } ?: elapsed,
                            promptTokens = c.promptTokens,
                            candidateTokens = c.outputTokens,
                            thoughtTokens = c.thoughtTokens,
                            totalTokens = c.totalTokens,
                            finishReason = c.finishReason,
                            message = "OK"
                        )
                    }
                    val replyText = MarketTextUtils.sanitizeText(c.text)
                    val matchedIds = AiContextBuilder.matchCitedSourceIds(replyText, sourceIds)
                    val replyTs = System.currentTimeMillis()
                    val userMsg = AiChatMessage(
                        conversationId = conversation.conversationId,
                        messageId = UUID.randomUUID().toString(),
                        role = "user",
                        content = question,
                        timestampMs = now,
                        modelId = null,
                        sourceIds = emptyList()
                    )
                    val assistantMsg = AiChatMessage(
                        conversationId = conversation.conversationId,
                        messageId = UUID.randomUUID().toString(),
                        role = "assistant",
                        content = replyText,
                        timestampMs = replyTs,
                        modelId = c.modelId,
                        sourceIds = matchedIds,
                        fallbackNotice = c.fallbackNotice
                    )
                    withContext(Dispatchers.IO) {
                        val exists = db.conversationExists(conversation.conversationId)
                        if (exists || persistConversationIfMissing) {
                            if (!exists) {
                                db.upsertConversation(
                                    conversation.copy(
                                        title = question.take(48).trim(),
                                        createdAtMs = now,
                                        updatedAtMs = replyTs
                                    )
                                )
                            } else if (priorMessages.isEmpty() && conversation.title == "New Chat") {
                                db.upsertConversation(
                                    conversation.copy(
                                        title = question.take(48).trim(),
                                        updatedAtMs = replyTs
                                    )
                                )
                            }
                            db.appendChatMessage(userMsg)
                            db.appendChatMessage(assistantMsg)
                        }
                    }
                    AiNewsResult.Success(assistantMsg, fromCache = false, modelId = c.modelId)
                }
            }
        }
    }

    companion object {
        private const val SETTINGS_PREFS = "dcc_ai_news_settings"
        private const val KEY_AUTO_CHART_CONTEXT = "auto_chart_context"
        private const val KEY_SNAPSHOT_TF = "chart_snapshot_tf"
        private const val KEY_LAST_TAB = "last_active_tab"
        private const val KEY_LAST_NEWS_SECTION = "last_news_section"
        private const val KEY_LAST_CAL_DATE = "last_cal_date"
        private const val KEY_MODEL_MODE = "gemini_model_mode"
        private const val KEY_SELECTED_MODEL_ID = "gemini_selected_model_id"
        private const val KEY_GATEWAY_SELECTION = "ai_gateway_selection_mode"
        private const val KEY_AUTO_FALLBACK = "ai_gateway_auto_fallback"
        private const val KEY_LAST_GATEWAY_MODEL = "ai_gateway_last_model"
        private const val KEY_ADV_GEMINI_EXPANDED = "gemini_advanced_models_expanded"
        private const val KEY_GROQ_VERIFIED_MODELS = "groq_verified_models"
        private const val META_INV_NEWS = "inv:news"
        private const val META_INV_ANALYSIS = "inv:analysis"
        private const val CALENDAR_TTL_MS = 10L * 60L * 1000L
        private const val EVENT_HISTORY_TTL_MS = 6L * 60L * 60L * 1000L
        private const val NEWS_TTL_MS = 10L * 60L * 1000L
        private const val ANALYSIS_TTL_MS = 15L * 60L * 1000L
        private const val TV_NEWS_TTL_MS = 30L * 60L * 1000L
        private const val TV_IDEAS_TTL_MS = 60L * 60L * 1000L

        @Volatile
        private var instance: AiNewsRepository? = null

        fun getInstance(context: Context): AiNewsRepository {
            return instance ?: synchronized(this) {
                instance ?: AiNewsRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}
