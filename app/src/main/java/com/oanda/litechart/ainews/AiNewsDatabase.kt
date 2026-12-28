package com.oanda.litechart.ainews

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray

/**
 * Local SQLite persistence for the Market AI module.
 * Isolated from existing app SharedPreferences and candle history files.
 * Never stores API keys or authorization secrets.
 */
class AiNewsDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE calendar_events (
                event_id TEXT NOT NULL,
                cache_date TEXT NOT NULL,
                indicator_id TEXT,
                name TEXT NOT NULL,
                title TEXT NOT NULL,
                currency TEXT NOT NULL,
                impact TEXT NOT NULL,
                raw_impact TEXT NOT NULL,
                event_date TEXT NOT NULL,
                event_time TEXT,
                datetime_iso TEXT,
                epoch_ms INTEGER,
                time_label TEXT NOT NULL,
                is_all_day INTEGER NOT NULL,
                actual TEXT,
                forecast TEXT,
                previous TEXT,
                revised_previous TEXT,
                actual_vs_forecast TEXT,
                revision_direction TEXT,
                notice TEXT,
                history_available INTEGER,
                retrieved_at_ms INTEGER NOT NULL,
                PRIMARY KEY (event_id, cache_date)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_cal_cache_date ON calendar_events(cache_date)")

        db.execSQL(
            """
            CREATE TABLE calendar_fetch_meta (
                cache_date TEXT PRIMARY KEY,
                fetched_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE news_stories (
                story_id TEXT PRIMARY KEY,
                headline TEXT NOT NULL,
                summary TEXT,
                body TEXT,
                source TEXT,
                published_at_iso TEXT,
                published_at_ms INTEGER,
                article_url TEXT,
                currency TEXT,
                categories_json TEXT NOT NULL,
                impact TEXT,
                comment_count INTEGER,
                retrieved_at_ms INTEGER NOT NULL,
                detail_fetched_at_ms INTEGER
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_news_published ON news_stories(published_at_ms DESC)")

        db.execSQL(
            """
            CREATE TABLE news_bookmarks (
                story_id TEXT PRIMARY KEY,
                saved_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE ai_analyses (
                analysis_id TEXT PRIMARY KEY,
                target_id TEXT NOT NULL,
                target_type TEXT NOT NULL,
                analysis_type TEXT NOT NULL,
                summary TEXT NOT NULL,
                detailed_summary TEXT,
                facts_json TEXT NOT NULL,
                sentiment TEXT NOT NULL,
                sentiment_basis TEXT,
                evidence_label TEXT NOT NULL,
                relevant_instruments_json TEXT NOT NULL,
                market_implications_json TEXT NOT NULL,
                uncertainties_json TEXT NOT NULL,
                conflicts_json TEXT NOT NULL,
                source_ids_json TEXT NOT NULL,
                model_id TEXT,
                created_at_ms INTEGER NOT NULL,
                context_version TEXT NOT NULL,
                is_structured INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_ai_target ON ai_analyses(target_id, analysis_type)")
        db.execSQL("CREATE INDEX idx_ai_created ON ai_analyses(created_at_ms DESC)")

        db.execSQL(
            """
            CREATE TABLE chat_conversations (
                conversation_id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                chart_symbol TEXT,
                chart_timeframe TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_conv_updated ON chat_conversations(updated_at_ms DESC)")

        db.execSQL(
            """
            CREATE TABLE chat_messages (
                message_id TEXT PRIMARY KEY,
                conversation_id TEXT NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                timestamp_ms INTEGER NOT NULL,
                model_id TEXT,
                source_ids_json TEXT NOT NULL,
                FOREIGN KEY (conversation_id) REFERENCES chat_conversations(conversation_id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_msg_conv ON chat_messages(conversation_id, timestamp_ms ASC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            try {
                db.execSQL("ALTER TABLE news_stories ADD COLUMN detail_fetched_at_ms INTEGER")
            } catch (_: Exception) {
                // Column may already exist on partially upgraded DBs.
            }
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS calendar_fetch_meta (
                    cache_date TEXT PRIMARY KEY,
                    fetched_at_ms INTEGER NOT NULL
                )
                """.trimIndent()
            )
        }
    }

    // ---------------- Calendar ----------------

    fun replaceCalendarForDate(cacheDate: String, events: List<CalendarEvent>, fetchedAtMs: Long = System.currentTimeMillis()) {
        replaceCalendarRange(cacheDate, cacheDate, events, fetchedAtMs)
    }

    /**
     * Atomically stores calendar events spanning [fromDate]..[toDate] grouped by each event's
     * computed IST date, and stamps calendar_fetch_meta for ALL dates in the range (including
     * 0-event days like weekends/holidays so navigating to them never triggers redundant API calls).
     */
    fun replaceCalendarRange(
        fromDate: String,
        toDate: String,
        events: List<CalendarEvent>,
        fetchedAtMs: Long = System.currentTimeMillis()
    ) {
        val db = writableDatabase
        val start = try { java.time.LocalDate.parse(fromDate) } catch (_: Exception) { null }
        val end = try { java.time.LocalDate.parse(toDate) } catch (_: Exception) { null }
        val coveredDates = ArrayList<String>()
        if (start != null && end != null && !end.isBefore(start)) {
            var cursor: java.time.LocalDate = start
            var guard = 0
            while (!cursor.isAfter(end) && guard < 31) {
                coveredDates.add(cursor.toString())
                cursor = cursor.plusDays(1)
                guard++
            }
        } else {
            coveredDates.add(fromDate)
        }
        val firstDate = coveredDates.first()
        val lastDate = coveredDates.last()
        db.beginTransaction()
        try {
            db.delete("calendar_events", "cache_date >= ? AND cache_date <= ?", arrayOf(firstDate, lastDate))
            for (e in events) {
                val targetDate = if (e.date.matches(Regex("^\\d{4}-\\d{2}-\\d{2}$"))) e.date else firstDate
                val cv = ContentValues().apply {
                    put("event_id", e.eventId)
                    put("cache_date", targetDate)
                    put("indicator_id", e.indicatorId)
                    put("name", e.name)
                    put("title", e.title)
                    put("currency", e.currency)
                    put("impact", e.impact.name)
                    put("raw_impact", e.rawImpact)
                    put("event_date", e.date)
                    put("event_time", e.time)
                    put("datetime_iso", e.datetimeIso)
                    if (e.epochMs != null) put("epoch_ms", e.epochMs) else putNull("epoch_ms")
                    put("time_label", e.timeLabel)
                    put("is_all_day", if (e.isAllDay) 1 else 0)
                    put("actual", e.actual)
                    put("forecast", e.forecast)
                    put("previous", e.previous)
                    put("revised_previous", e.revisedPrevious)
                    put("actual_vs_forecast", e.actualVsForecast)
                    put("revision_direction", e.revisionDirection)
                    put("notice", e.notice)
                    if (e.historyAvailable != null) put("history_available", if (e.historyAvailable) 1 else 0)
                    else putNull("history_available")
                    put("retrieved_at_ms", e.retrievedAtMs)
                }
                db.insertWithOnConflict("calendar_events", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            for (d in coveredDates) {
                val metaCv = ContentValues().apply {
                    put("cache_date", d)
                    put("fetched_at_ms", fetchedAtMs)
                }
                db.insertWithOnConflict("calendar_fetch_meta", null, metaCv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            // Keep at most 60 days of old calendar cache.
            val cutoffDate = try {
                java.time.LocalDate.now(ForexFactoryParser.IST_ZONE).minusDays(60).toString()
            } catch (_: Exception) {
                null
            }
            if (cutoffDate != null) {
                db.delete("calendar_events", "cache_date < ?", arrayOf(cutoffDate))
                db.delete("calendar_fetch_meta", "cache_date < ?", arrayOf(cutoffDate))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getCalendarForDateRange(fromDate: String, toDate: String): List<CalendarEvent> {
        val out = ArrayList<CalendarEvent>()
        readableDatabase.rawQuery(
            "SELECT * FROM calendar_events WHERE cache_date >= ? AND cache_date <= ?",
            arrayOf(fromDate, toDate)
        ).use { c ->
            while (c.moveToNext()) {
                out.add(readCalendarCursor(c))
            }
        }
        return ForexFactoryParser.sortCalendarEvents(out)
    }

    private fun readCalendarCursor(c: Cursor): CalendarEvent {
        val impactStr = c.getString(c.getColumnIndexOrThrow("impact"))
        val impact = try { CalendarImpact.valueOf(impactStr) } catch (_: Exception) { CalendarImpact.UNKNOWN }
        return CalendarEvent(
            eventId = c.getString(c.getColumnIndexOrThrow("event_id")),
            indicatorId = c.getNullableString("indicator_id"),
            name = c.getString(c.getColumnIndexOrThrow("name")),
            title = c.getString(c.getColumnIndexOrThrow("title")),
            currency = c.getString(c.getColumnIndexOrThrow("currency")),
            impact = impact,
            rawImpact = c.getString(c.getColumnIndexOrThrow("raw_impact")),
            date = c.getString(c.getColumnIndexOrThrow("event_date")),
            time = c.getNullableString("event_time"),
            datetimeIso = c.getNullableString("datetime_iso"),
            epochMs = c.getNullableLong("epoch_ms"),
            timeLabel = c.getString(c.getColumnIndexOrThrow("time_label")),
            isAllDay = c.getInt(c.getColumnIndexOrThrow("is_all_day")) != 0,
            actual = c.getNullableString("actual"),
            forecast = c.getNullableString("forecast"),
            previous = c.getNullableString("previous"),
            revisedPrevious = c.getNullableString("revised_previous"),
            actualVsForecast = c.getNullableString("actual_vs_forecast"),
            revisionDirection = c.getNullableString("revision_direction"),
            notice = c.getNullableString("notice"),
            historyAvailable = c.getNullableBool("history_available"),
            cacheDate = c.getString(c.getColumnIndexOrThrow("cache_date")),
            retrievedAtMs = c.getLong(c.getColumnIndexOrThrow("retrieved_at_ms"))
        )
    }

    fun getCalendarForDate(cacheDate: String): List<CalendarEvent> {
        val out = ArrayList<CalendarEvent>()
        readableDatabase.rawQuery(
            "SELECT * FROM calendar_events WHERE cache_date = ?",
            arrayOf(cacheDate)
        ).use { c ->
            while (c.moveToNext()) {
                out.add(readCalendarCursor(c))
            }
        }
        return ForexFactoryParser.sortCalendarEvents(out)
    }

    fun getLastCalendarFetchMs(cacheDate: String): Long {
        val metaTs = readableDatabase.rawQuery(
            "SELECT fetched_at_ms FROM calendar_fetch_meta WHERE cache_date = ?",
            arrayOf(cacheDate)
        ).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
        }
        val evTs = readableDatabase.rawQuery(
            "SELECT MAX(retrieved_at_ms) FROM calendar_events WHERE cache_date = ?",
            arrayOf(cacheDate)
        ).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
        }
        return maxOf(metaTs, evTs)
    }

    // ---------------- News Stories & Bookmarks ----------------

    fun upsertStories(stories: List<NewsStory>) {
        if (stories.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (s in stories) {
                val (existingSummary, existingBody, existingDetailMs) = getStoryDetailMetaLocked(db, s.storyId)
                val cv = ContentValues().apply {
                    put("story_id", s.storyId)
                    put("headline", s.headline)
                    // Preserve cached preview & full body if a subsequent response omits them.
                    put("summary", s.summary ?: existingSummary)
                    put("body", s.body ?: existingBody)
                    put("source", s.source)
                    put("published_at_iso", s.publishedAtIso)
                    if (s.publishedAtMs != null) put("published_at_ms", s.publishedAtMs) else putNull("published_at_ms")
                    put("article_url", s.articleUrl)
                    put("currency", s.currency)
                    put("categories_json", listToJson(s.categories))
                    put("impact", s.impact)
                    if (s.commentCount != null) put("comment_count", s.commentCount) else putNull("comment_count")
                    put("retrieved_at_ms", s.retrievedAtMs)
                    val mergedDetailMs = s.detailFetchedAtMs ?: existingDetailMs
                    if (mergedDetailMs != null) put("detail_fetched_at_ms", mergedDetailMs) else putNull("detail_fetched_at_ms")
                }
                db.insertWithOnConflict("news_stories", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            // Keep sensible local storage cap on unbookmarked old stories (keep newest 250 + all bookmarked).
            db.execSQL(
                """
                DELETE FROM news_stories
                WHERE story_id NOT IN (SELECT story_id FROM news_bookmarks)
                  AND story_id NOT IN (
                      SELECT story_id FROM news_stories
                      ORDER BY COALESCE(published_at_ms, retrieved_at_ms) DESC
                      LIMIT 250
                  )
                """.trimIndent()
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun getStoryDetailMetaLocked(db: SQLiteDatabase, storyId: String): Triple<String?, String?, Long?> {
        db.rawQuery("SELECT summary, body, detail_fetched_at_ms FROM news_stories WHERE story_id = ?", arrayOf(storyId)).use { c ->
            return if (c.moveToFirst()) {
                val s = if (!c.isNull(0)) c.getString(0) else null
                val b = if (!c.isNull(1)) c.getString(1) else null
                val ms = if (!c.isNull(2)) c.getLong(2) else null
                Triple(s, b, ms)
            } else Triple(null, null, null)
        }
    }

    fun getNewsStories(limit: Int = 200): List<NewsStory> {
        val bookmarked = getBookmarkedIds()
        val out = ArrayList<NewsStory>()
        readableDatabase.rawQuery(
            "SELECT * FROM news_stories ORDER BY COALESCE(published_at_ms, retrieved_at_ms) DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(c.getColumnIndexOrThrow("story_id"))
                out.add(readStoryCursor(c, bookmarked.contains(id)))
            }
        }
        return out
    }

    fun getStoryById(storyId: String): NewsStory? {
        val bookmarked = getBookmarkedIds().contains(storyId)
        readableDatabase.rawQuery("SELECT * FROM news_stories WHERE story_id = ?", arrayOf(storyId)).use { c ->
            return if (c.moveToFirst()) readStoryCursor(c, bookmarked) else null
        }
    }

    private fun readStoryCursor(c: Cursor, isBookmarked: Boolean): NewsStory {
        return NewsStory(
            storyId = c.getString(c.getColumnIndexOrThrow("story_id")),
            headline = c.getString(c.getColumnIndexOrThrow("headline")),
            summary = c.getNullableString("summary"),
            body = c.getNullableString("body"),
            source = c.getNullableString("source"),
            publishedAtIso = c.getNullableString("published_at_iso"),
            publishedAtMs = c.getNullableLong("published_at_ms"),
            articleUrl = c.getNullableString("article_url"),
            currency = c.getNullableString("currency"),
            categories = jsonToList(c.getString(c.getColumnIndexOrThrow("categories_json"))),
            impact = c.getNullableString("impact"),
            commentCount = c.getNullableInt("comment_count"),
            retrievedAtMs = c.getLong(c.getColumnIndexOrThrow("retrieved_at_ms")),
            isBookmarked = isBookmarked,
            detailFetchedAtMs = c.getNullableLong("detail_fetched_at_ms")
        )
    }

    fun getBookmarkedIds(): Set<String> {
        val ids = HashSet<String>()
        readableDatabase.rawQuery("SELECT story_id FROM news_bookmarks", null).use { c ->
            while (c.moveToNext()) ids.add(c.getString(0))
        }
        return ids
    }

    fun setBookmarked(storyId: String, bookmarked: Boolean) {
        if (bookmarked) {
            val cv = ContentValues().apply {
                put("story_id", storyId)
                put("saved_at_ms", System.currentTimeMillis())
            }
            writableDatabase.insertWithOnConflict("news_bookmarks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        } else {
            writableDatabase.delete("news_bookmarks", "story_id = ?", arrayOf(storyId))
        }
    }

    fun getLastNewsFetchMs(): Long {
        readableDatabase.rawQuery("SELECT MAX(retrieved_at_ms) FROM news_stories", null).use { c ->
            return if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
        }
    }

    // ---------------- AI Analyses ----------------

    fun saveAnalysis(a: AiAnalysis) {
        val cv = ContentValues().apply {
            put("analysis_id", a.analysisId)
            put("target_id", a.targetId)
            put("target_type", a.targetType)
            put("analysis_type", a.analysisType)
            put("summary", a.summary)
            put("detailed_summary", a.detailedSummary)
            put("facts_json", listToJson(a.facts))
            put("sentiment", a.sentiment.name)
            put("sentiment_basis", a.sentimentBasis)
            put("evidence_label", a.evidenceLabel)
            put("relevant_instruments_json", listToJson(a.relevantInstruments))
            put("market_implications_json", listToJson(a.marketImplications))
            put("uncertainties_json", listToJson(a.uncertainties))
            put("conflicts_json", listToJson(a.conflicts))
            put("source_ids_json", listToJson(a.sourceIds))
            put("model_id", a.modelId)
            put("created_at_ms", a.createdAtMs)
            put("context_version", a.contextVersion)
            put("is_structured", if (a.isStructured) 1 else 0)
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertWithOnConflict("ai_analyses", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            // Keep at most 100 recent analyses.
            db.execSQL(
                """
                DELETE FROM ai_analyses
                WHERE analysis_id NOT IN (
                    SELECT analysis_id FROM ai_analyses
                    ORDER BY created_at_ms DESC
                    LIMIT 100
                )
                """.trimIndent()
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun findCachedAnalysis(targetId: String, analysisType: String, contextVersion: String): AiAnalysis? {
        readableDatabase.rawQuery(
            """
            SELECT * FROM ai_analyses
            WHERE target_id = ? AND analysis_type = ? AND context_version = ?
            ORDER BY created_at_ms DESC LIMIT 1
            """.trimIndent(),
            arrayOf(targetId, analysisType, contextVersion)
        ).use { c ->
            return if (c.moveToFirst()) readAnalysisCursor(c) else null
        }
    }

    fun getRecentAnalyses(limit: Int = 40): List<AiAnalysis> {
        val out = ArrayList<AiAnalysis>()
        readableDatabase.rawQuery(
            "SELECT * FROM ai_analyses ORDER BY created_at_ms DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) out.add(readAnalysisCursor(c))
        }
        return out
    }

    private fun readAnalysisCursor(c: Cursor): AiAnalysis {
        val sentStr = c.getString(c.getColumnIndexOrThrow("sentiment"))
        val sentiment = try { NewsSentiment.valueOf(sentStr) } catch (_: Exception) { NewsSentiment.NEUTRAL }
        return AiAnalysis(
            analysisId = c.getString(c.getColumnIndexOrThrow("analysis_id")),
            targetId = c.getString(c.getColumnIndexOrThrow("target_id")),
            targetType = c.getString(c.getColumnIndexOrThrow("target_type")),
            analysisType = c.getString(c.getColumnIndexOrThrow("analysis_type")),
            summary = c.getString(c.getColumnIndexOrThrow("summary")),
            detailedSummary = c.getNullableString("detailed_summary"),
            facts = jsonToList(c.getString(c.getColumnIndexOrThrow("facts_json"))),
            sentiment = sentiment,
            sentimentBasis = c.getNullableString("sentiment_basis"),
            evidenceLabel = c.getString(c.getColumnIndexOrThrow("evidence_label")),
            relevantInstruments = jsonToList(c.getString(c.getColumnIndexOrThrow("relevant_instruments_json"))),
            marketImplications = jsonToList(c.getString(c.getColumnIndexOrThrow("market_implications_json"))),
            uncertainties = jsonToList(c.getString(c.getColumnIndexOrThrow("uncertainties_json"))),
            conflicts = jsonToList(c.getString(c.getColumnIndexOrThrow("conflicts_json"))),
            sourceIds = jsonToList(c.getString(c.getColumnIndexOrThrow("source_ids_json"))),
            modelId = c.getNullableString("model_id"),
            createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
            contextVersion = c.getString(c.getColumnIndexOrThrow("context_version")),
            isStructured = c.getInt(c.getColumnIndexOrThrow("is_structured")) != 0
        )
    }

    // ---------------- Chat Conversations & Messages ----------------

    fun upsertConversation(conv: AiChatConversation) {
        val cv = ContentValues().apply {
            put("conversation_id", conv.conversationId)
            put("title", conv.title)
            put("created_at_ms", conv.createdAtMs)
            put("updated_at_ms", conv.updatedAtMs)
            put("chart_symbol", conv.chartSymbol)
            put("chart_timeframe", conv.chartTimeframe)
        }
        writableDatabase.insertWithOnConflict("chat_conversations", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getConversations(limit: Int = 100): List<AiChatConversation> {
        val out = ArrayList<AiChatConversation>()
        readableDatabase.rawQuery(
            "SELECT * FROM chat_conversations ORDER BY updated_at_ms DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    AiChatConversation(
                        conversationId = c.getString(c.getColumnIndexOrThrow("conversation_id")),
                        title = c.getString(c.getColumnIndexOrThrow("title")),
                        createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
                        updatedAtMs = c.getLong(c.getColumnIndexOrThrow("updated_at_ms")),
                        chartSymbol = c.getNullableString("chart_symbol"),
                        chartTimeframe = c.getNullableString("chart_timeframe")
                    )
                )
            }
        }
        return out
    }

    fun appendChatMessage(msg: AiChatMessage) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put("message_id", msg.messageId)
                put("conversation_id", msg.conversationId)
                put("role", msg.role)
                put("content", msg.content)
                put("timestamp_ms", msg.timestampMs)
                put("model_id", msg.modelId)
                put("source_ids_json", listToJson(msg.sourceIds))
            }
            db.insertWithOnConflict("chat_messages", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            val touch = ContentValues().apply { put("updated_at_ms", msg.timestampMs) }
            db.update("chat_conversations", touch, "conversation_id = ?", arrayOf(msg.conversationId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getMessagesForConversation(conversationId: String): List<AiChatMessage> {
        val out = ArrayList<AiChatMessage>()
        readableDatabase.rawQuery(
            "SELECT * FROM chat_messages WHERE conversation_id = ? ORDER BY timestamp_ms ASC, rowid ASC",
            arrayOf(conversationId)
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    AiChatMessage(
                        conversationId = c.getString(c.getColumnIndexOrThrow("conversation_id")),
                        messageId = c.getString(c.getColumnIndexOrThrow("message_id")),
                        role = c.getString(c.getColumnIndexOrThrow("role")),
                        content = c.getString(c.getColumnIndexOrThrow("content")),
                        timestampMs = c.getLong(c.getColumnIndexOrThrow("timestamp_ms")),
                        modelId = c.getNullableString("model_id"),
                        sourceIds = jsonToList(c.getString(c.getColumnIndexOrThrow("source_ids_json")))
                    )
                )
            }
        }
        return out
    }

    fun conversationExists(conversationId: String): Boolean {
        readableDatabase.rawQuery(
            "SELECT 1 FROM chat_conversations WHERE conversation_id = ? LIMIT 1",
            arrayOf(conversationId)
        ).use { c -> return c.moveToFirst() }
    }

    fun deleteAnalysis(analysisId: String) {
        writableDatabase.delete("ai_analyses", "analysis_id = ?", arrayOf(analysisId))
    }

    fun clearAllAnalyses() {
        writableDatabase.delete("ai_analyses", null, null)
    }

    fun clearAllConversations() {
        writableDatabase.delete("chat_conversations", null, null)
    }

    /**
     * Returns lightweight counts of cached (stories, calendarEvents, aiAnalyses).
     */
    fun getCacheCounts(): Triple<Int, Int, Int> {
        fun countOf(table: String): Int =
            readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null).use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getInt(0) else 0
            }
        return Triple(countOf("news_stories"), countOf("calendar_events"), countOf("ai_analyses"))
    }

    /**
     * Clears cached news, calendar events, and AI analyses WITHOUT deleting API keys,
     * quota counters, or chat history (bookmarks preserved unless requested).
     */
    fun clearCachedContent(includeBookmarks: Boolean = false) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("calendar_events", null, null)
            db.delete("calendar_fetch_meta", null, null)
            db.delete("news_stories", null, null)
            db.delete("ai_analyses", null, null)
            if (includeBookmarks) {
                db.delete("news_bookmarks", null, null)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun listToJson(list: List<String>): String {
        val arr = JSONArray()
        for (item in list) arr.put(item)
        return arr.toString()
    }

    private fun jsonToList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "").trim()
                if (s.isNotEmpty()) out.add(s)
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun Cursor.getNullableString(col: String): String? {
        val idx = getColumnIndexOrThrow(col)
        return if (isNull(idx)) null else getString(idx)
    }

    private fun Cursor.getNullableLong(col: String): Long? {
        val idx = getColumnIndexOrThrow(col)
        return if (isNull(idx)) null else getLong(idx)
    }

    private fun Cursor.getNullableInt(col: String): Int? {
        val idx = getColumnIndexOrThrow(col)
        return if (isNull(idx)) null else getInt(idx)
    }

    private fun Cursor.getNullableBool(col: String): Boolean? {
        val idx = getColumnIndexOrThrow(col)
        return if (isNull(idx)) null else getInt(idx) != 0
    }

    companion object {
        private const val DB_NAME = "dcc_ai_news.db"
        private const val DB_VERSION = 2

        @Volatile
        private var instance: AiNewsDatabase? = null

        fun getInstance(context: Context): AiNewsDatabase {
            return instance ?: synchronized(this) {
                instance ?: AiNewsDatabase(context).also { instance = it }
            }
        }
    }
}
