package com.oanda.litechart.ainews

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarketProvidersTest {

    @Test
    fun sanitizeTextPreservesMathComparisonsAndStripsHtml() {
        val raw = "<p>CPI &lt; 0.3% and yields &gt; 4.2%</p><script>alert(1)</script><!-- secret -->"
        val clean = MarketTextUtils.sanitizeText(raw)
        assertEquals("CPI < 0.3% and yields > 4.2%", clean)

        val plainMath = "CPI < 0.3% and yields > 4.2%"
        assertEquals("CPI < 0.3% and yields > 4.2%", MarketTextUtils.sanitizeText(plainMath))
        assertFalse(MarketTextUtils.sanitizeText("<b>Hello</b>").contains("<b>"))
    }

    @Test
    fun sanitizeUrlsEnforcesSchemeSafety() {
        assertEquals("https://www.investing.com/news/1", MarketTextUtils.sanitizeExternalUrl("https://www.investing.com/news/1"))
        assertNull(MarketTextUtils.sanitizeExternalUrl("javascript:alert(1)"))
        assertNull(MarketTextUtils.sanitizeExternalUrl("file:///etc/passwd"))
        assertNull(MarketTextUtils.sanitizeImageUrl("http://insecure.example/img.png"))
        assertEquals("https://s3.tradingview.com/chart.png", MarketTextUtils.sanitizeImageUrl("https://s3.tradingview.com/chart.png"))
    }

    @Test
    fun naiveTimestampDefaultsToUtcAndFormatsToIst() {
        // 2026-12-28 13:30:00 UTC == 2026-12-28 07:00 PM IST
        val ms = MarketTextUtils.parseEpochMs("2026-12-28 13:30:00", assumeUtcIfNoZone = true)
        assertNotNull(ms)
        assertEquals("07:00 PM IST", MarketTextUtils.formatIstTime(ms!!))
        assertEquals("28 Dec, 07:00 PM IST", MarketTextUtils.formatIstDateTime(ms))
    }

    @Test
    fun tradingViewSymbolMapperNeverGuessesUnknownSymbols() {
        assertEquals("OANDA:XAUUSD", TradingViewSymbolMapper.mapToTradingViewSymbol("XAU_USD"))
        assertEquals("OANDA:EURUSD", TradingViewSymbolMapper.mapToTradingViewSymbol("EUR_USD"))
        assertEquals("NASDAQ:NDX", TradingViewSymbolMapper.mapToTradingViewSymbol("NAS100_USD"))
        assertEquals("BINANCE:BTCUSDT", TradingViewSymbolMapper.mapToTradingViewSymbol("BTC_USD"))
        assertEquals("TVC:USOIL", TradingViewSymbolMapper.mapToTradingViewSymbol("WTICO_USD"))
        assertNull(TradingViewSymbolMapper.mapToTradingViewSymbol("MY_CUSTOM_UNSUPPORTED_999"))
    }

    @Test
    fun investingParserParsesEconomicCalendarDetailsAndHistory() {
        val calJson = """
            {
              "next_cursor": "cur_2",
              "events": [
                {
                  "occurrence_id": "occ_1",
                  "time": "2026-12-28T13:30:00Z",
                  "reference_period": "Nov",
                  "actual": null,
                  "forecast": "0.3%",
                  "previous": "0.2%",
                  "revised_previous": "0.1%",
                  "beat_forecast": false,
                  "indicator": {
                    "event_id": 829,
                    "name": "US Manufacturing PMI",
                    "country": "United States",
                    "country_id": 5,
                    "currency": "USD",
                    "importance": "high",
                    "category": "Manufacturing",
                    "source": "ISM"
                  }
                },
                {
                  "id": "occ_2",
                  "time": "2026-12-28T15:00:00Z",
                  "event": "Consumer Confidence",
                  "currency": "USD",
                  "importance": 2,
                  "actual": "104.2",
                  "forecast": "102.0"
                }
              ]
            }
        """.trimIndent()
        val (events, cursor) = InvestingParser.parseCalendarPage(calJson, "2026-12-28")
        assertEquals("cur_2", cursor)
        assertEquals(2, events.size)
        val e1 = events[0]
        assertEquals("829", e1.indicatorId)
        assertEquals(CalendarImpact.HIGH, e1.impact)
        assertNull(e1.actual)
        assertEquals("Pending", e1.displayActual())
        assertEquals("07:00 PM IST", e1.timeLabel)
        assertEquals("Nov", e1.referencePeriod)
        assertEquals("ISM", e1.source)
        assertEquals(CalendarImpact.MEDIUM, events[1].impact)

        val detailJson = """
            {
              "event_id": 829,
              "name": "ISM Manufacturing PMI",
              "long_name": "ISM Manufacturing Purchasing Managers Index",
              "country_id": 5,
              "currency": "USD",
              "importance": "high",
              "category": "Economic Activity",
              "source": "ISM",
              "source_url": "https://www.ismworld.org",
              "description": "<p>Tracks factory activity &gt; 50 = expansion.</p>"
            }
        """.trimIndent()
        val detail = InvestingParser.parseEventDetail(detailJson)
        assertNotNull(detail)
        assertEquals("829", detail!!.eventId)
        assertEquals("Tracks factory activity > 50 = expansion.", detail.description)

        val histJson = """
            {
              "event_id": 829,
              "next_cursor": "h_2",
              "occurrences": [
                {"time": "2026-11-02T15:00:00Z", "reference_period": "Oct", "actual": "49.1", "forecast": "49.5", "previous": "48.8"}
              ]
            }
        """.trimIndent()
        val hist = InvestingParser.parseEventHistory(histJson, "829")
        assertEquals("h_2", hist.nextCursor)
        assertEquals(1, hist.occurrences.size)
        assertEquals("49.1", hist.occurrences[0].actual)
    }

    @Test
    fun investingParserHandlesLiveNestedEventObjectWithoutLeakingJson() {
        val liveJson = """
            {
              "events": [
                {
                  "time": "2026-12-28T20:30:00Z",
                  "actual": null,
                  "forecast": null,
                  "previous": "12.4K",
                  "event": {
                    "event_id": 1620,
                    "name": "CFTC Copper speculative net positions",
                    "long_name": "CFTC Copper speculative net positions",
                    "cycle": null,
                    "country_id": 5,
                    "currency": "USD",
                    "importance": "low",
                    "category": "confidence_index",
                    "type": null,
                    "source": "CFTC Commitment of Traders",
                    "source_url": "https://www.cftc.gov/MarketReports/CommitmentsofTraders/index.htm",
                    "url": "https://www.investing.com/economic-calendar/cftc-copper-speculative-positions-1620"
                  }
                }
              ]
            }
        """.trimIndent()
        val (events, _) = InvestingParser.parseCalendarPage(liveJson, "2026-12-29")
        assertEquals(1, events.size)
        val ev = events[0]
        assertEquals("CFTC Copper speculative net positions", ev.title)
        assertFalse("Title must never contain raw JSON", ev.title.contains("{"))
        assertEquals("1620", ev.indicatorId)
        assertEquals("USD", ev.currency)
        assertEquals(CalendarImpact.LOW, ev.impact)
        assertEquals("02:00 AM IST", ev.timeLabel)
        assertEquals("2026-12-29", ev.date)
        assertEquals("CFTC Commitment of Traders", ev.source)
        assertEquals("confidence_index", ev.category)
        assertEquals("12.4K", ev.previous)
    }

    @Test
    fun investingParserParsesNewsAndAnalysisArticles() {
        val newsJson = """
            {
              "category_id": 37,
              "page": 1,
              "next_page": 2,
              "news": [
                {
                  "news_id": 5051753,
                  "title": "Gold steady ahead of US CPI",
                  "summary": "Bullion holds gains as yields dip < 4.2%.",
                  "provider": "Investing.com",
                  "date": "2026-12-28T10:00:00Z",
                  "comments_count": 12,
                  "image": "https://i-invdn-com.investing.com/gold.jpg",
                  "url": "https://www.investing.com/news/gold-5051753",
                  "tickers": ["XAU/USD", "DXY"]
                }
              ]
            }
        """.trimIndent()
        val (stories, nextPage) = InvestingParser.parseLatestNews(newsJson)
        assertEquals(2, nextPage)
        assertEquals(1, stories.size)
        assertEquals("inv_n_5051753", stories[0].storyId)
        assertEquals("5051753", InvestingParser.extractRemoteId(stories[0].storyId))
        assertEquals("Bullion holds gains as yields dip < 4.2%.", stories[0].summary)
        assertEquals("investing", stories[0].provider)

        val analysisJson = """
            {
              "article_id": 200692395,
              "title": "EUR/USD Weekly Outlook",
              "author": "Jane Analyst",
              "date": "2026-12-28T09:00:00Z",
              "is_video": false,
              "url": "https://www.investing.com/analysis/eurusd-200692395",
              "body_html": "<p>Support holds near <b>1.0800</b>.</p>"
            }
        """.trimIndent()
        val article = InvestingParser.parseSingleArticle(analysisJson, isAnalysis = true)
        assertNotNull(article)
        assertEquals("inv_a_200692395", article!!.storyId)
        assertTrue(article.isAnalysis)
        assertEquals("Jane Analyst", article.author)
        assertTrue(article.body!!.contains("1.0800"))
    }

    @Test
    fun tradingViewParserParsesSymbolNewsAndIdeas() {
        val tvNewsJson = """
            {
              "total": 40,
              "page": 1,
              "pages": 2,
              "news": [
                {
                  "id": "abc123",
                  "title": "EUR/USD reacts to ECB commentary",
                  "provider": "Dow Jones",
                  "published": "2026-12-28T12:00:00Z",
                  "link": "https://www.tradingview.com/news/abc123/",
                  "related_symbols": ["OANDA:EURUSD"]
                }
              ]
            }
        """.trimIndent()
        val (news, nextPage) = TradingViewParser.parseSymbolNews(tvNewsJson, "OANDA:EURUSD", "EUR_USD")
        assertEquals(2, nextPage)
        assertEquals(1, news.size)
        assertEquals("tv_n_abc123", news[0].storyId)
        assertEquals("tradingview", news[0].provider)

        val tvIdeasJson = """
            {
              "total": 100,
              "page": 1,
              "pages": 5,
              "ideas": [
                {
                  "idea_id": "FkvtJKIM",
                  "title": "Gold bullish flag setup",
                  "description": "Watching breakout above 2650",
                  "image": "https://s3.tradingview.com/f/FkvtJKIM.png",
                  "url": "https://www.tradingview.com/chart/XAUUSD/FkvtJKIM/",
                  "interval": "4H",
                  "direction": "long",
                  "author": {"username": "ChartPro"},
                  "likes": 45,
                  "comments": 7,
                  "created_at": "2026-12-28T08:00:00Z"
                }
              ]
            }
        """.trimIndent()
        val (ideas, nextIdeaPage) = TradingViewParser.parseSymbolIdeas(tvIdeasJson, "OANDA:XAUUSD", "XAU_USD")
        assertEquals(2, nextIdeaPage)
        assertEquals(1, ideas.size)
        assertEquals("FkvtJKIM", ideas[0].ideaId)
        assertEquals("long", ideas[0].direction)
        assertEquals("ChartPro", ideas[0].author)
        assertEquals(45, ideas[0].likes)
    }
}
