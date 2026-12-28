package com.oanda.litechart.ainews

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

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
 * Unified repository coordinating:
 * - Provider 1: APIHub Forex Factory (calendar + news + story details)
 * - Provider 2: Google Gemini API (Free Tier ONLY)
 * - Centralized QuotaManager
 * - Encrypted SecureKeyStore
 * - Local SQLite cache (AiNewsDatabase)
 * - Prompt-injection-resistant AiContextBuilder
 *
 * Guarantees:
 * - Opening screens reads cached data immediately (zero automatic outbound calls).
 * - Concurrent duplicate refreshes are prevented.
 * - Replacing an API key preserves all cached data, bookmarks, analyses, chat history, and quota counters.
 */
class AiNewsRepository(
    context: Context,
    val keyStore: SecureKeyStore = SecureKeyStore.getInstance(context),
    val quotaManager: QuotaManager = QuotaManager.getInstance(context),
    val db: AiNewsDatabase = AiNewsDatabase.getInstance(context),
    private val forexApi: ForexFactoryApiService = ForexFactoryApiService(keyStore, quotaManager),
    private val geminiApi: GeminiApiService = GeminiApiService(keyStore, quotaManager),
    val modelCatalogue: GeminiModelCatalogue = GeminiModelCatalogue(
        File(context.applicationContext.filesDir, "dcc_ai_gemini_models_cache.json")
    )
) {
    private val settingsPrefs = context.applicationContext.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
    private val inFlightKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val unavailableModelIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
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

    fun getWorkingProjectModels(): List<GeminiFreeModelInfo> {
        return modelCatalogue.loadCached().models.filter {
            it.eligibilityConfirmedFree && it.availableInProject && !unavailableModelIds.contains(it.id)
        }
    }

    fun isModelMarkedUnavailable(modelId: String): Boolean =
        unavailableModelIds.contains(GeminiModelEligibility.normalizeModelId(modelId))

    fun clearUnavailableModels() {
        unavailableModelIds.clear()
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

    fun getSelectedModelInfo(): GeminiFreeModelInfo? {
        val id = selectedIndividualModelId ?: return null
        return modelCatalogue.loadCached().models.firstOrNull { it.id == id }
    }

    /**
     * Active model ID for display/settings, matching Automatic cooldown-aware routing.
     */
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
     * Refreshes Google Gemini project model availability from GET /v1beta/models.
     * Does NOT consume the 40/day AI inference quota.
     */
    suspend fun refreshModelCatalogue(): AiNewsResult<GeminiCatalogueState> =
        withNonReentrantLock("models:gemini_catalogue", "Model catalogue refresh already in progress.") {
            val key = keyStore.getKey(ProviderKeyType.GEMINI)
            val res = modelCatalogue.refreshFromNetwork(key)
            if (res is AiNewsResult.Success) {
                unavailableModelIds.clear()
            }
            res
        }

    /**
     * Validates and returns the model ID + project-available set for an outbound Gemini call.
     * Never silently falls back to a different or paid model!
     */
    private suspend fun resolveValidatedModelForRequest(): AiNewsResult<Pair<String, Set<String>>> {
        var cat = modelCatalogue.loadCached()
        if (cat.models.isEmpty() || modelCatalogue.isStale(cat)) {
            val refreshed = refreshModelCatalogue()
            if (refreshed is AiNewsResult.Success) {
                cat = refreshed.data
            } else if (refreshed is AiNewsResult.Failure && refreshed.kind == ProviderErrorKind.INVALID_KEY) {
                // Fail fast so an invalid API key never wastes an inference call/slot.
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
                ?: GeminiModelEligibility.pickRecommendedFreeModel(cat.models)
            if (picked != null) {
                return AiNewsResult.Success(picked.id to projectFreeIds)
            }
            // If catalogue hasn't been fetched yet, allow only the default verified Free-Tier Flash-Lite model.
            if (cat.lastRefreshedMs <= 0L) {
                return AiNewsResult.Success(GeminiModelEligibility.DEFAULT_RECOMMENDED_MODEL_ID to emptySet())
            }
            return AiNewsResult.Failure(
                ProviderErrorKind.MODEL_UNAVAILABLE,
                "No supported Gemini Flash/Flash-Lite models were found on your Google AI Studio project. Check your project and tap Refresh."
            )
        }

        val chosen = selectedIndividualModelId
            ?: return AiNewsResult.Failure(
                ProviderErrorKind.MODEL_UNAVAILABLE,
                "No Gemini model selected. Pick an active model or switch to Auto in AI Settings."
            )
        if (!GeminiModelEligibility.isVerifiedFreeModelId(chosen)) {
            return AiNewsResult.Failure(
                ProviderErrorKind.BLOCKED_POLICY,
                "Model '$chosen' is not supported in this app configuration."
            )
        }
        if (cat.lastRefreshedMs > 0L && !projectFreeIds.contains(chosen)) {
            return AiNewsResult.Failure(
                ProviderErrorKind.MODEL_UNAVAILABLE,
                "Selected model '$chosen' is unavailable on your project. Pick another active model or switch to Auto in AI Settings."
            )
        }
        return AiNewsResult.Success(chosen to projectFreeIds)
    }

    fun getApiHubMonthlyLimit(): Int = quotaManager.getApiHubState().hardLimit

    fun setApiHubMonthlyLimit(limit: Int): Int = quotaManager.setApiHubMonthlyLimit(limit)

    fun getGeminiDailyLimit(): Int = quotaManager.getGeminiState().configuredLimit

    fun setGeminiDailyLimit(limit: Int): Int = quotaManager.setGeminiDailyLimit(limit)

    fun isGeminiProviderEnforced(): Boolean = quotaManager.isGeminiProviderEnforced()

    fun setGeminiProviderEnforced(enabled: Boolean) = quotaManager.setGeminiProviderEnforced(enabled)

    fun saveApiKey(type: ProviderKeyType, rawKey: String): Boolean {
        val cleaned = rawKey.trim()
        val previous = if (type == ProviderKeyType.GEMINI) keyStore.getKey(type) else null
        // Explicitly does NOT reset quota counters, does NOT wipe cache, does NOT auto-fetch.
        val ok = keyStore.saveKey(type, cleaned)
        // If Gemini key changed to a different project/key, clear cached project model list.
        if (ok && type == ProviderKeyType.GEMINI && previous != cleaned) {
            modelCatalogue.clearCache()
            unavailableModelIds.clear()
            lastGeminiDiagnostic = null
        }
        return ok
    }

    fun removeApiKey(type: ProviderKeyType) {
        keyStore.removeKey(type)
        if (type == ProviderKeyType.GEMINI) {
            modelCatalogue.clearCache()
            unavailableModelIds.clear()
            lastGeminiDiagnostic = null
        }
    }

    suspend fun getCacheCounts(): Triple<Int, Int, Int> = withContext(Dispatchers.IO) {
        db.getCacheCounts()
    }

    fun clearCachedContent(includeBookmarks: Boolean = false) {
        db.clearCachedContent(includeBookmarks)
        settingsPrefs.edit().remove(KEY_LAST_NEWS_LIST_FETCH_MS).apply()
    }

    // ---------------- Cached Reads (Zero quota cost) ----------------

    suspend fun getCachedCalendarForDate(dateStr: String): List<CalendarEvent> = withContext(Dispatchers.IO) {
        db.getCalendarForDate(dateStr)
    }

    suspend fun getUpcomingCalendarEvents(daysAhead: Long = 6L): List<CalendarEvent> = withContext(Dispatchers.IO) {
        val today = java.time.LocalDate.now(ForexFactoryParser.IST_ZONE)
        db.getCalendarForDateRange(today.toString(), today.plusDays(daysAhead.coerceAtLeast(0L)).toString())
    }

    suspend fun getCachedCalendarFetchMs(dateStr: String): Long = withContext(Dispatchers.IO) {
        db.getLastCalendarFetchMs(dateStr)
    }

    suspend fun getLastCalendarFetchMs(): Long = withContext(Dispatchers.IO) {
        db.getLastCalendarFetchMs(ForexFactoryParser.todayIstDateString())
    }

    suspend fun getCachedNewsStories(): List<NewsStory> = withContext(Dispatchers.IO) {
        db.getNewsStories(200)
    }

    suspend fun getLastNewsFetchMs(): Long = withContext(Dispatchers.IO) {
        val listTs = settingsPrefs.getLong(KEY_LAST_NEWS_LIST_FETCH_MS, 0L)
        if (listTs > 0L) listTs else db.getLastNewsFetchMs()
    }

    suspend fun getRecentAnalyses(): List<AiAnalysis> = withContext(Dispatchers.IO) {
        db.getRecentAnalyses(50)
    }

    suspend fun toggleBookmark(storyId: String, bookmarked: Boolean) = withContext(Dispatchers.IO) {
        db.setBookmarked(storyId, bookmarked)
    }

    // ---------------- APIHub Refreshes (Quota-gated, deduplicated) ----------------

    /**
     * Fetches the entire Monday..Sunday (IST) week covering [dateStr] in a SINGLE APIHub request
     * and caches all 7 days (including empty weekends/holidays) in SQLite.
     */
    suspend fun refreshCalendarForDate(dateStr: String, force: Boolean = false): AiNewsResult<List<CalendarEvent>> {
        val (weekStart, weekEnd) = ForexFactoryParser.weekRangeIst(dateStr)
        return withNonReentrantLock("calendar:week:$weekStart", "Calendar week refresh already in progress.") {
            val cached = withContext(Dispatchers.IO) { db.getCalendarForDate(dateStr) }
            val lastMs = withContext(Dispatchers.IO) { db.getLastCalendarFetchMs(dateStr) }
            val ageMs = System.currentTimeMillis() - lastMs
            if (!force && lastMs > 0L && ageMs < CALENDAR_REFRESH_COOLDOWN_MS) {
                return@withNonReentrantLock AiNewsResult.Success(cached, fromCache = true)
            }
            when (val res = forexApi.fetchCalendarEvents(weekStart, weekEnd)) {
                is AiNewsResult.Success -> {
                    val dayEvents = withContext(Dispatchers.IO) {
                        db.replaceCalendarRange(weekStart, weekEnd, res.data)
                        db.getCalendarForDate(dateStr)
                    }
                    AiNewsResult.Success(dayEvents)
                }
                is AiNewsResult.Failure -> res
            }
        }
    }

    suspend fun refreshNewsStories(force: Boolean = false): AiNewsResult<List<NewsStory>> =
        withNonReentrantLock("news:stories", "News refresh already in progress.") {
            val cached = withContext(Dispatchers.IO) { db.getNewsStories(200) }
            val lastMs = getLastNewsFetchMs()
            val ageMs = System.currentTimeMillis() - lastMs
            if (!force && cached.isNotEmpty() && lastMs > 0L && ageMs < NEWS_REFRESH_COOLDOWN_MS) {
                return@withNonReentrantLock AiNewsResult.Success(cached, fromCache = true)
            }
            when (val res = forexApi.fetchNewsStories()) {
                is AiNewsResult.Success -> {
                    val now = System.currentTimeMillis()
                    val merged = withContext(Dispatchers.IO) {
                        db.upsertStories(res.data)
                        settingsPrefs.edit().putLong(KEY_LAST_NEWS_LIST_FETCH_MS, now).apply()
                        db.getNewsStories(200)
                    }
                    AiNewsResult.Success(merged)
                }
                is AiNewsResult.Failure -> res
            }
        }

    suspend fun fetchStoryDetail(storyId: String): AiNewsResult<NewsStory> =
        withNonReentrantLock("news:story:$storyId", "Already loading story details.") {
            val existing = withContext(Dispatchers.IO) { db.getStoryById(storyId) }
            if (existing != null && ForexFactoryParser.hasStoryDetail(existing)) {
                return@withNonReentrantLock AiNewsResult.Success(existing, fromCache = true)
            }
            when (val res = forexApi.fetchStoryDetail(storyId)) {
                is AiNewsResult.Success -> {
                    val stamped = res.data.copy(detailFetchedAtMs = System.currentTimeMillis())
                    val saved = withContext(Dispatchers.IO) {
                        db.upsertStories(listOf(stamped))
                        db.getStoryById(storyId) ?: stamped
                    }
                    AiNewsResult.Success(saved)
                }
                is AiNewsResult.Failure -> res
            }
        }

    suspend fun testApiHubConnection(): AiNewsResult<Int> {
        val today = ForexFactoryParser.todayIstDateString()
        val (weekStart, weekEnd) = ForexFactoryParser.weekRangeIst(today)
        return when (val res = forexApi.fetchCalendarEvents(weekStart, weekEnd)) {
            is AiNewsResult.Success -> {
                // Warm the full week's local calendar cache using the exact same 1 credit test call.
                withContext(Dispatchers.IO) { db.replaceCalendarRange(weekStart, weekEnd, res.data) }
                AiNewsResult.Success(res.data.size)
            }
            is AiNewsResult.Failure -> res
        }
    }

    suspend fun testGeminiConnection(): AiNewsResult<GeminiCompletion> {
        val resolved = resolveValidatedModelForRequest()
        if (resolved is AiNewsResult.Failure) return resolved
        val (modelId, availableSet) = (resolved as AiNewsResult.Success).data
        val startedMs = System.currentTimeMillis()
        val res = geminiApi.testConnection(modelId = modelId, projectAvailableIds = availableSet)
        recordDiagnostic(modelId, res, (System.currentTimeMillis() - startedMs).coerceAtLeast(0L))
        return res
    }

    // ---------------- AI Intelligence (Strictly free-only, cached) ----------------

    suspend fun analyzeStory(
        story: NewsStory,
        chartContext: ChartContext?,
        detailed: Boolean = false,
        forceRefresh: Boolean = false
    ): AiNewsResult<AiAnalysis> {
        val effectiveCtx = if (autoChartContextEnabled) chartContext else null
        val analysisType = if (detailed) "story_detailed" else "story_summary"
        val bodyText = story.body.orEmpty()
        val summaryText = story.summary.orEmpty()
        val version = AiContextBuilder.computeContextVersion(
            listOf(
                story.storyId,
                story.headline,
                analysisType,
                "v2",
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
        val (prompt, ids) = AiContextBuilder.buildStoryAnalysisPrompt(story, effectiveCtx, detailed = detailed)
        return runStructuredAnalysis(
            prompt = prompt,
            targetId = story.storyId,
            targetType = "story",
            analysisType = analysisType,
            contextVersion = version,
            allowedSourceIds = ids,
            maxTokens = if (detailed) 4096 else 1024,
            thinkingMode = if (detailed) GeminiThinkingMode.LOW else GeminiThinkingMode.MINIMAL,
            systemPromptOverride = if (detailed) AiContextBuilder.systemPromptForStructured() else AiContextBuilder.systemPromptForShortSummary()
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
            maxTokens = 2400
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
        val today = ForexFactoryParser.todayIstDateString()
        // Key Insights cache by bar/indicator/MA state (not tick-level lastPrice) so live ticks don't bust cache every second.
        val snapKey = effectiveSnapshot?.let { snap ->
            val maKey = snap.mas.joinToString(",") { "${it.slot}:${it.type}${it.length}@${it.timeframe}" }
            "${snap.symbol}:${snap.timeframe}:${snap.bars.lastOrNull()?.timeSec ?: 0L}:${snap.adx.orEmpty()}:${snap.maBias.orEmpty()}:${snap.vwapBias.orEmpty()}:${snap.tsm.orEmpty()}:${snap.sqz.orEmpty()}:$maKey"
        }.orEmpty()
        val version = AiContextBuilder.computeContextVersion(
            stories.map {
                "${it.storyId}:${it.headline.hashCode()}:${it.summary.orEmpty().hashCode()}:${it.body.orEmpty().hashCode()}:${it.detailFetchedAtMs ?: 0L}"
            } +
                events.map { "${it.eventId}:${it.actual.orEmpty()}" } +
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
            "Analyze the active chart (${effectiveCtx.displayName} / ${effectiveCtx.symbol} · ${effectiveCtx.timeframe}) using the supplied 24h <chart_data> snapshot (window stats, sessions, hourly structure, recent candles, indicators, and MAs) alongside relevant macro/news developments and upcoming week calendar events in <untrusted_evidence>. Highlight confluence, conflicts/divergences, key levels, and missing information."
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
        systemPromptOverride: String? = null
    ): AiNewsResult<AiAnalysis> =
        withNonReentrantLock("ai:$analysisType:$targetId", "AI analysis already in progress.") {
            val resolved = resolveValidatedModelForRequest()
            if (resolved is AiNewsResult.Failure) return@withNonReentrantLock resolved
            val (modelId, availableSet) = (resolved as AiNewsResult.Success).data
            val startedMs = System.currentTimeMillis()
            val res = geminiApi.generate(
                systemPrompt = systemPromptOverride ?: AiContextBuilder.systemPromptForStructured(),
                messages = listOf("user" to prompt),
                modelId = modelId,
                projectAvailableIds = availableSet,
                maxOutputTokens = maxTokens.coerceAtLeast(1024),
                temperature = 0.2,
                thinkingMode = thinkingMode
            )
            recordDiagnostic(modelId, res, (System.currentTimeMillis() - startedMs).coerceAtLeast(0L))
            when (res) {
                is AiNewsResult.Failure -> res
                is AiNewsResult.Success -> {
                    val analysis = GeminiPolicy.parseAnalysis(
                        rawText = res.data.text,
                        targetId = targetId,
                        targetType = targetType,
                        analysisType = analysisType,
                        contextVersion = contextVersion,
                        modelId = res.data.modelId,
                        allowedSourceIds = allowedSourceIds
                    )
                    withContext(Dispatchers.IO) { db.saveAnalysis(analysis) }
                    AiNewsResult.Success(analysis, fromCache = false, modelId = res.data.modelId)
                }
            }
        }

    // ---------------- Conversational Assistant ----------------

    suspend fun getConversations(): List<AiChatConversation> = withContext(Dispatchers.IO) {
        db.getConversations(100)
    }

    suspend fun getMessages(conversationId: String): List<AiChatMessage> = withContext(Dispatchers.IO) {
        db.getMessagesForConversation(conversationId)
    }

    suspend fun createConversation(chartContext: ChartContext?, title: String = "New Chat"): AiChatConversation =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val conv = AiChatConversation(
                conversationId = UUID.randomUUID().toString(),
                title = title,
                createdAtMs = now,
                updatedAtMs = now,
                chartSymbol = chartContext?.symbol,
                chartTimeframe = chartContext?.timeframe
            )
            db.upsertConversation(conv)
            conv
        }

    suspend fun deleteAnalysis(analysisId: String) = withContext(Dispatchers.IO) {
        db.deleteAnalysis(analysisId)
    }

    suspend fun clearAllAnalyses() = withContext(Dispatchers.IO) {
        db.clearAllAnalyses()
    }

    suspend fun clearAllConversations() = withContext(Dispatchers.IO) {
        db.clearAllConversations()
    }

    suspend fun sendAssistantMessage(
        conversation: AiChatConversation,
        userQuestion: String,
        chartContext: ChartContext?,
        chartSnapshot: ChartSnapshot? = null,
        persistConversationIfMissing: Boolean = false
    ): AiNewsResult<AiChatMessage> {
        val question = userQuestion.trim()
        if (question.isEmpty()) {
            return AiNewsResult.Failure(ProviderErrorKind.UNKNOWN, "Enter a question first.")
        }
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

            val resolved = resolveValidatedModelForRequest()
            if (resolved is AiNewsResult.Failure) return@withNonReentrantLock resolved
            val (modelId, availableSet) = (resolved as AiNewsResult.Success).data
            val startedMs = System.currentTimeMillis()
            val res = geminiApi.generate(
                systemPrompt = AiContextBuilder.systemPromptForAssistant(),
                messages = normalizedHistory,
                modelId = modelId,
                projectAvailableIds = availableSet,
                maxOutputTokens = 4096,
                temperature = 0.25,
                thinkingMode = GeminiThinkingMode.LOW
            )
            recordDiagnostic(modelId, res, (System.currentTimeMillis() - startedMs).coerceAtLeast(0L))
            when (res) {
                is AiNewsResult.Failure -> res
                is AiNewsResult.Success -> {
                    val replyText = ForexFactoryParser.sanitizeText(res.data.text)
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
                        modelId = res.data.modelId,
                        sourceIds = matchedIds
                    )
                    // Persist only on success. Create new conversation lazily on first successful reply
                    // so failed sends never leave empty "New Chat" rows behind.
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
                    AiNewsResult.Success(assistantMsg, fromCache = false, modelId = res.data.modelId)
                }
            }
        }
    }

    companion object {
        private const val SETTINGS_PREFS = "dcc_ai_news_settings"
        private const val KEY_AUTO_CHART_CONTEXT = "auto_chart_context"
        private const val KEY_MODEL_MODE = "gemini_model_mode"
        private const val KEY_SELECTED_MODEL_ID = "gemini_selected_model_id"
        private const val KEY_LAST_NEWS_LIST_FETCH_MS = "last_news_list_fetch_ms"
        private const val CALENDAR_REFRESH_COOLDOWN_MS = 10L * 60L * 1000L
        private const val NEWS_REFRESH_COOLDOWN_MS = 5L * 60L * 1000L

        @Volatile
        private var instance: AiNewsRepository? = null

        fun getInstance(context: Context): AiNewsRepository {
            return instance ?: synchronized(this) {
                instance ?: AiNewsRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}
