package com.oanda.litechart.ainews

import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/**
 * Pure Kotlin defensive parser and sanitizer for APIHub Forex Factory responses.
 * Compatible with both Android org.json and JVM org.json:json.
 *
 * Rules:
 * - Never replace null/missing event values with "0".
 * - Preserve unknown impact values (never discard them).
 * - Parse offset-aware timestamps accurately and format in Asia/Kolkata without fixed offsets.
 * - Sanitize HTML/scripts out of all text fields.
 * - Validate external URLs strictly (https/http only).
 */
object ForexFactoryParser {
    val IST_ZONE: ZoneId = ZoneId.of("Asia/Kolkata")
    private val IST_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("hh:mm a", Locale.US)
    private val IST_DATE_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd MMM, hh:mm a 'IST'", Locale.US)
    private val HUMAN_DATE_TIME_FORMATTERS: List<DateTimeFormatter> = listOf(
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("MMM d, yyyy h:mma").toFormatter(Locale.US),
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("MMM d, yyyy h:mm a").toFormatter(Locale.US),
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("MMM d, yyyy HH:mm[:ss]").toFormatter(Locale.US),
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("d MMM yyyy HH:mm[:ss]").toFormatter(Locale.US),
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("yyyy-MM-dd h:mma").toFormatter(Locale.US),
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("yyyy-MM-dd h:mm a").toFormatter(Locale.US)
    )
    private val HUMAN_DATE_ONLY_FORMATTERS: List<DateTimeFormatter> = listOf(
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("MMM d, yyyy").toFormatter(Locale.US),
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("d MMM yyyy").toFormatter(Locale.US)
    )
    private val SCRIPT_STYLE_REGEX = Regex("(?is)<(script|style)[^>]*>.*?</\\1>")
    private val HTML_TAG_REGEX = Regex("<[^>]+>")
    private val MULTI_WS_REGEX = Regex("[ \\t\\r]+")
    private val MULTI_NL_REGEX = Regex("\\n{3,}")
    private val SAFE_URL_REGEX = Regex("^https?://[^\\s<>\"']+$", RegexOption.IGNORE_CASE)

    fun extractApiError(rawJson: String): String? {
        val trimmed = rawJson.trim()
        if (!trimmed.startsWith("{")) return null
        return try {
            val obj = JSONObject(trimmed)
            val errVal = obj.opt("error")
            if (errVal != null && errVal != JSONObject.NULL) {
                val msg = when (errVal) {
                    is Boolean -> if (errVal) "APIHub reported an error." else null
                    is JSONObject -> optNonBlank(errVal, "message", "detail", "error")
                    is String -> errVal.trim().takeIf { it.isNotEmpty() }
                    else -> errVal.toString().trim().takeIf { it.isNotEmpty() }
                }
                if (!msg.isNullOrBlank()) return sanitizeText(msg).take(220)
            }
            val errsArr = obj.optJSONArray("errors")
            if (errsArr != null && errsArr.length() > 0) {
                val first = errsArr.opt(0)
                val msg = when (first) {
                    is JSONObject -> optNonBlank(first, "message", "detail")
                    is String -> first.trim().takeIf { it.isNotEmpty() }
                    else -> null
                }
                if (!msg.isNullOrBlank()) return sanitizeText(msg).take(220)
            }
            val status = optNonBlank(obj, "status")?.lowercase(Locale.US)
            val success = if (obj.has("success") && !obj.isNull("success")) obj.optBoolean("success", true) else true
            if (!success || status == "error" || status == "fail" || status == "failed") {
                val msg = optNonBlank(obj, "message", "detail", "reason") ?: "APIHub returned an error status."
                return sanitizeText(msg).take(220)
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    fun extractArray(rawJson: String, vararg candidateKeys: String): JSONArray? {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return null
        return try {
            if (trimmed.startsWith("[")) {
                JSONArray(trimmed)
            } else {
                val obj = JSONObject(trimmed)
                for (key in candidateKeys) {
                    val arr = obj.optJSONArray(key)
                    if (arr != null) return arr
                    val nested = obj.optJSONObject(key)
                    if (nested != null) {
                        for (innerKey in candidateKeys) {
                            val innerArr = nested.optJSONArray(innerKey)
                            if (innerArr != null) return innerArr
                        }
                    }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun parseCalendarEvents(
        rawJson: String,
        cacheDate: String,
        retrievedAtMs: Long = System.currentTimeMillis()
    ): List<CalendarEvent> {
        val arr = extractArray(rawJson, "events", "data", "items", "results", "calendar")
            ?: return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<CalendarEvent>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val rawName = optNonBlank(obj, "name", "title", "event", "event_name") ?: continue
            val title = sanitizeText(optNonBlank(obj, "title", "name", "event", "event_name") ?: rawName)
            val name = sanitizeText(rawName)
            val currency = sanitizeText(optNonBlank(obj, "currency", "country", "ccy") ?: "ALL")
                .uppercase(Locale.US)
            val rawImpact = sanitizeText(optNonBlank(obj, "impact", "importance", "impact_level") ?: "")
            val impact = CalendarImpact.fromRaw(rawImpact)

            val datetimeIso = optNonBlank(obj, "datetime", "date_time", "timestamp", "iso_date", "release_time")
            val rawDate = optNonBlank(obj, "date", "event_date")
            val rawTime = optNonBlank(obj, "time", "event_time", "time_label")
            val parsedEpochMs = parseEpochMs(datetimeIso) ?: parseEpochMs(rawDate, rawTime)

            val istDate = if (parsedEpochMs != null) {
                Instant.ofEpochMilli(parsedEpochMs).atZone(IST_ZONE).toLocalDate().toString()
            } else {
                rawDate?.take(10)?.takeIf { it.matches(Regex("^\\d{4}-\\d{2}-\\d{2}$")) } ?: cacheDate
            }

            val lowerTime = (rawTime ?: "").lowercase(Locale.US)
            val isAllDay = obj.optBoolean("all_day", false) ||
                obj.optBoolean("is_all_day", false) ||
                lowerTime.contains("all day") ||
                lowerTime.contains("all-day") ||
                lowerTime.contains("tentative") ||
                impact == CalendarImpact.HOLIDAY && (rawTime.isNullOrBlank() || lowerTime.contains("day"))

            val timeLabel = when {
                isAllDay -> if (lowerTime.contains("tentative")) "Tentative" else "All Day"
                parsedEpochMs != null -> Instant.ofEpochMilli(parsedEpochMs).atZone(IST_ZONE).format(IST_TIME_FMT) + " IST"
                !rawTime.isNullOrBlank() -> sanitizeText(rawTime)
                else -> "All Day"
            }

            val eventId = optNonBlank(obj, "event_id", "id", "eventId")
                ?: "${istDate}_${currency}_${name.lowercase(Locale.US)}_${rawTime.orEmpty()}".hashCode().toUInt().toString()
            if (!seen.add(eventId)) continue

            val indicatorId = optNonBlank(obj, "indicator_id", "indicatorId", "series_id")
            val actual = optDisplayMetric(obj, "actual", "actual_value")
            val forecast = optDisplayMetric(obj, "forecast", "forecast_value", "consensus")
            val previous = optDisplayMetric(obj, "previous", "previous_value")
            val revisedPrevious = optDisplayMetric(obj, "revised_previous", "revisedPrevious", "revised")
            val actualVsForecast = optDisplayMetric(obj, "actual_vs_forecast", "actualVsForecast", "surprise")
            val revisionDirection = optNonBlank(obj, "revision_direction", "revisionDirection")
                ?.let { sanitizeText(it) }
            val notice = optNonBlank(obj, "notice", "note", "notes", "detail", "description")
                ?.let { sanitizeText(it) }
            val historyAvailable = when {
                obj.has("history_available") && !obj.isNull("history_available") -> obj.optBoolean("history_available")
                obj.has("has_history") && !obj.isNull("has_history") -> obj.optBoolean("has_history")
                obj.has("historyAvailable") && !obj.isNull("historyAvailable") -> obj.optBoolean("historyAvailable")
                else -> null
            }

            out.add(
                CalendarEvent(
                    eventId = eventId,
                    indicatorId = indicatorId,
                    name = name,
                    title = title,
                    currency = currency,
                    impact = impact,
                    rawImpact = rawImpact.ifBlank { "Unknown" },
                    date = istDate,
                    time = rawTime?.let { sanitizeText(it) },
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
                    historyAvailable = historyAvailable,
                    cacheDate = cacheDate,
                    retrievedAtMs = retrievedAtMs
                )
            )
        }
        return sortCalendarEvents(out)
    }

    /**
     * Timed events sorted chronologically first, then all-day/holiday events sorted by currency & title.
     */
    fun sortCalendarEvents(events: List<CalendarEvent>): List<CalendarEvent> {
        return events.sortedWith(
            compareBy<CalendarEvent>(
                { it.isAllDay },
                { it.epochMs ?: Long.MAX_VALUE },
                { it.currency },
                { it.title.lowercase(Locale.US) }
            )
        )
    }

    fun parseNewsStories(
        rawJson: String,
        retrievedAtMs: Long = System.currentTimeMillis()
    ): List<NewsStory> {
        val arr = extractArray(rawJson, "stories", "data", "news", "items", "results", "articles")
            ?: return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<NewsStory>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val story = parseSingleStoryObject(obj, retrievedAtMs) ?: continue
            if (seen.add(story.storyId)) out.add(story)
        }
        return out.sortedByDescending { it.publishedAtMs ?: it.retrievedAtMs }
    }

    fun parseSingleStory(
        rawJson: String,
        retrievedAtMs: Long = System.currentTimeMillis()
    ): NewsStory? {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return null
        return try {
            val root = JSONObject(trimmed)
            val candidate = root.optJSONObject("story")
                ?: root.optJSONObject("data")
                ?: root.optJSONObject("item")
                ?: root
            parseSingleStoryObject(candidate, retrievedAtMs)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseSingleStoryObject(obj: JSONObject, retrievedAtMs: Long): NewsStory? {
        val rawHeadline = optNonBlank(obj, "headline", "title", "name") ?: return null
        val headline = sanitizeText(rawHeadline)
        if (headline.isBlank()) return null

        val realId = optNonBlank(obj, "story_id", "storyId", "id")
        val storyId = realId ?: "local_${headline.lowercase(Locale.US).hashCode().toUInt()}"
        val summary = optNonBlank(obj, "preview", "summary", "excerpt", "description", "snippet")
            ?.let { sanitizeText(it) }
        val mainBody = optNonBlank(obj, "body", "content", "text", "full_text", "article")
            ?.let { sanitizeText(it) }

        val extraSections = ArrayList<String>()
        val updatesArr = obj.optJSONArray("updates")
        if (updatesArr != null && updatesArr.length() > 0) {
            val updateLines = ArrayList<String>()
            for (j in 0 until updatesArr.length()) {
                val u = updatesArr.opt(j) ?: continue
                val line = when (u) {
                    is JSONObject -> {
                        val txt = optNonBlank(u, "text", "message", "body", "update", "content", "title")
                        val dt = optNonBlank(u, "date", "time", "published_at")
                        if (!txt.isNullOrBlank()) {
                            val cleanTxt = sanitizeText(txt)
                            if (!dt.isNullOrBlank()) "[${sanitizeText(dt)}] $cleanTxt" else cleanTxt
                        } else null
                    }
                    is String -> u.trim().takeIf { it.isNotEmpty() }?.let { sanitizeText(it) }
                    else -> null
                }
                if (!line.isNullOrBlank()) updateLines.add("• $line")
            }
            if (updateLines.isNotEmpty()) {
                extraSections.add("Updates:\n" + updateLines.joinToString("\n"))
            }
        }

        val xPostVal = obj.opt("x_post")
        if (xPostVal != null && xPostVal != JSONObject.NULL) {
            val xText = when (xPostVal) {
                is JSONObject -> {
                    val author = optNonBlank(xPostVal, "author", "username", "handle", "name")
                    val content = optNonBlank(xPostVal, "text", "content", "body", "message")
                    if (!content.isNullOrBlank()) {
                        val clean = sanitizeText(content)
                        if (!author.isNullOrBlank()) "@${sanitizeText(author).removePrefix("@")}: $clean" else clean
                    } else null
                }
                is String -> xPostVal.trim().takeIf { it.isNotEmpty() }?.let { sanitizeText(it) }
                else -> null
            }
            if (!xText.isNullOrBlank()) {
                extraSections.add("X Post:\n$xText")
            }
        }

        val linkedEventsArr = obj.optJSONArray("linked_events")
        if (linkedEventsArr != null && linkedEventsArr.length() > 0) {
            val linkedLines = ArrayList<String>()
            for (j in 0 until linkedEventsArr.length()) {
                val ev = linkedEventsArr.opt(j) ?: continue
                val line = when (ev) {
                    is JSONObject -> {
                        val title = optNonBlank(ev, "title", "name", "event")
                        val ccy = optNonBlank(ev, "currency", "country")
                        val imp = optNonBlank(ev, "impact")
                        if (!title.isNullOrBlank()) {
                            listOfNotNull(
                                ccy?.let { sanitizeText(it).uppercase(Locale.US) },
                                sanitizeText(title),
                                imp?.let { "(${sanitizeText(it)})" }
                            ).joinToString(" ")
                        } else null
                    }
                    is String -> ev.trim().takeIf { it.isNotEmpty() }?.let { sanitizeText(it) }
                    else -> null
                }
                if (!line.isNullOrBlank()) linkedLines.add("• $line")
            }
            if (linkedLines.isNotEmpty()) {
                extraSections.add("Linked Calendar Events:\n" + linkedLines.joinToString("\n"))
            }
        }

        val body = buildList {
            if (!mainBody.isNullOrBlank()) add(mainBody)
            addAll(extraSections)
        }.joinToString("\n\n").ifBlank { null }

        val source = optNonBlank(obj, "source", "publisher", "author", "provider")
            ?.let { sanitizeText(it) }
        val publishedIso = optNonBlank(
            obj,
            "published_at", "publishedAt", "published", "timestamp", "time", "date", "created_at"
        )
        val publishedMs = parseEpochMs(publishedIso)
            ?: obj.optLong("published_ms", 0L).takeIf { it > 0L }
        val rawUrl = optNonBlank(obj, "url", "article_url", "articleUrl", "link", "source_url")
        val safeUrl = sanitizeExternalUrl(rawUrl)

        val categories = ArrayList<String>()
        val catArr = obj.optJSONArray("categories") ?: obj.optJSONArray("tags") ?: obj.optJSONArray("topics")
        if (catArr != null) {
            for (j in 0 until catArr.length()) {
                val item = catArr.optString(j, "").trim()
                if (item.isNotEmpty()) categories.add(sanitizeText(item))
            }
        } else {
            optNonBlank(obj, "category", "topic")?.let {
                categories.add(sanitizeText(it))
            }
        }

        val instruments = ArrayList<String>()
        val instArr = obj.optJSONArray("instruments")
        if (instArr != null) {
            for (j in 0 until instArr.length()) {
                val item = instArr.opt(j) ?: continue
                val label = when (item) {
                    is JSONObject -> optNonBlank(item, "symbol", "name", "pair", "instrument", "code")
                    is String -> item.trim().takeIf { it.isNotEmpty() }
                    else -> null
                }
                if (!label.isNullOrBlank()) {
                    val clean = sanitizeText(label)
                    instruments.add(clean)
                    categories.add(clean)
                }
            }
        }

        val explicitCurrency = optNonBlank(obj, "currency", "ccy", "pair", "instrument")
            ?.let { sanitizeText(it).uppercase(Locale.US) }
        val currency = explicitCurrency ?: instruments.firstOrNull()
            ?.takeIf { it.length <= 10 }
            ?.uppercase(Locale.US)
        val impact = optNonBlank(obj, "impact", "importance")?.let { sanitizeText(it) }

        val commentCount = when {
            obj.has("comment_count") && !obj.isNull("comment_count") -> obj.optInt("comment_count", -1).takeIf { it >= 0 }
            obj.has("commentCount") && !obj.isNull("commentCount") -> obj.optInt("commentCount", -1).takeIf { it >= 0 }
            obj.has("comments_count") && !obj.isNull("comments_count") -> obj.optInt("comments_count", -1).takeIf { it >= 0 }
            obj.has("comments") && !obj.isNull("comments") -> obj.optInt("comments", -1).takeIf { it >= 0 }
            else -> null
        }

        return NewsStory(
            storyId = storyId,
            headline = headline,
            summary = summary,
            body = body,
            source = source,
            publishedAtIso = publishedIso,
            publishedAtMs = publishedMs,
            articleUrl = safeUrl,
            currency = currency,
            categories = categories.distinct(),
            impact = impact,
            commentCount = commentCount,
            retrievedAtMs = retrievedAtMs
        )
    }

    fun isRealApiHubStoryId(storyId: String): Boolean {
        val clean = storyId.trim()
        if (clean.isEmpty() || clean.startsWith("local_")) return false
        val num = clean.toLongOrNull() ?: return false
        return num > 0L
    }

    fun hasStoryDetail(story: NewsStory): Boolean {
        return (story.detailFetchedAtMs != null && story.detailFetchedAtMs > 0L) ||
            (!story.body.isNullOrBlank() && story.body.length > 220)
    }

    /**
     * Matches a news story against a currency/instrument filter pill, including multi-currency
     * instrument tags stored in [NewsStory.categories] (e.g. "EUR/USD", "Gold/USD").
     */
    fun storyMatchesCurrency(story: NewsStory, currencyFilter: String): Boolean {
        val f = currencyFilter.trim()
        if (f.isEmpty() || f.equals("ALL", ignoreCase = true)) return true
        if (story.currency.equals(f, ignoreCase = true)) return true
        val regex = Regex("(?<![A-Za-z0-9])${Regex.escape(f)}(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
        if (!story.currency.isNullOrBlank() && regex.containsMatchIn(story.currency)) return true
        return story.categories.any { cat -> regex.containsMatchIn(cat) }
    }

    /**
     * Returns the Monday..Sunday (inclusive) IST week range covering [dateStr] (YYYY-MM-DD).
     */
    fun weekRangeIst(dateStr: String): Pair<String, String> {
        val base = try {
            LocalDate.parse(dateStr)
        } catch (_: Exception) {
            LocalDate.now(IST_ZONE)
        }
        val monday = base.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val sunday = monday.plusDays(6)
        return monday.toString() to sunday.toString()
    }

    fun formatIstDateTime(epochMs: Long?): String {
        if (epochMs == null || epochMs <= 0L) return "Time unavailable"
        return Instant.ofEpochMilli(epochMs).atZone(IST_ZONE).format(IST_DATE_TIME_FMT)
    }

    fun todayIstDateString(nowMs: Long = System.currentTimeMillis()): String =
        Instant.ofEpochMilli(nowMs).atZone(IST_ZONE).toLocalDate().toString()

    fun parseEpochMs(primary: String?, secondaryTime: String? = null): Long? {
        val raw = primary?.trim().orEmpty()
        if (raw.isEmpty()) return null
        // Pure numeric epoch seconds or milliseconds
        if (raw.all { it.isDigit() }) {
            val n = raw.toLongOrNull() ?: return null
            return if (n in 1_000_000_000L..9_999_999_999L) n * 1000L
            else if (n > 100_000_000_000L) n
            else null
        }
        // Offset-aware ISO-8601
        try {
            return OffsetDateTime.parse(raw).toInstant().toEpochMilli()
        } catch (_: Exception) {}
        try {
            return ZonedDateTime.parse(raw).toInstant().toEpochMilli()
        } catch (_: Exception) {}
        try {
            return Instant.parse(raw).toEpochMilli()
        } catch (_: Exception) {}
        // RFC-1123 (e.g. "Mon, 28 Dec 2026 15:30:00 GMT")
        try {
            return ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        } catch (_: Exception) {}
        // Local date-time (already requested in Asia/Kolkata)
        try {
            return LocalDateTime.parse(raw.replace(' ', 'T')).atZone(IST_ZONE).toInstant().toEpochMilli()
        } catch (_: Exception) {}
        // Common human-readable news date-time formats (interpreted in Asia/Kolkata when zone omitted)
        val normalizedRaw = MULTI_WS_REGEX.replace(raw, " ")
        for (fmt in HUMAN_DATE_TIME_FORMATTERS) {
            try {
                return LocalDateTime.parse(normalizedRaw, fmt).atZone(IST_ZONE).toInstant().toEpochMilli()
            } catch (_: Exception) {}
        }
        // Human-readable date-only fallback when paired time is absent
        val t = secondaryTime?.trim().orEmpty()
        if (t.isEmpty()) {
            for (fmt in HUMAN_DATE_ONLY_FORMATTERS) {
                try {
                    return LocalDate.parse(normalizedRaw, fmt).atStartOfDay(IST_ZONE).toInstant().toEpochMilli()
                } catch (_: Exception) {}
            }
        }
        // Combine date + HH:mm (24h or 12h) in Asia/Kolkata
        if (raw.matches(Regex("^\\d{4}-\\d{2}-\\d{2}$")) && t.isNotEmpty()) {
            val date = try { LocalDate.parse(raw) } catch (_: Exception) { return null }
            val lower = t.lowercase(Locale.US)
            if (lower.contains("day") || lower.contains("tentative")) return null
            val match24 = Regex("^(\\d{1,2}):(\\d{2})(?::(\\d{2}))?$").matchEntire(t)
            if (match24 != null) {
                val h = match24.groupValues[1].toIntOrNull() ?: return null
                val m = match24.groupValues[2].toIntOrNull() ?: return null
                val s = match24.groupValues[3].toIntOrNull() ?: 0
                if (h in 0..23 && m in 0..59 && s in 0..59) {
                    return date.atTime(h, m, s).atZone(IST_ZONE).toInstant().toEpochMilli()
                }
            }
            val match12 = Regex("^(\\d{1,2}):(\\d{2})\\s*(am|pm)$", RegexOption.IGNORE_CASE).matchEntire(t)
            if (match12 != null) {
                var h = match12.groupValues[1].toIntOrNull() ?: return null
                val m = match12.groupValues[2].toIntOrNull() ?: return null
                val ampm = match12.groupValues[3].lowercase(Locale.US)
                if (h !in 1..12 || m !in 0..59) return null
                if (ampm == "pm" && h != 12) h += 12
                if (ampm == "am" && h == 12) h = 0
                return date.atTime(h, m).atZone(IST_ZONE).toInstant().toEpochMilli()
            }
        }
        return null
    }

    private val NUMERIC_HEX_ENTITY = Regex("&#[xX]([0-9A-Fa-f]{1,6});")
    private val NUMERIC_DEC_ENTITY = Regex("&#([0-9]{1,7});")

    /**
     * Strips script/style blocks, HTML tags, decodes named & numeric entities, and normalizes whitespace.
     */
    fun sanitizeText(input: String): String {
        if (input.isEmpty()) return ""
        val noScripts = SCRIPT_STYLE_REGEX.replace(input, " ")
        val noTags = HTML_TAG_REGEX.replace(noScripts, " ")
        var decoded = noTags
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
            .replace("&rsquo;", "\u2019")
            .replace("&lsquo;", "\u2018")
            .replace("&rdquo;", "\u201D")
            .replace("&ldquo;", "\u201C")
            .replace("&mdash;", "\u2014")
            .replace("&ndash;", "\u2013")
            .replace("&hellip;", "\u2026")
            .replace("&copy;", "\u00A9")
            .replace("&reg;", "\u00AE")
            .replace("&trade;", "\u2122")
            .replace("&euro;", "\u20AC")
            .replace("&pound;", "\u00A3")
            .replace("&yen;", "\u00A5")
            .replace("&cent;", "\u00A2")
            .replace("&plusmn;", "\u00B1")
            .replace("&times;", "\u00D7")
            .replace("&divide;", "\u00F7")
            .replace("\u0000", "")
        decoded = NUMERIC_HEX_ENTITY.replace(decoded) { m ->
            val cp = m.groupValues[1].toIntOrNull(16)
            if (cp != null && cp in 1..0x10FFFF && !Character.isISOControl(cp)) {
                String(Character.toChars(cp))
            } else m.value
        }
        decoded = NUMERIC_DEC_ENTITY.replace(decoded) { m ->
            val cp = m.groupValues[1].toIntOrNull(10)
            if (cp != null && cp in 1..0x10FFFF && !Character.isISOControl(cp)) {
                String(Character.toChars(cp))
            } else m.value
        }
        return MULTI_NL_REGEX.replace(MULTI_WS_REGEX.replace(decoded, " "), "\n\n").trim()
    }

    /**
     * Strictly allows only valid http:// or https:// URLs without control characters.
     */
    fun sanitizeExternalUrl(raw: String?): String? {
        val url = raw?.trim().orEmpty()
        if (url.isEmpty() || !SAFE_URL_REGEX.matches(url)) return null
        return url
    }

    private fun optNonBlank(obj: JSONObject, vararg keys: String): String? {
        for (key in keys) {
            if (!obj.has(key) || obj.isNull(key)) continue
            val v = obj.optString(key, "").trim()
            if (v.isNotEmpty() && !v.equals("null", ignoreCase = true)) return v
        }
        return null
    }

    private fun optDisplayMetric(obj: JSONObject, vararg keys: String): String? {
        for (key in keys) {
            if (!obj.has(key) || obj.isNull(key)) continue
            val raw = obj.opt(key) ?: continue
            val text = raw.toString().trim()
            if (text.isEmpty() || text.equals("null", ignoreCase = true)) continue
            return sanitizeText(text)
        }
        return null
    }
}
