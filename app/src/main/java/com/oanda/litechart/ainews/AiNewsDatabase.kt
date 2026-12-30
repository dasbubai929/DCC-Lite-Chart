package com.oanda.litechart.ainews

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/**
 * Local SQLite persistence for the Market AI module (Investing.com + TradingView + Gemini).
 * Schema v3 invalidates incompatible legacy Forex Factory cached news/calendar rows while
 * preserving AI analyses and chat conversations.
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
        createCoreTables(db)
        createV3Tables(db)
    }

    private fun createCoreTables(db: SQLiteDatabase) {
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
                country_id INTEGER,
                country TEXT,
                category TEXT,
                source TEXT,
                source_url TEXT,
                event_url TEXT,
                reference_period TEXT,
                cycle TEXT,
                description TEXT,
                provider TEXT NOT NULL DEFAULT 'investing',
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
                detail_fetched_at_ms INTEGER,
                provider TEXT NOT NULL DEFAULT 'investing',
                image_url TEXT,
                related_symbols_json TEXT NOT NULL DEFAULT '[]',
                author TEXT,
                is_analysis INTEGER NOT NULL DEFAULT 0,
                is_video INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_news_published ON news_stories(published_at_ms DESC)")
        db.execSQL("CREATE INDEX idx_news_provider ON news_stories(provider, published_at_ms DESC)")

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
                is_structured INTEGER NOT NULL,
                fallback_notice TEXT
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
                fallback_notice TEXT,
                FOREIGN KEY (conversation_id) REFERENCES chat_conversations(conversation_id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_msg_conv ON chat_messages(conversation_id, timestamp_ms ASC)")
    }

    private fun createV3Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS tradingview_ideas (
                idea_id TEXT PRIMARY KEY,
                dcc_symbol TEXT NOT NULL,
                tv_symbol TEXT NOT NULL,
                title TEXT NOT NULL,
                description TEXT,
                full_text TEXT,
                image_url TEXT,
                url TEXT,
                timeframe TEXT,
                direction TEXT,
                author TEXT,
                likes INTEGER,
                comments INTEGER,
                views INTEGER,
                created_at_iso TEXT,
                created_at_ms INTEGER,
                is_video INTEGER NOT NULL DEFAULT 0,
                is_education INTEGER NOT NULL DEFAULT 0,
                is_editors_pick INTEGER NOT NULL DEFAULT 0,
                is_hot INTEGER NOT NULL DEFAULT 0,
                tags_json TEXT NOT NULL DEFAULT '[]',
                retrieved_at_ms INTEGER NOT NULL,
                detail_fetched_at_ms INTEGER
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_tv_ideas_sym ON tradingview_ideas(tv_symbol, created_at_ms DESC)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS calendar_event_details (
                event_id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                long_name TEXT,
                cycle TEXT,
                country_id INTEGER,
                currency TEXT,
                importance TEXT,
                category TEXT,
                type TEXT,
                source TEXT,
                source_url TEXT,
                url TEXT,
                description TEXT,
                fetched_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS calendar_event_history (
                event_id TEXT PRIMARY KEY,
                occurrences_json TEXT NOT NULL,
                next_cursor TEXT,
                fetched_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS provider_fetch_meta (
                cache_key TEXT PRIMARY KEY,
                fetched_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            safeAlter(db, "ALTER TABLE news_stories ADD COLUMN detail_fetched_at_ms INTEGER")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS calendar_fetch_meta (
                    cache_date TEXT PRIMARY KEY,
                    fetched_at_ms INTEGER NOT NULL
                )
                """.trimIndent()
            )
        }
        if (oldVersion < 3) {
            // Invalidate incompatible legacy Forex Factory cached data.
            try {
                db.delete("calendar_events", null, null)
                db.delete("calendar_fetch_meta", null, null)
                db.delete("news_stories", null, null)
                db.delete("news_bookmarks", null, null)
            } catch (_: Exception) {}

            safeAlter(db, "ALTER TABLE calendar_events ADD COLUMN country_id INTEGER")
            safeAlter(db, "ALTER TABLE calendar_events ADD COLUMN country TEXT")
            safeAlter(db, "ALTER TABLE calendar_events ADD COLUMN category TEXT")
            safeAlter(db, "ALTER TABLE calendar_events ADD COLUMN source TEXT")
            safeAlter(db, "ALTER TABLE calendar_events ADD COLUMN source_url TEXT")
            safeAlter(db, "ALTER TABLE calendar_events ADD COLUMN event_url TEXT")
            safeAlter(db, "ALTER TABLE calendar_events ADD COLUMN reference_period TEXT")
            safeAlter(db, "ALTER TABLE calendar_events ADD COLUMN cycle TEXT")
            safeAlter(db, "ALTER TABLE calendar_events ADD COLUMN description TEXT")
            safeAlter(db, "ALTER TABLE calendar_events ADD COLUMN provider TEXT NOT NULL DEFAULT 'investing'")

            safeAlter(db, "ALTER TABLE news_stories ADD COLUMN provider TEXT NOT NULL DEFAULT 'investing'")
            safeAlter(db, "ALTER TABLE news_stories ADD COLUMN image_url TEXT")
            safeAlter(db, "ALTER TABLE news_stories ADD COLUMN related_symbols_json TEXT NOT NULL DEFAULT '[]'")
            safeAlter(db, "ALTER TABLE news_stories ADD COLUMN author TEXT")
            safeAlter(db, "ALTER TABLE news_stories ADD COLUMN is_analysis INTEGER NOT NULL DEFAULT 0")
            safeAlter(db, "ALTER TABLE news_stories ADD COLUMN is_video INTEGER NOT NULL DEFAULT 0")
            try {
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_news_provider ON news_stories(provider, published_at_ms DESC)")
            } catch (_: Exception) {}
            createV3Tables(db)
        }
        if (oldVersion < 4) {
            // Clear calendar cache written before nested "event" object parser fix.
            try {
                db.delete("calendar_events", null, null)
                db.delete("calendar_fetch_meta", null, null)
            } catch (_: Exception) {}
        }
        if (oldVersion < 5) {
            safeAlter(db, "ALTER TABLE ai_analyses ADD COLUMN fallback_notice TEXT")
            safeAlter(db, "ALTER TABLE chat_messages ADD COLUMN fallback_notice TEXT")
        }
    }

    private fun safeAlter(db: SQLiteDatabase, sql: String) {
        try { db.execSQL(sql) } catch (_: Exception) {}
    }

    // ---------------- Provider Fetch Metadata ----------------

    fun setFetchMeta(cacheKey: String, fetchedAtMs: Long = System.currentTimeMillis()) {
        val cv = ContentValues().apply {
            put("cache_key", cacheKey)
            put("fetched_at_ms", fetchedAtMs)
        }
        writableDatabase.insertWithOnConflict("provider_fetch_meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getFetchMeta(cacheKey: String): Long {
        readableDatabase.rawQuery(
            "SELECT fetched_at_ms FROM provider_fetch_meta WHERE cache_key = ?",
            arrayOf(cacheKey)
        ).use { c ->
            return if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
        }
    }

    // ---------------- Calendar ----------------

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
            while (!cursor.isAfter(end) && guard < 32) {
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
                    if (e.countryId != null) put("country_id", e.countryId) else putNull("country_id")
                    put("country", e.country)
                    put("category", e.category)
                    put("source", e.source)
                    put("source_url", e.sourceUrl)
                    put("event_url", e.eventUrl)
                    put("reference_period", e.referencePeriod)
                    put("cycle", e.cycle)
                    put("description", e.description)
                    put("provider", e.provider)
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
            val cutoffDate = try {
                java.time.LocalDate.now(MarketTextUtils.IST_ZONE).minusDays(60).toString()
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
            while (c.moveToNext()) out.add(readCalendarCursor(c))
        }
        return MarketTextUtils.sortCalendarEvents(out)
    }

    fun getCalendarForDate(cacheDate: String): List<CalendarEvent> {
        val out = ArrayList<CalendarEvent>()
        readableDatabase.rawQuery(
            "SELECT * FROM calendar_events WHERE cache_date = ?",
            arrayOf(cacheDate)
        ).use { c ->
            while (c.moveToNext()) out.add(readCalendarCursor(c))
        }
        return MarketTextUtils.sortCalendarEvents(out)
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
            retrievedAtMs = c.getLong(c.getColumnIndexOrThrow("retrieved_at_ms")),
            countryId = c.getNullableInt("country_id"),
            country = c.getNullableString("country"),
            category = c.getNullableString("category"),
            source = c.getNullableString("source"),
            sourceUrl = c.getNullableString("source_url"),
            eventUrl = c.getNullableString("event_url"),
            referencePeriod = c.getNullableString("reference_period"),
            cycle = c.getNullableString("cycle"),
            description = c.getNullableString("description"),
            provider = c.getNullableString("provider") ?: "investing"
        )
    }

    fun getLastCalendarFetchMs(cacheDate: String): Long {
        val metaTs = readableDatabase.rawQuery(
            "SELECT fetched_at_ms FROM calendar_fetch_meta WHERE cache_date = ?",
            arrayOf(cacheDate)
        ).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L }
        val evTs = readableDatabase.rawQuery(
            "SELECT MAX(retrieved_at_ms) FROM calendar_events WHERE cache_date = ?",
            arrayOf(cacheDate)
        ).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L }
        return maxOf(metaTs, evTs)
    }

    // ---------------- Calendar Event Details & History ----------------

    fun saveEventDetail(d: CalendarEventDetail) {
        val cv = ContentValues().apply {
            put("event_id", d.eventId)
            put("name", d.name)
            put("long_name", d.longName)
            put("cycle", d.cycle)
            if (d.countryId != null) put("country_id", d.countryId) else putNull("country_id")
            put("currency", d.currency)
            put("importance", d.importance)
            put("category", d.category)
            put("type", d.type)
            put("source", d.source)
            put("source_url", d.sourceUrl)
            put("url", d.url)
            put("description", d.description)
            put("fetched_at_ms", d.fetchedAtMs)
        }
        writableDatabase.insertWithOnConflict("calendar_event_details", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getEventDetail(eventId: String): CalendarEventDetail? {
        readableDatabase.rawQuery(
            "SELECT * FROM calendar_event_details WHERE event_id = ?",
            arrayOf(eventId)
        ).use { c ->
            if (!c.moveToFirst()) return null
            return CalendarEventDetail(
                eventId = c.getString(c.getColumnIndexOrThrow("event_id")),
                name = c.getString(c.getColumnIndexOrThrow("name")),
                longName = c.getNullableString("long_name"),
                cycle = c.getNullableString("cycle"),
                countryId = c.getNullableInt("country_id"),
                currency = c.getNullableString("currency"),
                importance = c.getNullableString("importance"),
                category = c.getNullableString("category"),
                type = c.getNullableString("type"),
                source = c.getNullableString("source"),
                sourceUrl = c.getNullableString("source_url"),
                url = c.getNullableString("url"),
                description = c.getNullableString("description"),
                fetchedAtMs = c.getLong(c.getColumnIndexOrThrow("fetched_at_ms"))
            )
        }
    }

    fun saveEventHistory(page: CalendarEventHistoryPage) {
        val arr = JSONArray()
        for (o in page.occurrences) {
            arr.put(JSONObject().apply {
                if (o.timeIso != null) put("time", o.timeIso)
                if (o.epochMs != null) put("epoch_ms", o.epochMs)
                if (o.referencePeriod != null) put("reference_period", o.referencePeriod)
                if (o.actual != null) put("actual", o.actual)
                if (o.forecast != null) put("forecast", o.forecast)
                if (o.previous != null) put("previous", o.previous)
                if (o.revisedPrevious != null) put("revised_previous", o.revisedPrevious)
            })
        }
        val cv = ContentValues().apply {
            put("event_id", page.eventId)
            put("occurrences_json", arr.toString())
            put("next_cursor", page.nextCursor)
            put("fetched_at_ms", page.fetchedAtMs)
        }
        writableDatabase.insertWithOnConflict("calendar_event_history", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getEventHistory(eventId: String): CalendarEventHistoryPage? {
        readableDatabase.rawQuery(
            "SELECT * FROM calendar_event_history WHERE event_id = ?",
            arrayOf(eventId)
        ).use { c ->
            if (!c.moveToFirst()) return null
            val raw = c.getString(c.getColumnIndexOrThrow("occurrences_json"))
            val nextCursor = c.getNullableString("next_cursor")
            val fetchedAtMs = c.getLong(c.getColumnIndexOrThrow("fetched_at_ms"))
            val occ = ArrayList<CalendarEventOccurrence>()
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    occ.add(
                        CalendarEventOccurrence(
                            timeIso = MarketTextUtils.optNonBlank(o, "time"),
                            epochMs = if (o.has("epoch_ms") && !o.isNull("epoch_ms")) o.optLong("epoch_ms") else null,
                            referencePeriod = MarketTextUtils.optNonBlank(o, "reference_period"),
                            actual = MarketTextUtils.optDisplayMetric(o, "actual"),
                            forecast = MarketTextUtils.optDisplayMetric(o, "forecast"),
                            previous = MarketTextUtils.optDisplayMetric(o, "previous"),
                            revisedPrevious = MarketTextUtils.optDisplayMetric(o, "revised_previous")
                        )
                    )
                }
            } catch (_: Exception) {}
            return CalendarEventHistoryPage(eventId, occ, nextCursor, fetchedAtMs)
        }
    }

    // ---------------- News Stories & Bookmarks ----------------

    /**
     * Upserts stories while preserving previously cached list/detail metadata whenever
     * an incoming detail response omits nullable fields (prevents Bug #5 metadata wipe!).
     */
    fun upsertStories(stories: List<NewsStory>) {
        if (stories.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val bookmarked = getBookmarkedIdsLocked(db)
            for (s in stories) {
                val existing = getStoryByIdLocked(db, s.storyId, bookmarked.contains(s.storyId))
                val mergedCategories = if (s.categories.isNotEmpty()) s.categories else existing?.categories.orEmpty()
                val mergedRelated = if (s.relatedSymbols.isNotEmpty()) s.relatedSymbols else existing?.relatedSymbols.orEmpty()
                val cv = ContentValues().apply {
                    put("story_id", s.storyId)
                    put("headline", s.headline.ifBlank { existing?.headline ?: s.headline })
                    put("summary", s.summary ?: existing?.summary)
                    put("body", s.body ?: existing?.body)
                    put("source", s.source ?: existing?.source)
                    put("published_at_iso", s.publishedAtIso ?: existing?.publishedAtIso)
                    val mergedPubMs = s.publishedAtMs ?: existing?.publishedAtMs
                    if (mergedPubMs != null) put("published_at_ms", mergedPubMs) else putNull("published_at_ms")
                    put("article_url", s.articleUrl ?: existing?.articleUrl)
                    put("currency", s.currency ?: existing?.currency)
                    put("categories_json", listToJson(mergedCategories))
                    put("impact", s.impact ?: existing?.impact)
                    val mergedComments = s.commentCount ?: existing?.commentCount
                    if (mergedComments != null) put("comment_count", mergedComments) else putNull("comment_count")
                    put("retrieved_at_ms", s.retrievedAtMs)
                    val mergedDetailMs = s.detailFetchedAtMs ?: existing?.detailFetchedAtMs
                    if (mergedDetailMs != null) put("detail_fetched_at_ms", mergedDetailMs) else putNull("detail_fetched_at_ms")
                    put("provider", s.provider.ifBlank { existing?.provider ?: "investing" })
                    put("image_url", s.imageUrl ?: existing?.imageUrl)
                    put("related_symbols_json", listToJson(mergedRelated))
                    put("author", s.author ?: existing?.author)
                    put("is_analysis", if (s.isAnalysis || existing?.isAnalysis == true) 1 else 0)
                    put("is_video", if (s.isVideo || existing?.isVideo == true) 1 else 0)
                }
                db.insertWithOnConflict("news_stories", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            // Keep newest 350 unbookmarked stories across providers + all bookmarked.
            db.execSQL(
                """
                DELETE FROM news_stories
                WHERE story_id NOT IN (SELECT story_id FROM news_bookmarks)
                  AND story_id NOT IN (
                      SELECT story_id FROM news_stories
                      ORDER BY COALESCE(published_at_ms, retrieved_at_ms) DESC
                      LIMIT 350
                  )
                """.trimIndent()
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun getStoryByIdLocked(db: SQLiteDatabase, storyId: String, isBookmarked: Boolean): NewsStory? {
        db.rawQuery("SELECT * FROM news_stories WHERE story_id = ?", arrayOf(storyId)).use { c ->
            return if (c.moveToFirst()) readStoryCursor(c, isBookmarked) else null
        }
    }

    private fun getBookmarkedIdsLocked(db: SQLiteDatabase): Set<String> {
        val ids = HashSet<String>()
        db.rawQuery("SELECT story_id FROM news_bookmarks", null).use { c ->
            while (c.moveToNext()) ids.add(c.getString(0))
        }
        return ids
    }

    fun getNewsStories(limit: Int = 200, provider: String? = null): List<NewsStory> {
        val bookmarked = getBookmarkedIds()
        val out = ArrayList<NewsStory>()
        val (sql, args) = if (provider != null) {
            "SELECT * FROM news_stories WHERE provider = ? ORDER BY COALESCE(published_at_ms, retrieved_at_ms) DESC LIMIT ?" to
                arrayOf(provider, limit.toString())
        } else {
            "SELECT * FROM news_stories ORDER BY COALESCE(published_at_ms, retrieved_at_ms) DESC LIMIT ?" to
                arrayOf(limit.toString())
        }
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(c.getColumnIndexOrThrow("story_id"))
                out.add(readStoryCursor(c, bookmarked.contains(id)))
            }
        }
        return out
    }

    fun getTradingViewNewsForSymbol(tvSymbol: String, limit: Int = 100): List<NewsStory> {
        val bookmarked = getBookmarkedIds()
        val allTv = ArrayList<NewsStory>()
        readableDatabase.rawQuery(
            "SELECT * FROM news_stories WHERE provider = 'tradingview' ORDER BY COALESCE(published_at_ms, retrieved_at_ms) DESC LIMIT ?",
            arrayOf((limit * 3).toString())
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(c.getColumnIndexOrThrow("story_id"))
                val story = readStoryCursor(c, bookmarked.contains(id))
                if (story.relatedSymbols.any { it.equals(tvSymbol, ignoreCase = true) } ||
                    story.categories.any { it.equals(tvSymbol, ignoreCase = true) }
                ) {
                    allTv.add(story)
                    if (allTv.size >= limit) break
                }
            }
        }
        return allTv
    }

    fun getStoryById(storyId: String): NewsStory? {
        val bookmarked = getBookmarkedIds().contains(storyId)
        return getStoryByIdLocked(readableDatabase, storyId, bookmarked)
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
            detailFetchedAtMs = c.getNullableLong("detail_fetched_at_ms"),
            provider = c.getNullableString("provider") ?: "investing",
            imageUrl = c.getNullableString("image_url"),
            relatedSymbols = jsonToList(c.getNullableString("related_symbols_json")),
            author = c.getNullableString("author"),
            isAnalysis = c.getNullableInt("is_analysis") == 1,
            isVideo = c.getNullableInt("is_video") == 1
        )
    }

    fun getBookmarkedIds(): Set<String> = getBookmarkedIdsLocked(readableDatabase)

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

    // ---------------- TradingView Ideas ----------------

    fun upsertTradingViewIdeas(ideas: List<TradingViewIdea>) {
        if (ideas.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (idea in ideas) {
                val existing = getTradingViewIdeaByIdLocked(db, idea.ideaId)
                val cv = ContentValues().apply {
                    put("idea_id", idea.ideaId)
                    put("dcc_symbol", idea.dccSymbol)
                    put("tv_symbol", idea.tvSymbol)
                    put("title", idea.title)
                    put("description", idea.description ?: existing?.description)
                    put("full_text", idea.fullText ?: existing?.fullText)
                    put("image_url", idea.imageUrl ?: existing?.imageUrl)
                    put("url", idea.url ?: existing?.url)
                    put("timeframe", idea.timeframe ?: existing?.timeframe)
                    put("direction", idea.direction ?: existing?.direction)
                    put("author", idea.author ?: existing?.author)
                    val likes = idea.likes ?: existing?.likes
                    if (likes != null) put("likes", likes) else putNull("likes")
                    val comments = idea.comments ?: existing?.comments
                    if (comments != null) put("comments", comments) else putNull("comments")
                    val views = idea.views ?: existing?.views
                    if (views != null) put("views", views) else putNull("views")
                    put("created_at_iso", idea.createdAtIso ?: existing?.createdAtIso)
                    val createdMs = idea.createdAtMs ?: existing?.createdAtMs
                    if (createdMs != null) put("created_at_ms", createdMs) else putNull("created_at_ms")
                    put("is_video", if (idea.isVideo || existing?.isVideo == true) 1 else 0)
                    put("is_education", if (idea.isEducation || existing?.isEducation == true) 1 else 0)
                    put("is_editors_pick", if (idea.isEditorsPick || existing?.isEditorsPick == true) 1 else 0)
                    put("is_hot", if (idea.isHot || existing?.isHot == true) 1 else 0)
                    put("tags_json", listToJson(if (idea.tags.isNotEmpty()) idea.tags else existing?.tags.orEmpty()))
                    put("retrieved_at_ms", idea.retrievedAtMs)
                    val detailMs = idea.detailFetchedAtMs ?: existing?.detailFetchedAtMs
                    if (detailMs != null) put("detail_fetched_at_ms", detailMs) else putNull("detail_fetched_at_ms")
                }
                db.insertWithOnConflict("tradingview_ideas", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.execSQL(
                """
                DELETE FROM tradingview_ideas
                WHERE idea_id NOT IN (
                    SELECT idea_id FROM tradingview_ideas
                    ORDER BY COALESCE(created_at_ms, retrieved_at_ms) DESC
                    LIMIT 250
                )
                """.trimIndent()
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun getTradingViewIdeaByIdLocked(db: SQLiteDatabase, ideaId: String): TradingViewIdea? {
        db.rawQuery("SELECT * FROM tradingview_ideas WHERE idea_id = ?", arrayOf(ideaId)).use { c ->
            return if (c.moveToFirst()) readIdeaCursor(c) else null
        }
    }

    fun getTradingViewIdeaById(ideaId: String): TradingViewIdea? =
        getTradingViewIdeaByIdLocked(readableDatabase, ideaId)

    fun getTradingViewIdeasForSymbol(tvSymbol: String, limit: Int = 60): List<TradingViewIdea> {
        val out = ArrayList<TradingViewIdea>()
        readableDatabase.rawQuery(
            "SELECT * FROM tradingview_ideas WHERE tv_symbol = ? ORDER BY COALESCE(created_at_ms, retrieved_at_ms) DESC LIMIT ?",
            arrayOf(tvSymbol.uppercase(java.util.Locale.US), limit.toString())
        ).use { c ->
            while (c.moveToNext()) out.add(readIdeaCursor(c))
        }
        return out
    }

    private fun readIdeaCursor(c: Cursor): TradingViewIdea = TradingViewIdea(
        ideaId = c.getString(c.getColumnIndexOrThrow("idea_id")),
        dccSymbol = c.getString(c.getColumnIndexOrThrow("dcc_symbol")),
        tvSymbol = c.getString(c.getColumnIndexOrThrow("tv_symbol")),
        title = c.getString(c.getColumnIndexOrThrow("title")),
        description = c.getNullableString("description"),
        fullText = c.getNullableString("full_text"),
        imageUrl = c.getNullableString("image_url"),
        url = c.getNullableString("url"),
        timeframe = c.getNullableString("timeframe"),
        direction = c.getNullableString("direction"),
        author = c.getNullableString("author"),
        likes = c.getNullableInt("likes"),
        comments = c.getNullableInt("comments"),
        views = c.getNullableInt("views"),
        createdAtIso = c.getNullableString("created_at_iso"),
        createdAtMs = c.getNullableLong("created_at_ms"),
        isVideo = c.getNullableInt("is_video") == 1,
        isEducation = c.getNullableInt("is_education") == 1,
        isEditorsPick = c.getNullableInt("is_editors_pick") == 1,
        isHot = c.getNullableInt("is_hot") == 1,
        tags = jsonToList(c.getNullableString("tags_json")),
        retrievedAtMs = c.getLong(c.getColumnIndexOrThrow("retrieved_at_ms")),
        detailFetchedAtMs = c.getNullableLong("detail_fetched_at_ms")
    )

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
            put("fallback_notice", a.fallbackNotice)
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertWithOnConflict("ai_analyses", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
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
            isStructured = c.getInt(c.getColumnIndexOrThrow("is_structured")) != 0,
            fallbackNotice = c.getColumnIndex("fallback_notice").takeIf { it >= 0 }?.let { if (c.isNull(it)) null else c.getString(it) }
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
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertWithOnConflict("chat_conversations", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            db.execSQL(
                """
                DELETE FROM chat_conversations
                WHERE conversation_id NOT IN (
                    SELECT conversation_id FROM chat_conversations
                    ORDER BY updated_at_ms DESC
                    LIMIT 100
                )
                """.trimIndent()
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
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
                put("fallback_notice", msg.fallbackNotice)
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
                        sourceIds = jsonToList(c.getString(c.getColumnIndexOrThrow("source_ids_json"))),
                        fallbackNotice = c.getColumnIndex("fallback_notice").takeIf { it >= 0 }?.let { if (c.isNull(it)) null else c.getString(it) }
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

    fun getCacheCounts(): Triple<Int, Int, Int> {
        fun countOf(table: String): Int =
            readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null).use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getInt(0) else 0
            }
        return Triple(countOf("news_stories"), countOf("calendar_events"), countOf("tradingview_ideas"))
    }

    fun clearCachedContent(includeBookmarks: Boolean = false) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("calendar_events", null, null)
            db.delete("calendar_fetch_meta", null, null)
            db.delete("calendar_event_details", null, null)
            db.delete("calendar_event_history", null, null)
            db.delete("news_stories", null, null)
            db.delete("tradingview_ideas", null, null)
            db.delete("provider_fetch_meta", null, null)
            db.delete("ai_analyses", null, null)
            if (includeBookmarks) db.delete("news_bookmarks", null, null)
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
        private const val DB_VERSION = 5

        @Volatile
        private var instance: AiNewsDatabase? = null

        fun getInstance(context: Context): AiNewsDatabase {
            return instance ?: synchronized(this) {
                instance ?: AiNewsDatabase(context).also { instance = it }
            }
        }
    }
}
