package com.oanda.litechart.ainews

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class ForexFactoryParserTest {

    @Test
    fun parsesAllImpactsNullValuesAllDayAndIstConversion() {
        val json = """
            {
              "events": [
                {
                  "id": "e1",
                  "title": "US CPI m/m",
                  "currency": "USD",
                  "impact": "High",
                  "datetime": "2026-05-12T12:30:00Z",
                  "actual": null,
                  "forecast": "0.3%",
                  "previous": "0.2%"
                },
                {
                  "id": "e2",
                  "title": "EUR Bank Holiday",
                  "currency": "EUR",
                  "impact": "Holiday",
                  "date": "2026-05-12",
                  "time": "All Day"
                },
                {
                  "id": "e3",
                  "title": "Mystery Speech",
                  "currency": "GBP",
                  "impact": "SpecialTier",
                  "datetime": "2026-05-12T10:00:00Z"
                },
                {
                  "id": "e4",
                  "title": "AUD Retail",
                  "currency": "AUD",
                  "impact": "Medium",
                  "datetime": "2026-05-12T01:30:00Z"
                },
                {
                  "id": "e5",
                  "title": "JPY Sentiment",
                  "currency": "JPY",
                  "impact": "Low",
                  "datetime": "2026-05-12T05:00:00Z"
                }
              ]
            }
        """.trimIndent()

        val events = ForexFactoryParser.parseCalendarEvents(json, cacheDate = "2026-05-12")
        assertEquals(5, events.size)

        // All-day holiday should sort AFTER timed events
        assertTrue(events.last().isAllDay)
        assertEquals(CalendarImpact.HOLIDAY, events.last().impact)

        val cpi = events.first { it.eventId == "e1" }
        assertEquals(CalendarImpact.HIGH, cpi.impact)
        assertNull(cpi.actual)
        assertEquals("Pending", cpi.displayActual())
        assertEquals("0.3%", cpi.displayForecast())
        assertEquals("0.2%", cpi.displayPrevious())
        // 12:30 UTC == 06:00 PM IST
        assertEquals("06:00 PM IST", cpi.timeLabel)

        val unk = events.first { it.eventId == "e3" }
        assertEquals(CalendarImpact.UNKNOWN, unk.impact)
        assertEquals("SpecialTier", unk.rawImpact)

        assertEquals(CalendarImpact.MEDIUM, events.first { it.eventId == "e4" }.impact)
        assertEquals(CalendarImpact.LOW, events.first { it.eventId == "e5" }.impact)
    }

    @Test
    fun parsesNewsDeduplicatesSanitizesHtmlAndRejectsUnsafeUrls() {
        val json = """
            [
              {
                "id": "n1",
                "title": "<b>Gold</b> jumps on yield drop <script>alert(1)</script>",
                "summary": "Treasury yields &amp; USD fell.",
                "source": "ForexWire",
                "url": "https://www.forexfactory.com/news/123",
                "currency": "usd",
                "published_at": "2026-05-12T08:00:00Z"
              },
              {
                "id": "n1",
                "title": "Duplicate story should be skipped"
              },
              {
                "id": "n2",
                "title": "Unsafe link test",
                "url": "javascript:alert(1)"
              }
            ]
        """.trimIndent()

        val stories = ForexFactoryParser.parseNewsStories(json)
        assertEquals(2, stories.size)
        val n1 = stories.first { it.storyId == "n1" }
        assertFalse(n1.headline.contains("<script>"))
        assertFalse(n1.headline.contains("alert(1)"))
        assertEquals("Treasury yields & USD fell.", n1.summary)
        assertEquals("https://www.forexfactory.com/news/123", n1.articleUrl)
        assertEquals("USD", n1.currency)

        val n2 = stories.first { it.storyId == "n2" }
        assertNull(n2.articleUrl)
    }

    @Test
    fun invalidJsonReturnsEmptyWithoutThrowing() {
        assertTrue(ForexFactoryParser.parseCalendarEvents("{broken", "2026-05-12").isEmpty())
        assertTrue(ForexFactoryParser.parseNewsStories("not json at all").isEmpty())
        assertNull(ForexFactoryParser.parseSingleStory("<html>500</html>"))
    }

    @Test
    fun extractsApiErrorsAndDecodesEntities() {
        assertNull(ForexFactoryParser.extractApiError("""{"error":false,"events":[]}"""))
        assertNull(ForexFactoryParser.extractApiError("""{"status":"ok","data":[]}"""))
        assertEquals("Rate limited", ForexFactoryParser.extractApiError("""{"error":"Rate limited"}"""))
        assertEquals("Bad key", ForexFactoryParser.extractApiError("""{"success":false,"message":"Bad key"}"""))

        val decoded = ForexFactoryParser.sanitizeText("Fed&rsquo;s shift &mdash; Gold &#8217;26 &#x27;rally&#x27;")
        assertEquals("Fed\u2019s shift \u2014 Gold \u201926 'rally'", decoded)
    }
}
