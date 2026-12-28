package com.oanda.litechart.ainews

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiApiServiceTest {

    @Test
    fun buildsOfficialGenerateContentPayloadWithSystemInstructionAndModelRole() {
        val payload = GeminiPolicy.buildGeneratePayload(
            systemPrompt = "Be factual.",
            messages = listOf("user" to "Hello", "assistant" to "Hi", "user" to "Summarize"),
            maxOutputTokens = 1200,
            temperature = 0.2
        )
        assertEquals(
            "Be factual.",
            payload.getJSONObject("system_instruction").getJSONArray("parts").getJSONObject(0).getString("text")
        )
        val contents = payload.getJSONArray("contents")
        assertEquals(3, contents.length())
        assertEquals("user", contents.getJSONObject(0).getString("role"))
        assertEquals("model", contents.getJSONObject(1).getString("role"))
        assertEquals("user", contents.getJSONObject(2).getString("role"))
        assertEquals(1200, payload.getJSONObject("generationConfig").getInt("maxOutputTokens"))
    }

    @Test
    fun parsesValidResponseSkipsThoughtPartsAndRetainsMetadata() {
        val json = """
            {
              "modelVersion": "gemini-3.5-flash-lite",
              "usageMetadata": {
                "promptTokenCount": 40,
                "candidatesTokenCount": 12,
                "totalTokenCount": 52,
                "thoughtsTokenCount": 8
              },
              "candidates": [{
                "finishReason": "STOP",
                "content": {
                  "role": "model",
                  "parts": [
                    { "thought": true, "text": "Internal scratchpad should not be shown." },
                    { "text": "Gold held steady." }
                  ]
                }
              }]
            }
        """.trimIndent()

        val res = GeminiPolicy.parseGenerateResponseDetailed(json, "gemini-3.5-flash-lite")
        assertTrue(res is GeminiParseResult.Ok)
        val ok = (res as GeminiParseResult.Ok).completion
        assertEquals("Gold held steady.", ok.text)
        assertFalse(ok.text.contains("Internal scratchpad"))
        assertEquals("gemini-3.5-flash-lite", ok.modelId)
        assertEquals(52, ok.totalTokens)
        assertEquals(8, ok.thoughtTokens)
        assertEquals("STOP", ok.finishReason)
    }

    @Test
    fun handlesAllFailureAndEmptyResponseModes() {
        // Empty body
        val empty = GeminiPolicy.parseGenerateResponseDetailed("", "gemini-3.5-flash-lite")
        assertTrue(empty is GeminiParseResult.Err)
        assertEquals(ProviderErrorKind.EMPTY_RESPONSE, (empty as GeminiParseResult.Err).kind)

        // Malformed JSON
        val bad = GeminiPolicy.parseGenerateResponseDetailed("<html>500</html>", "gemini-3.5-flash-lite")
        assertTrue(bad is GeminiParseResult.Err)
        assertEquals(ProviderErrorKind.PARSE_ERROR, (bad as GeminiParseResult.Err).kind)

        // Missing candidates
        val noCand = GeminiPolicy.parseGenerateResponseDetailed("{}", "gemini-3.5-flash-lite")
        assertTrue(noCand is GeminiParseResult.Err)
        assertEquals(ProviderErrorKind.EMPTY_RESPONSE, (noCand as GeminiParseResult.Err).kind)

        // Empty candidates
        val emptyCand = GeminiPolicy.parseGenerateResponseDetailed("""{"candidates":[]}""", "gemini-3.5-flash-lite")
        assertTrue(emptyCand is GeminiParseResult.Err)

        // Prompt feedback safety block
        val promptBlock = GeminiPolicy.parseGenerateResponseDetailed(
            """{"promptFeedback":{"blockReason":"SAFETY"}}""",
            "gemini-3.5-flash-lite"
        )
        assertTrue(promptBlock is GeminiParseResult.Err)
        assertTrue((promptBlock as GeminiParseResult.Err).message.contains("SAFETY"))

        // Candidate finishReason=SAFETY
        val safety = GeminiPolicy.parseGenerateResponseDetailed(
            """{"candidates":[{"finishReason":"SAFETY","content":{"parts":[]}}]}""",
            "gemini-3.5-flash-lite"
        )
        assertTrue(safety is GeminiParseResult.Err)
        assertTrue((safety as GeminiParseResult.Err).message.contains("SAFETY"))

        // MAX_TOKENS with thought-only parts
        val maxTok = GeminiPolicy.parseGenerateResponseDetailed(
            """{"modelVersion":"gemini-3.8-flash","candidates":[{"finishReason":"MAX_TOKENS","content":{"parts":[{"thought":true,"text":"thinking..."}]}}]}""",
            "gemini-3.8-flash"
        )
        assertTrue(maxTok is GeminiParseResult.Err)
        assertEquals(ProviderErrorKind.OUTPUT_TRUNCATED, (maxTok as GeminiParseResult.Err).kind)
        assertTrue(maxTok.message.contains("thinking"))

        // Top-level 429 quota error
        val quota = GeminiPolicy.parseGenerateResponseDetailed(
            """{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","message":"Quota exceeded"}}""",
            "gemini-3.5-flash-lite"
        )
        assertTrue(quota is GeminiParseResult.Err)
        assertEquals(ProviderErrorKind.RATE_LIMITED_429, (quota as GeminiParseResult.Err).kind)

        // Top-level billing error reports billing/tier rejection cleanly
        val billing = GeminiPolicy.parseGenerateResponseDetailed(
            """{"error":{"code":403,"status":"PERMISSION_DENIED","message":"Billing account required"}}""",
            "gemini-3.5-flash-lite"
        )
        assertTrue(billing is GeminiParseResult.Err)
        assertTrue((billing as GeminiParseResult.Err).message.contains("billing/tier rules"))
        assertTrue(billing.message.contains("Google AI Studio project settings"))
    }

    @Test
    fun parsesPlainTextAndStructuredJsonAnalysesSafely() {
        val plain = GeminiPolicy.parseAnalysis(
            rawText = "Summary: USD strengthened after CPI.\nSentiment: Bearish for gold.\nSources: s1",
            targetId = "s1",
            targetType = "story",
            analysisType = "story_summary",
            contextVersion = "v1",
            modelId = "gemini-3.5-flash-lite",
            allowedSourceIds = setOf("s1")
        )
        assertEquals(NewsSentiment.BEARISH, plain.sentiment)
        assertEquals("gemini-3.5-flash-lite", plain.displayModel())
        assertEquals(listOf("s1"), plain.sourceIds)

        val broken = GeminiPolicy.parseAnalysis(
            rawText = "Unstructured reply {broken",
            targetId = "s2",
            targetType = "story",
            analysisType = "story_summary",
            contextVersion = "v1",
            modelId = "gemini-3.8-flash",
            allowedSourceIds = setOf("s2")
        )
        assertNotNull(broken.summary)
        assertFalse(broken.isStructured)
        assertTrue(broken.sourceIds.isEmpty())

        val bold = GeminiPolicy.parseAnalysis(
            rawText = """
                **Summary:** Gold held gains after soft US data.
                **Key Facts:**
                - Yields fell 6 bps
                **Sentiment:** Bullish (dovish Fed commentary)
                **Evidence Level:** Strong supporting evidence
                **Relevant Instruments:** Gold, USD
                **Sources:** [ID:1447393]
            """.trimIndent(),
            targetId = "batch1",
            targetType = "batch",
            analysisType = "batch",
            contextVersion = "v2",
            modelId = "gemini-3.5-flash-lite",
            allowedSourceIds = setOf("1447393", "999999")
        )
        assertTrue(bold.isStructured)
        assertEquals("Gold held gains after soft US data.", bold.summary)
        assertEquals(listOf("Yields fell 6 bps"), bold.facts)
        assertEquals(NewsSentiment.BULLISH, bold.sentiment)
        assertEquals("dovish Fed commentary", bold.sentimentBasis)
        assertEquals("Strong supporting evidence", bold.evidenceLabel)
        assertEquals(listOf("Gold", "USD"), bold.relevantInstruments)
        assertEquals(listOf("1447393"), bold.sourceIds)
    }

    @Test
    fun appliesThinkingConfigOmitsIgnoredTempAndFormatsDiagnostics() {
        val g3 = GeminiPolicy.buildGeneratePayload(
            systemPrompt = "Check.",
            messages = listOf("user" to "OK"),
            modelId = "gemini-3.5-flash-lite",
            thinkingMode = GeminiThinkingMode.MINIMAL
        )
        val g3Cfg = g3.getJSONObject("generationConfig")
        assertEquals("MINIMAL", g3Cfg.getJSONObject("thinkingConfig").getString("thinkingLevel"))
        assertFalse(g3Cfg.has("temperature"))

        val g38Min = GeminiPolicy.buildGeneratePayload(
            systemPrompt = "Check.",
            messages = listOf("user" to "OK"),
            modelId = "gemini-3.8-flash",
            thinkingMode = GeminiThinkingMode.MINIMAL
        )
        val g38MinCfg = g38Min.getJSONObject("generationConfig")
        assertEquals("LOW", g38MinCfg.getJSONObject("thinkingConfig").getString("thinkingLevel"))
        assertFalse(g38MinCfg.has("temperature"))

        val g3Low = GeminiPolicy.buildGeneratePayload(
            systemPrompt = "Analyze.",
            messages = listOf("user" to "Gold news"),
            modelId = "gemini-3.8-flash",
            thinkingMode = GeminiThinkingMode.LOW
        )
        assertEquals(
            "LOW",
            g3Low.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getString("thinkingLevel")
        )
        assertFalse(g3Low.getJSONObject("generationConfig").has("temperature"))

        val g25Min = GeminiPolicy.buildGeneratePayload(
            systemPrompt = "Check.",
            messages = listOf("user" to "OK"),
            modelId = "gemini-2.5-flash-lite",
            thinkingMode = GeminiThinkingMode.MINIMAL
        )
        assertEquals(0, g25Min.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getInt("thinkingBudget"))

        val g25Low = GeminiPolicy.buildGeneratePayload(
            systemPrompt = "Analyze.",
            messages = listOf("user" to "Summary"),
            modelId = "gemini-2.5-flash-lite",
            thinkingMode = GeminiThinkingMode.LOW
        )
        assertEquals(512, g25Low.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getInt("thinkingBudget"))

        val timeoutMsg = GeminiPolicy.describeNetworkException(
            java.net.SocketTimeoutException("read timed out"),
            "gemini-3.5-flash-lite",
            elapsedMs = 42_300L
        )
        assertTrue(timeoutMsg.contains("Timed out"))
        assertTrue(timeoutMsg.contains("42.3s"))

        val err429 = GeminiPolicy.extractGoogleErrorMessage(
            """{"error":{"code":429,"message":"Quota exceeded for metric: generate_requests_per_day","status":"RESOURCE_EXHAUSTED"}}"""
        )
        assertEquals("Quota exceeded for metric: generate_requests_per_day", err429)
        assertNull(GeminiPolicy.extractGoogleErrorMessage("not json"))
        val dnsMsg = GeminiPolicy.describeNetworkException(
            java.net.UnknownHostException("host"),
            "gemini-3.5-flash-lite"
        )
        assertTrue(dnsMsg.contains("DNS"))
    }

    @Test
    fun normalizesConversationRolesForGeminiAlternation() {
        val raw = listOf(
            "assistant" to "Leading model turn should be dropped",
            "user" to "First question",
            "user" to "Second question after failed reply",
            "assistant" to "Answer",
            "user" to "Follow-up"
        )
        val norm = GeminiPolicy.normalizeContentsRoles(raw)
        assertEquals(3, norm.size)
        assertEquals("user", norm[0].first)
        assertTrue(norm[0].second.contains("First question"))
        assertTrue(norm[0].second.contains("Second question"))
        assertEquals("model", norm[1].first)
        assertEquals("user", norm[2].first)
    }
}
