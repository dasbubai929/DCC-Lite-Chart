package com.oanda.litechart.ainews

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.Locale

/**
 * Pure Kotlin defensive parser for APIHub Investing.com endpoints:
 * - GET /v1/calendar/economic
 * - GET /v1/calendar/economic-event
 * - GET /v1/calendar/economic-event-history
 * - GET /v1/news/latest
 * - GET /v1/news/article
 * - GET /v1/news/analysis
 * - GET /v1/news/analysis-article
 *
 * Rules:
 * - Never turn null/missing actual/forecast/previous into "0".
 * - Interpret naive timestamps as UTC and display in Asia/Kolkata (IST).
 * - Map Low / Medium / High impact cleanly (including numeric 1 / 2 / 3).
 * - Handle both nested `indicator` objects and flat event objects defensively.
 */
object InvestingParser {

    fun parseImpact(raw: String?): CalendarImpact {
        val n = raw?.trim()?.lowercase(Locale.US).orEmpty()
        return when {
            n == "3" || n.contains("high") || n == "red" -> CalendarImpact.HIGH
            n == "2" || n.contains("med") || n.contains("mod") || n == "orange" -> CalendarImpact.MEDIUM
            n == "1" || n.contains("low") || n == "yellow" -> CalendarImpact.LOW
            else -> CalendarImpact.UNKNOWN
        }
    }

    fun parseCalendarPage(
        rawJson: String,
        cacheDate: String,
        retrievedAtMs: Long = System.currentTimeMillis()
    ): Pair<List<CalendarEvent>, String?> {
        val root = try { JSONObject(rawJson.trim()) } catch (_: Exception) { null }
        val nextCursor = MarketTextUtils.optNonBlank(root, "next_cursor", "nextCursor", "cursor")
            ?.takeIf { it.isNotBlank() }
        val arr = MarketTextUtils.extractArray(rawJson, "events", "data", "items", "results")
            ?: return emptyList<CalendarEvent>() to null
        val seen = HashSet<String>()
        val out = ArrayList<CalendarEvent>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            // Investing.com /v1/calendar/economic nests indicator metadata inside "event" (or "indicator"/"event_info").
            val ind = obj.optJSONObject("event")
                ?: obj.optJSONObject("indicator")
                ?: obj.optJSONObject("event_info")

            val rawName = MarketTextUtils.optNonBlank(ind, "name", "long_name", "title")
                ?: MarketTextUtils.optNonBlank(obj, "name", "title", "event", "event_name")
                ?: continue
            val name = MarketTextUtils.sanitizeText(rawName)
            val title = MarketTextUtils.sanitizeText(
                MarketTextUtils.optNonBlank(ind, "name", "long_name")
                    ?: MarketTextUtils.optNonBlank(obj, "title", "long_name", "name", "event", "event_name")
                    ?: name
            )
            val currency = MarketTextUtils.sanitizeText(
                MarketTextUtils.optNonBlank(ind, "currency", "ccy")
                    ?: MarketTextUtils.optNonBlank(obj, "currency", "ccy", "country_currency")
                    ?: "ALL"
            ).uppercase(Locale.US)
            val country = MarketTextUtils.optNonBlank(ind, "country", "country_name")
                ?: MarketTextUtils.optNonBlank(obj, "country", "country_name")
            val countryId = MarketTextUtils.optIntOrNull(ind, "country_id", "countryId")
                ?: MarketTextUtils.optIntOrNull(obj, "country_id", "countryId")

            val rawImpactStr = MarketTextUtils.optNonBlank(ind, "importance", "impact", "impact_level")
                ?: MarketTextUtils.optNonBlank(obj, "importance", "impact", "impact_level")
                ?: ""
            val impact = parseImpact(rawImpactStr)

            val datetimeIso = MarketTextUtils.optNonBlank(
                obj, "time", "datetime", "date_time", "release_time", "timestamp", "date", "occurrence_time"
            )
            val rawDate = MarketTextUtils.optNonBlank(obj, "date", "event_date")
            val rawClock = MarketTextUtils.optNonBlank(obj, "clock", "event_time", "time_label")
            val parsedEpochMs = MarketTextUtils.parseEpochMs(datetimeIso, assumeUtcIfNoZone = true)
                ?: MarketTextUtils.parseEpochMs(rawDate, rawClock, assumeUtcIfNoZone = true)

            val istDate = if (parsedEpochMs != null) {
                MarketTextUtils.istDateString(parsedEpochMs)
            } else {
                rawDate?.take(10)?.takeIf { it.matches(Regex("^\\d{4}-\\d{2}-\\d{2}$")) } ?: cacheDate
            }

            val lowerTime = (rawClock ?: datetimeIso.orEmpty()).lowercase(Locale.US)
            val isAllDay = MarketTextUtils.optBooleanOrNull(obj, "all_day", "is_all_day") == true ||
                lowerTime.contains("all day") || lowerTime.contains("all-day") || lowerTime.contains("tentative")

            val timeLabel = when {
                isAllDay -> if (lowerTime.contains("tentative")) "Tentative" else "All Day"
                parsedEpochMs != null -> MarketTextUtils.formatIstTime(parsedEpochMs)
                !rawClock.isNullOrBlank() -> MarketTextUtils.sanitizeText(rawClock)
                else -> "TBD"
            }

            val eventId = MarketTextUtils.optNonBlank(obj, "occurrence_id", "id", "event_occurrence_id")
                ?: MarketTextUtils.optNonBlank(ind, "event_id", "id")?.let { "${it}_$istDate" }
                ?: MarketTextUtils.optNonBlank(obj, "event_id")?.let { "${it}_${parsedEpochMs ?: istDate}" }
                ?: "${istDate}_${currency}_${name.lowercase(Locale.US)}_${parsedEpochMs ?: rawClock.orEmpty()}".hashCode().toUInt().toString()
            if (!seen.add(eventId)) continue

            val indicatorId = MarketTextUtils.optNonBlank(ind, "event_id", "id", "indicator_id")
                ?: MarketTextUtils.optNonBlank(obj, "event_id", "indicator_id")

            val actual = MarketTextUtils.optDisplayMetric(obj, "actual", "actual_value")
            val forecast = MarketTextUtils.optDisplayMetric(obj, "forecast", "forecast_value", "consensus")
            val previous = MarketTextUtils.optDisplayMetric(obj, "previous", "previous_value")
            val revisedPrevious = MarketTextUtils.optDisplayMetric(obj, "revised_previous", "revisedPrevious", "revised", "previous_revised")
            val actualVsForecast = MarketTextUtils.optDisplayMetric(obj, "actual_vs_forecast", "actualVsForecast", "surprise", "beat_miss")
                ?: MarketTextUtils.optBooleanOrNull(obj, "beat_forecast", "beat")?.let { if (it) "Beat forecast" else "Missed forecast" }
            val revisionDirection = MarketTextUtils.optNonBlank(obj, "revision_direction", "revisionDirection")
                ?.let { MarketTextUtils.sanitizeText(it) }
            val referencePeriod = MarketTextUtils.optNonBlank(obj, "reference_period", "referencePeriod", "period")
                ?.let { MarketTextUtils.sanitizeText(it) }
            val category = (MarketTextUtils.optNonBlank(ind, "category") ?: MarketTextUtils.optNonBlank(obj, "category"))
                ?.let { MarketTextUtils.sanitizeText(it) }
            val source = (MarketTextUtils.optNonBlank(ind, "source") ?: MarketTextUtils.optNonBlank(obj, "source"))
                ?.let { MarketTextUtils.sanitizeText(it) }
            val sourceUrl = MarketTextUtils.sanitizeExternalUrl(
                MarketTextUtils.optNonBlank(ind, "source_url") ?: MarketTextUtils.optNonBlank(obj, "source_url")
            )
            val eventUrl = MarketTextUtils.sanitizeExternalUrl(
                MarketTextUtils.optNonBlank(ind, "url") ?: MarketTextUtils.optNonBlank(obj, "url")
            )
            val notice = MarketTextUtils.optNonBlank(obj, "notice", "note", "notes")
                ?.let { MarketTextUtils.sanitizeText(it) }

            val impactLabel = when (impact) {
                CalendarImpact.HIGH -> "High"
                CalendarImpact.MEDIUM -> "Medium"
                CalendarImpact.LOW -> "Low"
                else -> rawImpactStr.ifBlank { "Unknown" }
            }

            val cycle = (MarketTextUtils.optNonBlank(ind, "cycle") ?: MarketTextUtils.optNonBlank(obj, "cycle"))
                ?.let { MarketTextUtils.sanitizeText(it) }
            val description = (MarketTextUtils.optNonBlank(ind, "description") ?: MarketTextUtils.optNonBlank(obj, "description"))
                ?.let { MarketTextUtils.sanitizeText(it) }

            out.add(
                CalendarEvent(
                    eventId = eventId,
                    indicatorId = indicatorId,
                    name = name,
                    title = title,
                    currency = currency,
                    impact = impact,
                    rawImpact = impactLabel,
                    date = istDate,
                    time = datetimeIso?.let { MarketTextUtils.sanitizeText(it) },
                    datetimeIso = datetimeIso,
                    epochMs = parsedEpochMs,
                    timeLabel = timeLabel,
                    isAllDay = isAllDay,
                    actual = actual,
                    forecast = forecast,
                    previous = previous,
                    revisedPrevious = revisedPrevious,
                    actualVsForecast = actualVsForecast,
                    revisionDirection = revisionDirection,
                    notice = notice,
                    historyAvailable = indicatorId != null,
                    cacheDate = cacheDate,
                    retrievedAtMs = retrievedAtMs,
                    countryId = countryId,
                    country = country?.let { MarketTextUtils.sanitizeText(it) },
                    category = category,
                    source = source,
                    sourceUrl = sourceUrl,
                    eventUrl = eventUrl,
                    referencePeriod = referencePeriod,
                    cycle = cycle,
                    description = description,
                    provider = "investing"
                )
            )
        }
        return MarketTextUtils.sortCalendarEvents(out) to nextCursor
    }

    fun parseEventDetail(
        rawJson: String,
        fetchedAtMs: Long = System.currentTimeMillis()
    ): CalendarEventDetail? {
        return try {
            val root = JSONObject(rawJson.trim())
            val obj = root.optJSONObject("event") ?: root.optJSONObject("data") ?: root
            val eventId = MarketTextUtils.optNonBlank(obj, "event_id", "id") ?: return null
            val name = MarketTextUtils.optNonBlank(obj, "name", "title")
                ?.let { MarketTextUtils.sanitizeText(it) } ?: return null
            CalendarEventDetail(
                eventId = eventId,
                name = name,
                longName = MarketTextUtils.optNonBlank(obj, "long_name")?.let { MarketTextUtils.sanitizeText(it) },
                cycle = MarketTextUtils.optNonBlank(obj, "cycle")?.let { MarketTextUtils.sanitizeText(it) },
                countryId = MarketTextUtils.optIntOrNull(obj, "country_id"),
                currency = MarketTextUtils.optNonBlank(obj, "currency")?.let { MarketTextUtils.sanitizeText(it).uppercase(Locale.US) },
                importance = MarketTextUtils.optNonBlank(obj, "importance")?.let { MarketTextUtils.sanitizeText(it) },
                category = MarketTextUtils.optNonBlank(obj, "category")?.let { MarketTextUtils.sanitizeText(it) },
                type = MarketTextUtils.optNonBlank(obj, "type")?.let { MarketTextUtils.sanitizeText(it) },
                source = MarketTextUtils.optNonBlank(obj, "source")?.let { MarketTextUtils.sanitizeText(it) },
                sourceUrl = MarketTextUtils.sanitizeExternalUrl(MarketTextUtils.optNonBlank(obj, "source_url")),
                url = MarketTextUtils.sanitizeExternalUrl(MarketTextUtils.optNonBlank(obj, "url")),
                description = MarketTextUtils.optNonBlank(obj, "description")?.let { MarketTextUtils.sanitizeText(it) },
                fetchedAtMs = fetchedAtMs
            )
        } catch (_: Exception) {
            null
        }
    }

    fun parseEventHistory(
        rawJson: String,
        fallbackEventId: String,
        fetchedAtMs: Long = System.currentTimeMillis()
    ): CalendarEventHistoryPage {
        val root = try { JSONObject(rawJson.trim()) } catch (_: Exception) {
            return CalendarEventHistoryPage(fallbackEventId, emptyList(), null, fetchedAtMs)
        }
        val eventId = MarketTextUtils.optNonBlank(root, "event_id", "id") ?: fallbackEventId
        val nextCursor = MarketTextUtils.optNonBlank(root, "next_cursor", "nextCursor")
        val arr = root.optJSONArray("occurrences") ?: root.optJSONArray("data") ?: JSONArray()
        val out = ArrayList<CalendarEventOccurrence>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val timeRaw = MarketTextUtils.optNonBlank(o, "time", "datetime", "date", "release_time")
            val epochMs = MarketTextUtils.parseEpochMs(timeRaw, assumeUtcIfNoZone = true)
            out.add(
                CalendarEventOccurrence(
                    timeIso = timeRaw,
                    epochMs = epochMs,
                    referencePeriod = MarketTextUtils.optNonBlank(o, "reference_period", "period")
                        ?.let { MarketTextUtils.sanitizeText(it) },
                    actual = MarketTextUtils.optDisplayMetric(o, "actual", "actual_value"),
                    forecast = MarketTextUtils.optDisplayMetric(o, "forecast", "forecast_value"),
                    previous = MarketTextUtils.optDisplayMetric(o, "previous", "previous_value"),
                    revisedPrevious = MarketTextUtils.optDisplayMetric(o, "revised_previous", "revised")
                )
            )
        }
        return CalendarEventHistoryPage(eventId, out, nextCursor, fetchedAtMs)
    }

    fun parseLatestNews(
        rawJson: String,
        retrievedAtMs: Long = System.currentTimeMillis()
    ): Pair<List<NewsStory>, Int?> {
        val root = try { JSONObject(rawJson.trim()) } catch (_: Exception) { null }
        val nextPage = MarketTextUtils.optIntOrNull(root, "next_page", "nextPage")
        val arr = MarketTextUtils.extractArray(rawJson, "news", "data", "items", "articles")
            ?: return emptyList<NewsStory>() to null
        val seen = HashSet<String>()
        val out = ArrayList<NewsStory>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val story = parseNewsObject(obj, isAnalysis = false, retrievedAtMs = retrievedAtMs) ?: continue
            if (seen.add(story.storyId)) out.add(story)
        }
        return out.sortedByDescending { it.publishedAtMs ?: it.retrievedAtMs } to nextPage
    }

    fun parseAnalysisList(
        rawJson: String,
        retrievedAtMs: Long = System.currentTimeMillis()
    ): Pair<List<NewsStory>, Int?> {
        val root = try { JSONObject(rawJson.trim()) } catch (_: Exception) { null }
        val nextPage = MarketTextUtils.optIntOrNull(root, "next_page", "nextPage")
        val arr = MarketTextUtils.extractArray(rawJson, "analysis", "articles", "data", "items")
            ?: return emptyList<NewsStory>() to null
        val seen = HashSet<String>()
        val out = ArrayList<NewsStory>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val story = parseNewsObject(obj, isAnalysis = true, retrievedAtMs = retrievedAtMs) ?: continue
            if (seen.add(story.storyId)) out.add(story)
        }
        return out.sortedByDescending { it.publishedAtMs ?: it.retrievedAtMs } to nextPage
    }

    fun parseSingleArticle(
        rawJson: String,
        isAnalysis: Boolean,
        retrievedAtMs: Long = System.currentTimeMillis()
    ): NewsStory? {
        return try {
            val root = JSONObject(rawJson.trim())
            val obj = root.optJSONObject("article")
                ?: root.optJSONObject("news")
                ?: root.optJSONObject("data")
                ?: root
            parseNewsObject(obj, isAnalysis = isAnalysis, retrievedAtMs = retrievedAtMs)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseNewsObject(obj: JSONObject, isAnalysis: Boolean, retrievedAtMs: Long): NewsStory? {
        val rawTitle = MarketTextUtils.optNonBlank(obj, "title", "headline", "name") ?: return null
        val headline = MarketTextUtils.sanitizeText(rawTitle)
        if (headline.isBlank()) return null

        val rawId = if (isAnalysis) {
            MarketTextUtils.optNonBlank(obj, "article_id", "articleId", "id", "news_id")
        } else {
            MarketTextUtils.optNonBlank(obj, "news_id", "newsId", "id", "article_id")
        }
        val prefix = if (isAnalysis) "inv_a_" else "inv_n_"
        val storyId = if (rawId != null) "$prefix$rawId" else "${prefix}local_${headline.lowercase(Locale.US).hashCode().toUInt()}"

        val summary = MarketTextUtils.optNonBlank(obj, "summary", "excerpt", "description", "preview")
            ?.let { MarketTextUtils.sanitizeText(it) }
        val plainBody = MarketTextUtils.optNonBlank(obj, "body", "content", "text", "full_text")
        val htmlBody = MarketTextUtils.optNonBlank(obj, "body_html", "html")
        val body = (plainBody ?: htmlBody)?.let { MarketTextUtils.sanitizeText(it) }?.ifBlank { null }

        val providerName = if (isAnalysis) {
            MarketTextUtils.optNonBlank(obj, "author", "provider", "source") ?: "Investing.com Analysis"
        } else {
            MarketTextUtils.optNonBlank(obj, "provider", "source", "author") ?: "Investing.com"
        }
        val author = MarketTextUtils.optNonBlank(obj, "author", "author_name")
            ?.let { MarketTextUtils.sanitizeText(it) }

        val dateIso = MarketTextUtils.optNonBlank(obj, "date", "published_at", "publishedAt", "time", "created_at")
        val publishedMs = MarketTextUtils.parseEpochMs(dateIso, assumeUtcIfNoZone = true)

        val rawUrl = MarketTextUtils.optNonBlank(obj, "url", "link", "third_party_url", "source_url")
        val safeUrl = MarketTextUtils.sanitizeExternalUrl(rawUrl)
        val imageUrl = MarketTextUtils.sanitizeImageUrl(MarketTextUtils.optNonBlank(obj, "image", "image_url", "thumbnail"))

        val tickers = ArrayList<String>()
        val tickArr = obj.optJSONArray("tickers") ?: obj.optJSONArray("instruments") ?: obj.optJSONArray("symbols")
        if (tickArr != null) {
            for (j in 0 until tickArr.length()) {
                val item = tickArr.opt(j) ?: continue
                val label = when (item) {
                    is JSONObject -> MarketTextUtils.optNonBlank(item, "symbol", "ticker", "name", "pair")
                    is String -> item.trim().takeIf { it.isNotEmpty() }
                    else -> null
                }
                if (!label.isNullOrBlank()) tickers.add(MarketTextUtils.sanitizeText(label))
            }
        }
        val currency = MarketTextUtils.optNonBlank(obj, "currency", "ccy")
            ?.let { MarketTextUtils.sanitizeText(it).uppercase(Locale.US) }
            ?: tickers.firstOrNull { it.length in 3..8 }?.uppercase(Locale.US)

        val commentCount = MarketTextUtils.optIntOrNull(obj, "comments_count", "comment_count", "comments")
            ?.takeIf { it >= 0 }
        val isVideo = MarketTextUtils.optBooleanOrNull(obj, "is_video") == true

        val categories = ArrayList<String>()
        if (isAnalysis) categories.add("Analysis")
        val type = MarketTextUtils.optNonBlank(obj, "type", "category")
        if (!type.isNullOrBlank()) categories.add(MarketTextUtils.sanitizeText(type))
        categories.addAll(tickers)

        return NewsStory(
            storyId = storyId,
            headline = headline,
            summary = summary,
            body = body,
            source = MarketTextUtils.sanitizeText(providerName),
            publishedAtIso = dateIso,
            publishedAtMs = publishedMs,
            articleUrl = safeUrl,
            currency = currency,
            categories = categories.distinct(),
            impact = null,
            commentCount = commentCount,
            retrievedAtMs = retrievedAtMs,
            provider = if (isAnalysis) "investing_analysis" else "investing",
            imageUrl = imageUrl,
            relatedSymbols = tickers.distinct(),
            author = author,
            isAnalysis = isAnalysis,
            isVideo = isVideo
        )
    }

    /**
     * Extracts the raw numeric Investing.com ID from prefixed internal IDs (`inv_n_5051753` -> `5051753`).
     */
    fun extractRemoteId(storyId: String): String? {
        val clean = storyId.trim()
            .removePrefix("inv_n_")
            .removePrefix("inv_a_")
        if (clean.isEmpty() || clean.startsWith("local_")) return null
        return clean.takeIf { it.all(Char::isDigit) && it.toLongOrNull()?.let { n -> n > 0L } == true }
    }

    fun extractNumericEventId(indicatorOrEventId: String?): String? {
        val clean = indicatorOrEventId?.trim().orEmpty()
        if (clean.isEmpty()) return null
        val beforeUnderscore = clean.substringBefore('_')
        return beforeUnderscore.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    }
}
