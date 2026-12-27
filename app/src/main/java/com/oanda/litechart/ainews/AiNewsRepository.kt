package com.oanda.litechart.ainews

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Unified repository coordinating:
 * - Provider 1: APIHub Forex Factory (calendar + news + story details)
 * - Provider 2: OpenRouter (openrouter/free ONLY)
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
    private val openRouterApi: OpenRouterApiService = OpenRouterApiService(keyStore, quotaManager)
) {
    private val settingsPrefs = context.applicationContext.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
    private val inFlightLocks = ConcurrentHashMap<String, Mutex>()

    private fun lockFor(key: String): Mutex = inFlightLocks.computeIfAbsent(key) { Mutex() }

    // ---------------- Settings Flags ----------------

    var autoChartContextEnabled: Boolean
        get() = settingsPrefs.getBoolean(KEY_AUTO_CHART_CONTEXT, true)
        set(value) { settingsPrefs.edit().putBoolean(KEY_AUTO_CHART_CONTEXT, value).apply() }

    fun getOpenRouterDailyLimit(): Int = quotaManager.getOpenRouterState().configuredLimit

    fun setOpenRouterDailyLimit(limit: Int): Int = quotaManager.setOpenRouterDailyLimit(limit)

    fun saveApiKey(type: ProviderKeyType, rawKey: String): Boolean {
        // Explicitly does NOT reset quota counters, does NOT wipe cache, does NOT auto-fetch.
        return keyStore.saveKey(type, rawKey)
    }

    fun removeApiKey(type: ProviderKeyType) {
        keyStore.removeKey(type)
    }

    fun clearCachedContent(includeBookmarks: Boolean = false) {
        db.clearCachedContent(includeBookmarks)
    }

    // ---------------- Cached Reads (Zero quota cost) ----------------

    suspend fun getCachedTodayCalendar(): List<CalendarEvent> = withContext(Dispatchers.IO) {
        db.getCalendarForDate(ForexFactoryParser.todayIstDateString())
    }

    suspend fun getLastCalendarFetchMs(): Long = withContext(Dispatchers.IO) {
        db.getLastCalendarFetchMs(ForexFactoryParser.todayIstDateString())
    }

    suspend fun getCachedNewsStories(): List<NewsStory> = withContext(Dispatchers.IO) {
        db.getNewsStories(200)
    }

    suspend fun getLastNewsFetchMs(): Long = withContext(Dispatchers.IO) {
        db.getLastNewsFetchMs()
    }

    suspend fun getRecentAnalyses(): List<AiAnalysis> = withContext(Dispatchers.IO) {
        db.getRecentAnalyses(50)
    }

    suspend fun getCachedTodayBriefing(): AiAnalysis? = withContext(Dispatchers.IO) {
        db.getLatestBriefing(ForexFactoryParser.todayIstDateString())
    }

    suspend fun toggleBookmark(storyId: String, bookmarked: Boolean) = withContext(Dispatchers.IO) {
        db.setBookmarked(storyId, bookmarked)
    }

    // ---------------- APIHub Refreshes (Quota-gated, deduplicated) ----------------

    suspend fun refreshTodayCalendar(force: Boolean = false): AiNewsResult<List<CalendarEvent>> {
        val today = ForexFactoryParser.todayIstDateString()
        val mutex = lockFor("calendar:$today")
        if (!mutex.tryLock()) {
            return AiNewsResult.Failure(ProviderErrorKind.COOLDOWN_ACTIVE, "Calendar refresh already in progress.")
        }
        return try {
            val cached = withContext(Dispatchers.IO) { db.getCalendarForDate(today) }
            val lastMs = withContext(Dispatchers.IO) { db.getLastCalendarFetchMs(today) }
            val ageMs = System.currentTimeMillis() - lastMs
            if (!force && cached.isNotEmpty() && lastMs > 0L && ageMs < CALENDAR_REFRESH_COOLDOWN_MS) {
                return AiNewsResult.Success(cached, fromCache = true)
            }
            when (val res = forexApi.fetchCalendarEvents(today, today)) {
                is AiNewsResult.Success -> {
                    withContext(Dispatchers.IO) { db.replaceCalendarForDate(today, res.data) }
                    res
                }
                is AiNewsResult.Failure -> res
            }
        } finally {
            mutex.unlock()
        }
    }

    suspend fun refreshNewsStories(force: Boolean = false): AiNewsResult<List<NewsStory>> {
        val mutex = lockFor("news:stories")
        if (!mutex.tryLock()) {
            return AiNewsResult.Failure(ProviderErrorKind.COOLDOWN_ACTIVE, "News refresh already in progress.")
        }
        return try {
            val cached = withContext(Dispatchers.IO) { db.getNewsStories(200) }
            val lastMs = withContext(Dispatchers.IO) { db.getLastNewsFetchMs() }
            val ageMs = System.currentTimeMillis() - lastMs
            if (!force && cached.isNotEmpty() && lastMs > 0L && ageMs < NEWS_REFRESH_COOLDOWN_MS) {
                return AiNewsResult.Success(cached, fromCache = true)
            }
            when (val res = forexApi.fetchNewsStories()) {
                is AiNewsResult.Success -> {
                    val merged = withContext(Dispatchers.IO) {
                        db.upsertStories(res.data)
                        db.getNewsStories(200)
                    }
                    AiNewsResult.Success(merged)
                }
                is AiNewsResult.Failure -> res
            }
        } finally {
            mutex.unlock()
        }
    }

    suspend fun fetchStoryDetail(storyId: String): AiNewsResult<NewsStory> {
        val mutex = lockFor("news:story:$storyId")
        if (!mutex.tryLock()) {
            return AiNewsResult.Failure(ProviderErrorKind.COOLDOWN_ACTIVE, "Already loading story details.")
        }
        return try {
            val existing = withContext(Dispatchers.IO) { db.getStoryById(storyId) }
            if (existing != null && !existing.body.isNullOrBlank() && existing.body.length > 220) {
                return AiNewsResult.Success(existing, fromCache = true)
            }
            when (val res = forexApi.fetchStoryDetail(storyId)) {
                is AiNewsResult.Success -> {
                    val saved = withContext(Dispatchers.IO) {
                        db.upsertStories(listOf(res.data))
                        db.getStoryById(storyId) ?: res.data
                    }
                    AiNewsResult.Success(saved)
                }
                is AiNewsResult.Failure -> res
            }
        } finally {
            mutex.unlock()
        }
    }

    suspend fun testApiHubConnection(): AiNewsResult<Int> = forexApi.testConnection()

    suspend fun testOpenRouterConnection(): AiNewsResult<OpenRouterCompletion> = openRouterApi.testConnection()

    // ---------------- AI Intelligence (Strictly openrouter/free, cached) ----------------

    suspend fun analyzeStory(
        story: NewsStory,
        chartContext: ChartContext?,
        forceRefresh: Boolean = false
    ): AiNewsResult<AiAnalysis> {
        val effectiveCtx = if (autoChartContextEnabled) chartContext else null
        val version = AiContextBuilder.computeContextVersion(
            listOf(
                story.storyId,
                story.headline,
                story.body.orEmpty().take(300),
                story.summary.orEmpty().take(300),
                effectiveCtx?.symbol.orEmpty()
            )
        )
        if (!forceRefresh) {
            val cached = withContext(Dispatchers.IO) {
                db.findCachedAnalysis(story.storyId, "story_summary", version)
            }
            if (cached != null) return AiNewsResult.Success(cached, fromCache = true, modelId = cached.modelId)
        }
        val (prompt, ids) = AiContextBuilder.buildStoryAnalysisPrompt(story, effectiveCtx)
        return runStructuredAnalysis(
            prompt = prompt,
            targetId = story.storyId,
            targetType = "story",
            analysisType = "story_summary",
            contextVersion = version,
            allowedSourceIds = ids,
            maxTokens = 950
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
            maxTokens = 900
        )
    }

    suspend fun analyzeLatestOverview(
        chartContext: ChartContext?,
        forceRefresh: Boolean = false
    ): AiNewsResult<AiAnalysis> {
        val effectiveCtx = if (autoChartContextEnabled) chartContext else null
        val stories = withContext(Dispatchers.IO) { db.getNewsStories(20) }
        val events = withContext(Dispatchers.IO) { db.getCalendarForDate(ForexFactoryParser.todayIstDateString()) }
        if (stories.isEmpty() && events.isEmpty()) {
            return AiNewsResult.Failure(
                ProviderErrorKind.UNKNOWN,
                "No cached news or calendar events yet. Refresh News or Calendar first so AI analysis is grounded in real data."
            )
        }
        val today = ForexFactoryParser.todayIstDateString()
        val version = AiContextBuilder.computeContextVersion(
            stories.map { "${it.storyId}:${it.headline.hashCode()}" } +
                events.map { "${it.eventId}:${it.actual.orEmpty()}" } +
                listOf(effectiveCtx?.symbol.orEmpty())
        )
        val targetId = "overview_${today}_${effectiveCtx?.symbol ?: "ALL"}"
        if (!forceRefresh) {
            val cached = withContext(Dispatchers.IO) {
                db.findCachedAnalysis(targetId, "batch", version)
            }
            if (cached != null) return AiNewsResult.Success(cached, fromCache = true, modelId = cached.modelId)
        }
        val task = if (effectiveCtx != null) {
            "Synthesize the most important developments relevant to ${effectiveCtx.displayName} (${effectiveCtx.symbol}), highlight conflicts if any, and note what information is missing."
        } else {
            "Synthesize the most important market developments across available news stories and today's economic calendar. Highlight any conflicting claims and missing data."
        }
        val (prompt, ids) = AiContextBuilder.buildBatchOrBriefingPrompt(task, stories, events, effectiveCtx)
        return runStructuredAnalysis(
            prompt = prompt,
            targetId = targetId,
            targetType = "batch",
            analysisType = "batch",
            contextVersion = version,
            allowedSourceIds = ids,
            maxTokens = 1100
        )
    }

    suspend fun generateDailyBriefing(
        chartContext: ChartContext?,
        forceRefresh: Boolean = false
    ): AiNewsResult<AiAnalysis> {
        val today = ForexFactoryParser.todayIstDateString()
        if (!forceRefresh) {
            val existing = withContext(Dispatchers.IO) { db.getLatestBriefing(today) }
            if (existing != null) return AiNewsResult.Success(existing, fromCache = true, modelId = existing.modelId)
        }
        val effectiveCtx = if (autoChartContextEnabled) chartContext else null
        val stories = withContext(Dispatchers.IO) { db.getNewsStories(25) }
        val events = withContext(Dispatchers.IO) { db.getCalendarForDate(today) }
        if (stories.isEmpty() && events.isEmpty()) {
            return AiNewsResult.Failure(
                ProviderErrorKind.UNKNOWN,
                "No cached news or calendar events for today ($today). Refresh News or Calendar first to generate a grounded briefing."
            )
        }
        val version = AiContextBuilder.computeContextVersion(
            listOf("briefing", today) +
                stories.map { it.storyId } +
                events.map { "${it.eventId}:${it.actual.orEmpty()}" }
        )
        val (prompt, ids) = AiContextBuilder.buildBatchOrBriefingPrompt(
            title = "Produce a Daily Market Briefing for $today (Asia/Kolkata). Cover ONLY themes supported by the evidence below: important stories, major currency developments, high-impact upcoming/released events, and Gold/indices/crypto ONLY when supported by evidence.",
            stories = stories,
            events = events,
            chartContext = effectiveCtx
        )
        return runStructuredAnalysis(
            prompt = prompt,
            targetId = today,
            targetType = "briefing",
            analysisType = "briefing",
            contextVersion = version,
            allowedSourceIds = ids,
            maxTokens = 1200
        )
    }

    private suspend fun runStructuredAnalysis(
        prompt: String,
        targetId: String,
        targetType: String,
        analysisType: String,
        contextVersion: String,
        allowedSourceIds: Set<String>,
        maxTokens: Int
    ): AiNewsResult<AiAnalysis> {
        val mutex = lockFor("ai:$analysisType:$targetId")
        if (!mutex.tryLock()) {
            return AiNewsResult.Failure(ProviderErrorKind.COOLDOWN_ACTIVE, "AI analysis already in progress.")
        }
        return try {
            when (val res = openRouterApi.complete(
                systemPrompt = AiContextBuilder.systemPromptForStructured(),
                messages = listOf("user" to prompt),
                maxTokens = maxTokens,
                temperature = 0.2
            )) {
                is AiNewsResult.Failure -> res
                is AiNewsResult.Success -> {
                    val analysis = OpenRouterPolicy.parseStructuredAnalysis(
                        rawText = res.data.text,
                        targetId = targetId,
                        targetType = targetType,
                        analysisType = analysisType,
                        contextVersion = contextVersion,
                        modelId = res.data.returnedModelId,
                        allowedSourceIds = allowedSourceIds
                    )
                    withContext(Dispatchers.IO) { db.saveAnalysis(analysis) }
                    AiNewsResult.Success(analysis, fromCache = false, modelId = res.data.returnedModelId)
                }
            }
        } finally {
            mutex.unlock()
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

    suspend fun deleteConversation(conversationId: String) = withContext(Dispatchers.IO) {
        db.deleteConversation(conversationId)
    }

    suspend fun clearAllConversations() = withContext(Dispatchers.IO) {
        db.clearAllConversations()
    }

    suspend fun sendAssistantMessage(
        conversation: AiChatConversation,
        userQuestion: String,
        chartContext: ChartContext?
    ): AiNewsResult<AiChatMessage> {
        val question = userQuestion.trim()
        if (question.isEmpty()) {
            return AiNewsResult.Failure(ProviderErrorKind.UNKNOWN, "Enter a question first.")
        }
        val mutex = lockFor("assistant:${conversation.conversationId}")
        if (!mutex.tryLock()) {
            return AiNewsResult.Failure(ProviderErrorKind.COOLDOWN_ACTIVE, "Waiting for the previous response to finish.")
        }
        return try {
            val now = System.currentTimeMillis()
            val effectiveCtx = if (autoChartContextEnabled) chartContext else null
            val priorMessages = withContext(Dispatchers.IO) { db.getMessagesForConversation(conversation.conversationId) }
            val userMsg = AiChatMessage(
                conversationId = conversation.conversationId,
                messageId = UUID.randomUUID().toString(),
                role = "user",
                content = question,
                timestampMs = now,
                modelId = null,
                sourceIds = emptyList()
            )
            withContext(Dispatchers.IO) {
                db.appendChatMessage(userMsg)
                if (priorMessages.isEmpty() && conversation.title == "New Chat") {
                    db.upsertConversation(
                        conversation.copy(
                            title = question.take(48).trim(),
                            updatedAtMs = now
                        )
                    )
                }
            }

            val stories = withContext(Dispatchers.IO) { db.getNewsStories(16) }
            val events = withContext(Dispatchers.IO) { db.getCalendarForDate(ForexFactoryParser.todayIstDateString()) }
            val (groundedTurn, sourceIds) = AiContextBuilder.buildAssistantTurnPrompt(question, stories, events, effectiveCtx)

            val historyPairs = ArrayList<Pair<String, String>>()
            for (m in priorMessages.takeLast(6)) {
                historyPairs.add(m.role to m.content.take(800))
            }
            historyPairs.add("user" to groundedTurn)

            when (val res = openRouterApi.complete(
                systemPrompt = AiContextBuilder.systemPromptForAssistant(),
                messages = historyPairs,
                maxTokens = 950,
                temperature = 0.25
            )) {
                is AiNewsResult.Failure -> res
                is AiNewsResult.Success -> {
                    val replyText = ForexFactoryParser.sanitizeText(res.data.text)
                    val matchedIds = sourceIds.filter { replyText.contains(it) }
                    val assistantMsg = AiChatMessage(
                        conversationId = conversation.conversationId,
                        messageId = UUID.randomUUID().toString(),
                        role = "assistant",
                        content = replyText,
                        timestampMs = System.currentTimeMillis(),
                        modelId = res.data.returnedModelId,
                        sourceIds = matchedIds
                    )
                    withContext(Dispatchers.IO) { db.appendChatMessage(assistantMsg) }
                    AiNewsResult.Success(assistantMsg, fromCache = false, modelId = res.data.returnedModelId)
                }
            }
        } finally {
            mutex.unlock()
        }
    }

    companion object {
        private const val SETTINGS_PREFS = "dcc_ai_news_settings"
        private const val KEY_AUTO_CHART_CONTEXT = "auto_chart_context"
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
