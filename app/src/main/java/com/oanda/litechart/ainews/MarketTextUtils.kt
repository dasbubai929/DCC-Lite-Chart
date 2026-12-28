package com.oanda.litechart.ainews

import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/**
 * Pure Kotlin shared text, URL, timezone, and error utilities for Market AI providers.
 *
 * Key guarantees:
 * - UTC timestamps converted cleanly to Asia/Kolkata (IST) for display.
 * - Naive timestamps without timezone offset default to UTC (never silently assumed IST).
 * - HTML stripping removes real HTML tags & script/style blocks WITHOUT corrupting
 *   plain-text math comparisons like "CPI < 0.3% and yields > 4.2%".
 * - External URLs strictly allow http:// and https:// only.
 */
object MarketTextUtils {
    val IST_ZONE: ZoneId = ZoneId.of("Asia/Kolkata")
    val UTC_ZONE: ZoneId = ZoneOffset.UTC
    private val IST_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("hh:mm a", Locale.US)
    private val IST_DATE_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd MMM, hh:mm a 'IST'", Locale.US)

    private val HUMAN_DATE_TIME_FORMATTERS: List<DateTimeFormatter> = listOf(
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("MMM d, yyyy h:mma").toFormatter(Locale.US),
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("MMM d, yyyy h:mm a").toFormatter(Locale.US),
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("MMM d, yyyy HH:mm[:ss]").toFormatter(Locale.US),
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("d MMM yyyy HH:mm[:ss]").toFormatter(Locale.US),
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("yyyy-MM-dd HH:mm[:ss]").toFormatter(Locale.US),
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("yyyy-MM-dd h:mma").toFormatter(Locale.US),
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("yyyy-MM-dd h:mm a").toFormatter(Locale.US)
    )
    private val HUMAN_DATE_ONLY_FORMATTERS: List<DateTimeFormatter> = listOf(
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("MMM d, yyyy").toFormatter(Locale.US),
        DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("d MMM yyyy").toFormatter(Locale.US),
        DateTimeFormatter.ISO_LOCAL_DATE
    )

    private val SCRIPT_STYLE_REGEX = Regex("(?is)<(script|style)[^>]*>.*?</\\1>")
    private val HTML_COMMENT_REGEX = Regex("(?s)<!--.*?-->")
    // Only match actual HTML tags (letter after < or /), preserving plain-text "< 0.3%" / "> 4.2%".
    private val REAL_HTML_TAG_REGEX = Regex("</?[a-zA-Z][a-zA-Z0-9:-]*(?:\\s+(?:[^<>\"']|\"[^\"]*\"|'[^']*')*)?/?>")
    private val BLOCK_TAG_BREAK_REGEX = Regex("(?i)</?(?:p|div|br|li|h[1-6]|tr|blockquote)(?:\\s+[^<>]*)?/?>")
    private val MULTI_WS_REGEX = Regex("[ \\t\\r]+")
    private val MULTI_NL_REGEX = Regex("\\n{3,}")
    private val SAFE_URL_REGEX = Regex("^https?://[^\\s<>\"'\\u0000-\\u001F\\u007F]+$", RegexOption.IGNORE_CASE)
    private val NUMERIC_HEX_ENTITY = Regex("&#[xX]([0-9A-Fa-f]{1,6});")
    private val NUMERIC_DEC_ENTITY = Regex("&#([0-9]{1,7});")

    fun formatIstTime(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).atZone(IST_ZONE).format(IST_TIME_FMT) + " IST"

    fun formatIstDateTime(epochMs: Long?): String {
        if (epochMs == null || epochMs <= 0L) return "Time unavailable"
        return Instant.ofEpochMilli(epochMs).atZone(IST_ZONE).format(IST_DATE_TIME_FMT)
    }

    fun todayIstDateString(nowMs: Long = System.currentTimeMillis()): String =
        Instant.ofEpochMilli(nowMs).atZone(IST_ZONE).toLocalDate().toString()

    fun istDateString(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).atZone(IST_ZONE).toLocalDate().toString()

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

    /**
     * Parses an API timestamp into epoch milliseconds.
     * Offset-aware strings (ISO-8601 Z/+HH:MM, RFC-1123, epoch s/ms) are exact.
     * Naive timestamps without a timezone offset default to UTC when [assumeUtcIfNoZone] is true.
     */
    fun parseEpochMs(
        primary: String?,
        secondaryTime: String? = null,
        assumeUtcIfNoZone: Boolean = true
    ): Long? {
        val raw = primary?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val fallbackZone = if (assumeUtcIfNoZone) UTC_ZONE else IST_ZONE

        // Pure numeric epoch seconds or milliseconds
        if (raw.all { it.isDigit() }) {
            val n = raw.toLongOrNull() ?: return null
            return when {
                n in 1_000_000_000L..9_999_999_999L -> n * 1000L
                n > 100_000_000_000L -> n
                else -> null
            }
        }
        // Offset-aware ISO-8601
        try { return OffsetDateTime.parse(raw).toInstant().toEpochMilli() } catch (_: Exception) {}
        try { return ZonedDateTime.parse(raw).toInstant().toEpochMilli() } catch (_: Exception) {}
        try { return Instant.parse(raw).toEpochMilli() } catch (_: Exception) {}
        // RFC-1123
        try { return ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() } catch (_: Exception) {}
        // Naive ISO local date-time
        try { return LocalDateTime.parse(raw.replace(' ', 'T')).atZone(fallbackZone).toInstant().toEpochMilli() } catch (_: Exception) {}

        val normalizedRaw = MULTI_WS_REGEX.replace(raw, " ")
        for (fmt in HUMAN_DATE_TIME_FORMATTERS) {
            try { return LocalDateTime.parse(normalizedRaw, fmt).atZone(fallbackZone).toInstant().toEpochMilli() } catch (_: Exception) {}
        }

        // Date + separate time string
        val t = secondaryTime?.trim().orEmpty()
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
                    return date.atTime(h, m, s).atZone(fallbackZone).toInstant().toEpochMilli()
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
                return date.atTime(h, m).atZone(fallbackZone).toInstant().toEpochMilli()
            }
        }

        if (t.isEmpty()) {
            for (fmt in HUMAN_DATE_ONLY_FORMATTERS) {
                try { return LocalDate.parse(normalizedRaw, fmt).atStartOfDay(fallbackZone).toInstant().toEpochMilli() } catch (_: Exception) {}
            }
        }
        return null
    }

    /**
     * Strips script/style blocks, HTML comments, and real HTML tags while preserving
     * plain-text angle-bracket comparisons (e.g. "CPI < 0.3% and yields > 4.2%").
     */
    fun sanitizeText(input: String): String {
        if (input.isEmpty()) return ""
        val noScripts = SCRIPT_STYLE_REGEX.replace(input, " ")
        val noComments = HTML_COMMENT_REGEX.replace(noScripts, " ")
        val withBreaks = BLOCK_TAG_BREAK_REGEX.replace(noComments, "\n")
        val noTags = REAL_HTML_TAG_REGEX.replace(withBreaks, " ")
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
        val cleanedLines = decoded.lineSequence().map { MULTI_WS_REGEX.replace(it, " ").trim() }.joinToString("\n")
        return MULTI_NL_REGEX.replace(cleanedLines, "\n\n").trim()
    }

    /**
     * Strictly allows valid http:// or https:// URLs without control characters or quotes.
     */
    fun sanitizeExternalUrl(raw: String?): String? {
        val url = raw?.trim().orEmpty()
        if (url.isEmpty() || !SAFE_URL_REGEX.matches(url)) return null
        return url
    }

    /**
     * Strictly allows valid https:// image URLs only.
     */
    fun sanitizeImageUrl(raw: String?): String? {
        val url = sanitizeExternalUrl(raw) ?: return null
        return if (url.startsWith("https://", ignoreCase = true)) url else null
    }

    fun parseRetryAfterMs(header: String?): Long? {
        val raw = header?.trim() ?: return null
        if (raw.isEmpty()) return null
        val seconds = raw.toLongOrNull()
        if (seconds != null) {
            return if (seconds > 0L) seconds.coerceAtMost(21_600L) * 1000L else null
        }
        return try {
            val dt = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME)
            val diff = dt.toInstant().toEpochMilli() - System.currentTimeMillis()
            if (diff > 0L) diff.coerceAtMost(21_600_000L) else null
        } catch (_: Exception) {
            null
        }
    }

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
            val ok = if (obj.has("ok") && !obj.isNull("ok")) obj.optBoolean("ok", true) else true
            if (!success || !ok || status == "error" || status == "fail" || status == "failed") {
                val msg = optNonBlank(obj, "message", "detail", "reason") ?: "APIHub returned an error status."
                return sanitizeText(msg).take(220)
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    fun extractSafeErrorDetail(body: String): String? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null
        val jsonErr = extractApiError(trimmed)
        if (!jsonErr.isNullOrBlank()) return jsonErr.take(200)
        if (trimmed.startsWith("{")) {
            return try {
                val obj = JSONObject(trimmed)
                val detailVal = obj.opt("detail") ?: obj.opt("message")
                val raw = when (detailVal) {
                    is String -> detailVal
                    is JSONArray -> (0 until detailVal.length()).joinToString("; ") { idx ->
                        val item = detailVal.opt(idx)
                        if (item is JSONObject) item.optString("msg", item.toString()) else item?.toString().orEmpty()
                    }
                    is JSONObject -> detailVal.optString("message", detailVal.optString("msg", ""))
                    else -> ""
                }
                sanitizeText(raw).take(200).ifBlank { null }
            } catch (_: Exception) {
                null
            }
        }
        if (trimmed.startsWith("<")) return null
        return sanitizeText(trimmed).take(160).ifBlank { null }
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

    fun optNonBlank(obj: JSONObject?, vararg keys: String): String? {
        if (obj == null) return null
        for (key in keys) {
            if (!obj.has(key) || obj.isNull(key)) continue
            val raw = obj.opt(key) ?: continue
            val v = raw.toString().trim()
            if (v.isNotEmpty() && !v.equals("null", ignoreCase = true)) return v
        }
        return null
    }

    fun optDisplayMetric(obj: JSONObject?, vararg keys: String): String? {
        if (obj == null) return null
        for (key in keys) {
            if (!obj.has(key) || obj.isNull(key)) continue
            val raw = obj.opt(key) ?: continue
            val text = raw.toString().trim()
            if (text.isEmpty() || text.equals("null", ignoreCase = true)) continue
            return sanitizeText(text)
        }
        return null
    }

    fun optIntOrNull(obj: JSONObject?, vararg keys: String): Int? {
        if (obj == null) return null
        for (key in keys) {
            if (!obj.has(key) || obj.isNull(key)) continue
            val raw = obj.opt(key) ?: continue
            val num = when (raw) {
                is Number -> raw.toInt()
                is String -> raw.trim().toIntOrNull()
                else -> null
            }
            if (num != null) return num
        }
        return null
    }

    fun optLongOrNull(obj: JSONObject?, vararg keys: String): Long? {
        if (obj == null) return null
        for (key in keys) {
            if (!obj.has(key) || obj.isNull(key)) continue
            val raw = obj.opt(key) ?: continue
            val num = when (raw) {
                is Number -> raw.toLong()
                is String -> raw.trim().toLongOrNull()
                else -> null
            }
            if (num != null) return num
        }
        return null
    }

    fun optBooleanOrNull(obj: JSONObject?, vararg keys: String): Boolean? {
        if (obj == null) return null
        for (key in keys) {
            if (!obj.has(key) || obj.isNull(key)) continue
            val raw = obj.opt(key) ?: continue
            when (raw) {
                is Boolean -> return raw
                is String -> when (raw.trim().lowercase(Locale.US)) {
                    "true", "1", "yes" -> return true
                    "false", "0", "no" -> return false
                }
                is Number -> return raw.toInt() != 0
            }
        }
        return null
    }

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

    fun hasStoryDetail(story: NewsStory): Boolean {
        return (story.detailFetchedAtMs != null && story.detailFetchedAtMs > 0L) ||
            (!story.body.isNullOrBlank() && story.body.length > 220)
    }

    fun storyMatchesCurrency(story: NewsStory, currencyFilter: String): Boolean {
        val f = currencyFilter.trim()
        if (f.isEmpty() || f.equals("ALL", ignoreCase = true)) return true
        if (story.currency.equals(f, ignoreCase = true)) return true
        val regex = Regex("(?<![A-Za-z0-9])${Regex.escape(f)}(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
        if (!story.currency.isNullOrBlank() && regex.containsMatchIn(story.currency)) return true
        if (story.relatedSymbols.any { regex.containsMatchIn(it) }) return true
        return story.categories.any { cat -> regex.containsMatchIn(cat) }
    }
}
