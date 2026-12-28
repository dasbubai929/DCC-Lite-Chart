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

    @Test
    fun parsesApiHubStoriesPreviewCommentsInstrumentsAndLocalIdGuard() {
        val listJson = """
            {
              "page": 1,
              "page_size": 30,
              "has_more": true,
              "items": [
                {
                  "id": 1447393,
                  "title": "USD rallies after CPI",
                  "preview": "Core inflation beat expectations by 0.1%.",
                  "source": "ForexLive",
                  "impact": "High",
                  "comments": 14,
                  "instruments": ["EUR/USD", "Gold/USD"],
                  "date": "2026-12-28T10:00:00Z"
                },
                {
                  "title": "No server id headline"
                }
              ]
            }
        """.trimIndent()
        val stories = ForexFactoryParser.parseNewsStories(listJson)
        assertEquals(2, stories.size)
        val real = stories.first { it.storyId == "1447393" }
        assertEquals("Core inflation beat expectations by 0.1%.", real.summary)
        assertEquals(14, real.commentCount)
        assertTrue(real.categories.contains("EUR/USD"))
        assertTrue(real.categories.contains("Gold/USD"))
        assertTrue(ForexFactoryParser.isRealApiHubStoryId(real.storyId))

        val synth = stories.first { it.headline == "No server id headline" }
        assertTrue(synth.storyId.startsWith("local_"))
        assertFalse(ForexFactoryParser.isRealApiHubStoryId(synth.storyId))
    }

    @Test
    fun parsesApiHubStoryDetailUpdatesXPostAndLinkedEvents() {
        val detailJson = """
            {
              "id": 1447393,
              "title": "USD rallies after CPI",
              "source": "Reuters",
              "source_url": "https://example.com/story",
              "text": "Full article paragraph one.",
              "comments": 22,
              "instruments": ["USD"],
              "updates": [{"date": "12:15", "text": "Yields jumped 8 bps."}],
              "x_post": {"author": "FedWatch", "text": "Markets reprice cuts."},
              "linked_events": [{"currency": "USD", "title": "Core CPI m/m", "impact": "High"}]
            }
        """.trimIndent()
        val story = ForexFactoryParser.parseSingleStory(detailJson)!!
        assertEquals("1447393", story.storyId)
        assertEquals("USD", story.currency)
        assertEquals(22, story.commentCount)
        assertEquals("https://example.com/story", story.articleUrl)
        assertTrue(story.body!!.contains("Full article paragraph one."))
        assertTrue(story.body!!.contains("Yields jumped 8 bps."))
        assertTrue(story.body!!.contains("@FedWatch: Markets reprice cuts."))
        assertTrue(story.body!!.contains("Core CPI m/m"))
    }

    @Test
    fun computesMondayToSundayIstWeekRange() {
        // 2026-12-28 is a Monday
        assertEquals("2026-12-28" to "2027-01-03", ForexFactoryParser.weekRangeIst("2026-12-28"))
        // 2026-12-30 is a Wednesday -> same week
        assertEquals("2026-12-28" to "2027-01-03", ForexFactoryParser.weekRangeIst("2026-12-30"))
        // 2027-01-03 is a Sunday -> same week
        assertEquals("2026-12-28" to "2027-01-03", ForexFactoryParser.weekRangeIst("2027-01-03"))
    }

    @Test
    fun matchesCurrencyAcrossMultiCurrencyInstrumentsAndParsesHumanDates() {
        val story = NewsStory(
            storyId = "100",
            headline = "Pair moves",
            summary = null,
            body = null,
            source = null,
            publishedAtIso = null,
            publishedAtMs = null,
            articleUrl = null,
            currency = "EUR/USD",
            categories = listOf("EUR/USD", "Gold/USD"),
            impact = null,
            commentCount = null,
            retrievedAtMs = 1L
        )
        assertTrue(ForexFactoryParser.storyMatchesCurrency(story, "ALL"))
        assertTrue(ForexFactoryParser.storyMatchesCurrency(story, "USD"))
        assertTrue(ForexFactoryParser.storyMatchesCurrency(story, "EUR"))
        assertTrue(ForexFactoryParser.storyMatchesCurrency(story, "EUR/USD"))
        assertFalse(ForexFactoryParser.storyMatchesCurrency(story, "JPY"))

        // RFC-1123 and human-readable news timestamps must parse cleanly
        assertTrue(ForexFactoryParser.parseEpochMs("Mon, 28 Dec 2026 15:30:00 GMT") != null)
        assertTrue(ForexFactoryParser.parseEpochMs("Dec 28, 2026 3:30pm") != null)
        assertTrue(ForexFactoryParser.parseEpochMs("Dec 28, 2026 15:30") != null)
        assertTrue(ForexFactoryParser.parseEpochMs("Dec 28, 2026") != null)
    }
}
