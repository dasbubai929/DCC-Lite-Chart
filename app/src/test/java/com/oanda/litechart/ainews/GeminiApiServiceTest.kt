package com.oanda.litechart.ainews

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

        // Top-level billing error never tries to enable billing
        val billing = GeminiPolicy.parseGenerateResponseDetailed(
            """{"error":{"code":403,"status":"PERMISSION_DENIED","message":"Billing account required"}}""",
            "gemini-3.5-flash-lite"
        )
        assertTrue(billing is GeminiParseResult.Err)
        assertTrue((billing as GeminiParseResult.Err).message.contains("never enables billing"))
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
    }

    @Test
    fun appliesMinimalThinkingConfigSafelyAndFormatsNetworkDiagnostics() {
        val g3 = GeminiPolicy.buildGeneratePayload(
            systemPrompt = "Check.",
            messages = listOf("user" to "OK"),
            modelId = "gemini-3.5-flash-lite",
            minimalThinking = true
        )
        assertEquals(
            "minimal",
            g3.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getString("thinkingLevel")
        )

        val g25 = GeminiPolicy.buildGeneratePayload(
            systemPrompt = "Check.",
            messages = listOf("user" to "OK"),
            modelId = "gemini-2.5-flash-lite",
            minimalThinking = true
        )
        assertEquals(
            0,
            g25.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getInt("thinkingBudget")
        )

        val timeoutMsg = GeminiPolicy.describeNetworkException(
            java.net.SocketTimeoutException("read timed out"),
            "gemini-3.5-flash-lite"
        )
        assertTrue(timeoutMsg.contains("Timed out"))
        val dnsMsg = GeminiPolicy.describeNetworkException(
            java.net.UnknownHostException("host"),
            "gemini-3.5-flash-lite"
        )
        assertTrue(dnsMsg.contains("DNS"))
    }
}
