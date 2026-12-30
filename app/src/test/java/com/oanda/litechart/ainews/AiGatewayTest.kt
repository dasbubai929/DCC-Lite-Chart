package com.oanda.litechart.ainews

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

private class FakeKvStore : KeyValueStore {
    private val map = HashMap<String, String>()
    override fun getString(key: String): String? = map[key]
    override fun putString(key: String, value: String) { map[key] = value }
    override fun remove(key: String) { map.remove(key) }
}

private class FakeCipher : KeyCipher {
    override fun encrypt(plainText: String): String = "ENC:" + plainText.reversed()
    override fun decrypt(encoded: String): String? =
        if (encoded.startsWith("ENC:")) encoded.removePrefix("ENC:").reversed() else null
}

private class FakeQuotaStore : QuotaStore {
    private val map = HashMap<String, Any>()
    override fun getString(key: String, default: String): String = map[key] as? String ?: default
    override fun getInt(key: String, default: Int): Int = map[key] as? Int ?: default
    override fun getLong(key: String, default: Long): Long = map[key] as? Long ?: default
    override fun getBoolean(key: String, default: Boolean): Boolean = map[key] as? Boolean ?: default
    override fun update(block: QuotaStoreEditor.() -> Unit) {
        val editor = object : QuotaStoreEditor {
            override fun putString(key: String, value: String) { map[key] = value }
            override fun putInt(key: String, value: Int) { map[key] = value }
            override fun putLong(key: String, value: Long) { map[key] = value }
            override fun putBoolean(key: String, value: Boolean) { map[key] = value }
        }
        editor.block()
    }
}

private data class RecordedCall(
    val url: String,
    val modelId: String,
    val body: String,
    val authHeader: String?,
    val apiKeyHeader: String?
)

private class FakeGatewayHarness(
    var nowMs: Long = Instant.parse("2026-12-28T12:00:00Z").toEpochMilli(),
    val handler: (RecordedCall, Request) -> Response
) {
    val kvStore = FakeKvStore()
    val keyStore = SecureKeyStore(kvStore, FakeCipher())
    val quotaManager = QuotaManager(FakeQuotaStore(), clockMs = { nowMs }, zoneIdProvider = { ZoneId.of("UTC") })
    val calls = ArrayList<RecordedCall>()

    private val interceptor = Interceptor { chain ->
        val req = chain.request()
        val buf = Buffer()
        req.body?.writeTo(buf)
        val bodyStr = buf.readUtf8()
        val modelId = when {
            req.url.toString().contains("/models/") -> req.url.toString().substringAfter("/models/").substringBefore(":")
            bodyStr.contains("\"model\"") -> {
                try {
                    org.json.JSONObject(bodyStr).optString("model", "")
                } catch (_: Exception) { "" }
            }
            else -> ""
        }
        val recorded = RecordedCall(
            url = req.url.toString(),
            modelId = modelId,
            body = bodyStr,
            authHeader = req.header("Authorization"),
            apiKeyHeader = req.header("x-goog-api-key")
        )
        synchronized(calls) { calls.add(recorded) }
        handler(recorded, req)
    }

    val client: OkHttpClient = OkHttpClient.Builder().addInterceptor(interceptor).build()
    val geminiApi = GeminiApiService(keyStore, quotaManager, client)
    val groqApi = GroqApiService(keyStore, quotaManager, client)
    val gateway = AiGateway(keyStore, quotaManager, geminiApi, groqApi, clockMs = { nowMs }, useTimeoutOverrides = false)

    fun jsonResp(req: Request, code: Int, json: String, headers: Map<String, String> = emptyMap()): Response {
        val builder = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "ERR")
            .body(json.toResponseBody("application/json".toMediaType()))
        for ((k, v) in headers) builder.header(k, v)
        return builder.build()
    }

    fun geminiOkBody(text: String, model: String = "gemini-3.5-flash-lite", inTok: Int = 100, outTok: Int = 25): String =
        """
        {
          "modelVersion": "$model",
          "usageMetadata": { "promptTokenCount": $inTok, "candidatesTokenCount": $outTok, "totalTokenCount": ${inTok + outTok} },
          "candidates": [{ "finishReason": "STOP", "content": { "parts": [{ "text": ${org.json.JSONObject.quote(text)} }] } }]
        }
        """.trimIndent()

    fun groqOkBody(text: String, model: String, inTok: Int = 90, outTok: Int = 30): String =
        """
        {
          "model": "$model",
          "usage": { "prompt_tokens": $inTok, "completion_tokens": $outTok, "total_tokens": ${inTok + outTok} },
          "choices": [{ "finish_reason": "stop", "message": { "role": "assistant", "content": ${org.json.JSONObject.quote(text)} } }]
        }
        """.trimIndent()
}

class AiGatewayTest {

    // Test 1: Gemini successful response (via Gemini manual or Auto when Groq unconfigured)
    @Test
    fun geminiSuccessfulResponse() = runBlocking {
        val h = FakeGatewayHarness { _, req ->
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"modelVersion":"gemini-3.5-flash-lite","usageMetadata":{"promptTokenCount":50,"candidatesTokenCount":20,"totalTokenCount":70},"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"Gemini OK"}]}}]}""".toResponseBody("application/json".toMediaType()))
                .build()
        }
        h.keyStore.saveKey(ProviderKeyType.GEMINI, "gem_key_1")
        val res = h.gateway.execute(
            AiGatewayRequest("k1", "sys", listOf("user" to "hi")),
            GatewaySelectionMode.GEMINI,
            autoFallbackEnabled = false
        ) as AiNewsResult.Success
        assertEquals(GatewayProvider.GEMINI, res.data.provider)
        assertEquals("gemini-3.5-flash-lite", res.data.modelId)
        assertFalse(res.data.fallbackUsed)
        assertEquals("Gemini OK", res.data.text)
        assertEquals(70, res.data.totalTokens)
    }

    // Test 2: GPT-OSS successful response
    @Test
    fun gptOssSuccessfulResponse() = runBlocking {
        lateinit var h: FakeGatewayHarness
        h = FakeGatewayHarness { call, req ->
            h.jsonResp(req, 200, h.groqOkBody("GPT-OSS reply", call.modelId, 80, 40),
                mapOf("x-ratelimit-remaining-requests" to "499", "x-ratelimit-limit-requests" to "500"))
        }
        h.keyStore.saveKey(ProviderKeyType.GROQ, "gsk_shared_1")
        val res = h.gateway.execute(
            AiGatewayRequest("k2", "sys", listOf("user" to "hi")),
            GatewaySelectionMode.GPT_OSS_120B,
            autoFallbackEnabled = false
        ) as AiNewsResult.Success
        assertEquals(GatewayProvider.GROQ, res.data.provider)
        assertEquals(AiGatewayModels.GROQ_GPT_OSS_120B_ID, res.data.modelId)
        assertEquals("Bearer gsk_shared_1", h.calls.first().authHeader)
        assertEquals(499, h.quotaManager.getGroqHeaderSnapshot(AiGatewayModels.GROQ_GPT_OSS_120B_ID)?.remainingRequests)
    }

    // Test 3: Qwen successful response
    @Test
    fun qwenSuccessfulResponse() = runBlocking {
        lateinit var h: FakeGatewayHarness
        h = FakeGatewayHarness { call, req ->
            h.jsonResp(req, 200, h.groqOkBody("<think>internal</think>Qwen reply", call.modelId, 60, 15))
        }
        h.keyStore.saveKey(ProviderKeyType.GROQ, "gsk_shared_1")
        val res = h.gateway.execute(
            AiGatewayRequest("k3", "sys", listOf("user" to "hi")),
            GatewaySelectionMode.QWEN_3_8_27B,
            autoFallbackEnabled = false
        ) as AiNewsResult.Success
        assertEquals(GatewayProvider.GROQ, res.data.provider)
        assertEquals(AiGatewayModels.GROQ_QWEN_3_8_27B_ID, res.data.modelId)
        assertEquals("Qwen reply", res.data.text)
    }

    // Test 4: GPT-OSS failure followed by Qwen success (new Auto priority)
    @Test
    fun gptOssFailureFallsBackToQwen() = runBlocking {
        lateinit var h: FakeGatewayHarness
        h = FakeGatewayHarness { call, req ->
            if (call.modelId == AiGatewayModels.GROQ_GPT_OSS_120B_ID) h.jsonResp(req, 503, """{"error":{"message":"unavailable"}}""")
            else h.jsonResp(req, 200, h.groqOkBody("Qwen fallback reply", call.modelId))
        }
        h.keyStore.saveKey(ProviderKeyType.GEMINI, "gem_k")
        h.keyStore.saveKey(ProviderKeyType.GROQ, "gsk_k")
        val res = h.gateway.execute(
            AiGatewayRequest("k4", "sys", listOf("user" to "hi")),
            GatewaySelectionMode.AUTO,
            autoFallbackEnabled = true
        ) as AiNewsResult.Success
        assertEquals(AiGatewayModels.GROQ_QWEN_3_8_27B_ID, res.data.modelId)
        assertTrue(res.data.fallbackUsed)
        assertEquals("GPT-OSS 120B unavailable (HTTP 503) — response generated using Qwen 3.8 27B.", res.data.fallbackNotice)
    }

    // Test 5: GPT-OSS and Qwen failure followed by Gemini success
    @Test
    fun gptOssAndQwenFailureFallsBackToGemini() = runBlocking {
        lateinit var h: FakeGatewayHarness
        h = FakeGatewayHarness { call, req ->
            when (call.modelId) {
                AiGatewayModels.GROQ_GPT_OSS_120B_ID -> h.jsonResp(req, 503, """{"error":{"message":"busy"}}""")
                AiGatewayModels.GROQ_QWEN_3_8_27B_ID -> h.jsonResp(req, 500, """{"error":{"message":"down"}}""")
                else -> h.jsonResp(req, 200, h.geminiOkBody("Gemini rescued"))
            }
        }
        h.keyStore.saveKey(ProviderKeyType.GEMINI, "gem_k")
        h.keyStore.saveKey(ProviderKeyType.GROQ, "gsk_k")
        val res = h.gateway.execute(
            AiGatewayRequest("k5", "sys", listOf("user" to "hi")),
            GatewaySelectionMode.AUTO,
            autoFallbackEnabled = true
        ) as AiNewsResult.Success
        assertEquals(AiGatewayModels.GEMINI_DEFAULT_ID, res.data.modelId)
        assertTrue(res.data.fallbackUsed)
        assertEquals("Gemini rescued", res.data.text)
    }

    // Test 6: All providers unavailable
    @Test
    fun allProvidersUnavailableReturnsClearError() = runBlocking {
        lateinit var h: FakeGatewayHarness
        h = FakeGatewayHarness { _, req ->
            h.jsonResp(req, 503, """{"error":{"message":"Service down"}}""")
        }
        h.keyStore.saveKey(ProviderKeyType.GEMINI, "gem_k")
        h.keyStore.saveKey(ProviderKeyType.GROQ, "gsk_k")
        val res = h.gateway.execute(
            AiGatewayRequest("k6", "sys", listOf("user" to "hi")),
            GatewaySelectionMode.AUTO,
            autoFallbackEnabled = true
        ) as AiNewsResult.Failure
        assertTrue(res.message.contains("All configured AI models failed"))
        assertTrue(res.message.contains("Gemini"))
        assertTrue(res.message.contains("GPT-OSS"))
        assertTrue(res.message.contains("Qwen"))
        assertEquals(3, h.calls.size)
    }

    // Test 7: Groq invalid API key skips Qwen (shared auth circuit-breaker) and falls back to Gemini
    @Test
    fun groqInvalidApiKeySkipsQwen() = runBlocking {
        lateinit var h: FakeGatewayHarness
        h = FakeGatewayHarness { call, req ->
            if (call.modelId.startsWith("gemini")) h.jsonResp(req, 503, """{"error":{"message":"down"}}""")
            else h.jsonResp(req, 401, """{"error":{"message":"Invalid API Key"}}""")
        }
        h.keyStore.saveKey(ProviderKeyType.GEMINI, "gem_k")
        h.keyStore.saveKey(ProviderKeyType.GROQ, "gsk_bad")
        val res = h.gateway.execute(
            AiGatewayRequest("k7", "sys", listOf("user" to "hi")),
            GatewaySelectionMode.AUTO,
            autoFallbackEnabled = true
        )
        assertTrue(res is AiNewsResult.Failure)
        // GPT-OSS called first, Qwen MUST be skipped (shared Groq auth failure), then Gemini attempted!
        assertEquals(listOf(AiGatewayModels.GROQ_GPT_OSS_120B_ID, AiGatewayModels.GEMINI_DEFAULT_ID), h.calls.map { it.modelId })
        assertTrue(h.quotaManager.getGatewayKeyState(GatewayProvider.GROQ, "gsk_bad").authInvalid)
    }

    // Test 8: HTTP 429 handling respects Retry-After and falls back
    @Test
    fun http429RecordsCooldownAndFallsBack() = runBlocking {
        lateinit var h: FakeGatewayHarness
        h = FakeGatewayHarness { call, req ->
            if (call.modelId == AiGatewayModels.GROQ_GPT_OSS_120B_ID) {
                h.jsonResp(req, 429, """{"error":{"message":"rate limit"}}""", mapOf("Retry-After" to "120"))
            } else {
                h.jsonResp(req, 200, h.groqOkBody("After 429", call.modelId))
            }
        }
        h.keyStore.saveKey(ProviderKeyType.GEMINI, "gem_k")
        h.keyStore.saveKey(ProviderKeyType.GROQ, "gsk_k")
        val res = h.gateway.execute(
            AiGatewayRequest("k8", "sys", listOf("user" to "hi")),
            GatewaySelectionMode.AUTO,
            autoFallbackEnabled = true
        ) as AiNewsResult.Success
        assertEquals(AiGatewayModels.GROQ_QWEN_3_8_27B_ID, res.data.modelId)
        assertEquals(1, h.quotaManager.getModelUsage(AiGatewayModels.GROQ_GPT_OSS_120B_ID).rateLimitErrorsToday)
        assertTrue(h.quotaManager.getModelCooldownUntilMs(AiGatewayModels.GROQ_GPT_OSS_120B_ID) > h.nowMs)
    }

    // Test 9: HTTP 402 immediate stop (never rotates keys, never falls back)
    @Test
    fun http402StopsImmediatelyWithoutFallback() = runBlocking {
        lateinit var h: FakeGatewayHarness
        h = FakeGatewayHarness { _, req ->
            h.jsonResp(req, 402, """{"error":{"message":"Payment required"}}""")
        }
        h.keyStore.saveKey(ProviderKeyType.GEMINI, "gem_k1, gem_k2")
        h.keyStore.saveKey(ProviderKeyType.GROQ, "gsk_k1")
        val res = h.gateway.execute(
            AiGatewayRequest("k9", "sys", listOf("user" to "hi")),
            GatewaySelectionMode.AUTO,
            autoFallbackEnabled = true
        ) as AiNewsResult.Failure
        assertEquals(ProviderErrorKind.PAYMENT_REQUIRED_402, res.kind)
        // Strictly 1 HTTP call made — NO rotation to gem_k2, NO fallback to Groq!
        assertEquals(1, h.calls.size)
    }

    // Test 10: HTTP 5xx fallback
    @Test
    fun http5xxFallsBackCleanly() = runBlocking {
        lateinit var h: FakeGatewayHarness
        h = FakeGatewayHarness { call, req ->
            if (call.modelId == AiGatewayModels.GEMINI_DEFAULT_ID) h.jsonResp(req, 502, """{"error":{"message":"Bad gateway"}}""")
            else h.jsonResp(req, 200, h.groqOkBody("502 recovered", call.modelId))
        }
        h.keyStore.saveKey(ProviderKeyType.GEMINI, "gem_k")
        h.keyStore.saveKey(ProviderKeyType.GROQ, "gsk_k")
        val res = h.gateway.execute(
            AiGatewayRequest("k10", "sys", listOf("user" to "hi")),
            GatewaySelectionMode.AUTO,
            autoFallbackEnabled = true
        ) as AiNewsResult.Success
        assertEquals("502 recovered", res.data.text)
    }

    // Test 11: Malformed JSON triggers one controlled retry then fallback
    @Test
    fun malformedJsonRetriesOnceThenFallsBack() = runBlocking {
        lateinit var h: FakeGatewayHarness
        h = FakeGatewayHarness { call, req ->
            if (call.modelId == AiGatewayModels.GROQ_GPT_OSS_120B_ID) {
                h.jsonResp(req, 200, h.groqOkBody("not valid json {broken", call.modelId))
            } else {
                h.jsonResp(req, 200, h.groqOkBody("""{"summary":"Valid structured output","facts":[],"sentiment":"neutral","sentiment_basis":"test","evidence_level":"Limited evidence","relevant_instruments":[],"market_implications":[],"uncertainties":[],"conflicts":[],"source_ids":[]}""", call.modelId))
            }
        }
        h.keyStore.saveKey(ProviderKeyType.GEMINI, "gem_k")
        h.keyStore.saveKey(ProviderKeyType.GROQ, "gsk_k")
        val res = h.gateway.execute(
            AiGatewayRequest("k11", "sys", listOf("user" to "hi"), requireStructuredJson = true),
            GatewaySelectionMode.AUTO,
            autoFallbackEnabled = true
        ) as AiNewsResult.Success
        // GPT-OSS tried exactly twice (1 initial json_schema + 1 controlled json_object retry), then Qwen succeeded!
        assertEquals(2, h.calls.count { it.modelId == AiGatewayModels.GROQ_GPT_OSS_120B_ID })
        assertEquals(AiGatewayModels.GROQ_QWEN_3_8_27B_ID, res.data.modelId)
    }

    // Test 12: Invalid model configuration rejected safely
    @Test
    fun invalidModelConfigurationBlocked() = runBlocking {
        val kv = FakeKvStore()
        val ks = SecureKeyStore(kv, FakeCipher())
        ks.saveKey(ProviderKeyType.GROQ, "gsk_k")
        val qm = QuotaManager(FakeQuotaStore())
        val groq = GroqApiService(ks, qm)
        val res = groq.chatCompletion("openai/gpt-4-paid", "sys", listOf("user" to "hi"))
        assertTrue(res is AiNewsResult.Failure)
        assertEquals(ProviderErrorKind.BLOCKED_POLICY, (res as AiNewsResult.Failure).kind)
        assertNotNull(GroqPolicy.validateRequest("https://evil.example/v1/chat/completions", AiGatewayModels.GROQ_GPT_OSS_120B_ID))
    }

    // Test 13: API-key changes preserve usage history
    @Test
    fun apiKeyChangesPreserveUsageHistory() = runBlocking {
        lateinit var h: FakeGatewayHarness
        h = FakeGatewayHarness { call, req ->
            h.jsonResp(req, 200, h.groqOkBody("ok", call.modelId, 100, 50))
        }
        h.keyStore.saveKey(ProviderKeyType.GROQ, "gsk_old")
        h.gateway.execute(
            AiGatewayRequest("k13a", "sys", listOf("user" to "one")),
            GatewaySelectionMode.GPT_OSS_120B,
            autoFallbackEnabled = false
        )
        h.keyStore.saveKey(ProviderKeyType.GROQ, "gsk_new_rotated")
        h.gateway.execute(
            AiGatewayRequest("k13b", "sys", listOf("user" to "two")),
            GatewaySelectionMode.GPT_OSS_120B,
            autoFallbackEnabled = false
        )
        val stats = h.quotaManager.getModelUsage(AiGatewayModels.GROQ_GPT_OSS_120B_ID)
        assertEquals(2, stats.requestsToday)
        assertEquals(2, stats.successToday)
        assertEquals(300L, stats.totalTokensToday)
    }

    // Test 14: Independent model usage counters
    @Test
    fun independentModelUsageCounters() = runBlocking {
        lateinit var h: FakeGatewayHarness
        h = FakeGatewayHarness { call, req ->
            if (call.modelId.startsWith("gemini")) h.jsonResp(req, 200, h.geminiOkBody("g", inTok = 10, outTok = 5))
            else h.jsonResp(req, 200, h.groqOkBody("q", call.modelId, inTok = 40, outTok = 20))
        }
        h.keyStore.saveKey(ProviderKeyType.GEMINI, "gem_k")
        h.keyStore.saveKey(ProviderKeyType.GROQ, "gsk_k")
        h.gateway.execute(AiGatewayRequest("k14g", "s", listOf("user" to "u")), GatewaySelectionMode.GEMINI, false)
        h.gateway.execute(AiGatewayRequest("k14o", "s", listOf("user" to "u")), GatewaySelectionMode.GPT_OSS_120B, false)
        h.gateway.execute(AiGatewayRequest("k14q", "s", listOf("user" to "u")), GatewaySelectionMode.QWEN_3_8_27B, false)

        assertEquals(15L, h.quotaManager.getModelUsage(AiGatewayModels.GEMINI_DEFAULT_ID).totalTokensToday)
        assertEquals(60L, h.quotaManager.getModelUsage(AiGatewayModels.GROQ_GPT_OSS_120B_ID).totalTokensToday)
        assertEquals(60L, h.quotaManager.getModelUsage(AiGatewayModels.GROQ_QWEN_3_8_27B_ID).totalTokensToday)
    }

    // Test 15: Concurrent request protection
    @Test
    fun concurrentDuplicateRequestBlocked() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        lateinit var h: FakeGatewayHarness
        val started = AtomicInteger(0)
        h = FakeGatewayHarness { _, req ->
            started.incrementAndGet()
            runBlocking { gate.await() }
            h.jsonResp(req, 200, h.geminiOkBody("done"))
        }
        h.keyStore.saveKey(ProviderKeyType.GEMINI, "gem_k")
        val first = async {
            h.gateway.execute(AiGatewayRequest("same_key", "s", listOf("user" to "u")), GatewaySelectionMode.GEMINI, false)
        }
        while (started.get() == 0) kotlinx.coroutines.delay(5)
        val second = h.gateway.execute(AiGatewayRequest("same_key", "s", listOf("user" to "u")), GatewaySelectionMode.GEMINI, false)
        assertTrue(second is AiNewsResult.Failure)
        assertEquals(ProviderErrorKind.REQUEST_IN_FLIGHT, (second as AiNewsResult.Failure).kind)
        gate.complete(Unit)
        assertTrue(first.await() is AiNewsResult.Success)
    }

    // Test 16: Timeout falls back cleanly; CancellationException propagates
    @Test
    fun timeoutFallsBackToNextModel() = runBlocking {
        lateinit var h: FakeGatewayHarness
        h = FakeGatewayHarness { call, req ->
            if (call.modelId == AiGatewayModels.GROQ_GPT_OSS_120B_ID) throw SocketTimeoutException("read timeout")
            h.jsonResp(req, 200, h.groqOkBody("After timeout", call.modelId))
        }
        h.keyStore.saveKey(ProviderKeyType.GEMINI, "gem_k")
        h.keyStore.saveKey(ProviderKeyType.GROQ, "gsk_k")
        val res = h.gateway.execute(
            AiGatewayRequest("k16", "sys", listOf("user" to "hi")),
            GatewaySelectionMode.AUTO,
            autoFallbackEnabled = true
        ) as AiNewsResult.Success
        assertEquals(AiGatewayModels.GROQ_QWEN_3_8_27B_ID, res.data.modelId)
    }

    // Test 17: Manual model selection (fallback OFF vs ON)
    @Test
    fun manualModelSelectionRespectsFallbackToggle() = runBlocking {
        lateinit var h: FakeGatewayHarness
        h = FakeGatewayHarness { call, req ->
            if (call.modelId == AiGatewayModels.GROQ_GPT_OSS_120B_ID) h.jsonResp(req, 503, """{"error":{"message":"down"}}""")
            else h.jsonResp(req, 200, h.groqOkBody("Qwen backup", call.modelId))
        }
        h.keyStore.saveKey(ProviderKeyType.GEMINI, "gem_k")
        h.keyStore.saveKey(ProviderKeyType.GROQ, "gsk_k")

        val noFb = h.gateway.execute(
            AiGatewayRequest("k17a", "s", listOf("user" to "hi")),
            GatewaySelectionMode.GPT_OSS_120B,
            autoFallbackEnabled = false
        )
        assertTrue(noFb is AiNewsResult.Failure)
        assertEquals(1, h.calls.size)

        val withFb = h.gateway.execute(
            AiGatewayRequest("k17b", "s", listOf("user" to "hi")),
            GatewaySelectionMode.GPT_OSS_120B,
            autoFallbackEnabled = true
        ) as AiNewsResult.Success
        assertEquals(AiGatewayModels.GROQ_QWEN_3_8_27B_ID, withFb.data.modelId)
    }

    // Test 18: Auto mode fallback order is strictly GPT-OSS -> Qwen -> Gemini
    @Test
    fun autoModeFallbackOrderIsExact() {
        val h = FakeGatewayHarness { _, req -> throw IOException("unused") }
        val autoPlan = h.gateway.buildAttemptPlan(GatewaySelectionMode.AUTO, autoFallbackEnabled = true)
        assertEquals(
            listOf(
                GatewayProvider.GROQ to AiGatewayModels.GROQ_GPT_OSS_120B_ID,
                GatewayProvider.GROQ to AiGatewayModels.GROQ_QWEN_3_8_27B_ID,
                GatewayProvider.GEMINI to AiGatewayModels.GEMINI_DEFAULT_ID
            ),
            autoPlan
        )
    }

    // Extra: Multi-key comma-separated pool failover for BOTH Gemini and Groq
    @Test
    fun commaSeparatedMultiKeyPoolsFailOverWithinProvider() = runBlocking {
        lateinit var h: FakeGatewayHarness
        h = FakeGatewayHarness { call, req ->
            when {
                call.modelId.startsWith("gemini") && call.apiKeyHeader == "gem_bad" ->
                    h.jsonResp(req, 401, """{"error":{"message":"bad"}}""")
                call.modelId.startsWith("gemini") && call.apiKeyHeader == "gem_good" ->
                    h.jsonResp(req, 200, h.geminiOkBody("Gemini Key 2 OK"))
                call.authHeader == "Bearer gsk_bad" ->
                    h.jsonResp(req, 401, """{"error":{"message":"bad"}}""")
                else ->
                    h.jsonResp(req, 200, h.groqOkBody("Groq Key 2 OK", call.modelId))
            }
        }
        h.keyStore.saveKey(ProviderKeyType.GEMINI, "gem_bad, gem_good")
        h.keyStore.saveKey(ProviderKeyType.GROQ, "gsk_bad, gsk_good")

        val gRes = h.gateway.execute(AiGatewayRequest("mk1", "s", listOf("user" to "u")), GatewaySelectionMode.GEMINI, false) as AiNewsResult.Success
        assertEquals("Gemini Key 2 OK", gRes.data.text)

        val qRes = h.gateway.execute(AiGatewayRequest("mk2", "s", listOf("user" to "u")), GatewaySelectionMode.GPT_OSS_120B, false) as AiNewsResult.Success
        assertEquals("Groq Key 2 OK", qRes.data.text)
    }

    // Extra: Groq duration parser, reasoning_format safety, and prompt compactor
    @Test
    fun groqHelpersParseDurationsEnforceParsedReasoningAndCompactSafely() {
        assertEquals(179_560L, GroqPolicy.parseDurationMs("2m59.56s"))
        assertEquals(7_660L, GroqPolicy.parseDurationMs("7.66s"))
        assertEquals(1_200L, GroqPolicy.parseDurationMs("1200ms"))
        assertEquals(3_723_000L, GroqPolicy.parseDurationMs("1h2m3s"))

        val payload = GroqPolicy.buildChatPayload(
            modelId = AiGatewayModels.GROQ_GPT_OSS_120B_ID,
            systemPrompt = "Analyze",
            messages = listOf("user" to "Gold?"),
            structuredMode = GroqStructuredMode.JSON_SCHEMA
        )
        assertEquals("parsed", payload.getString("reasoning_format"))
        assertEquals("medium", payload.getString("reasoning_effort"))
        assertEquals("json_schema", payload.getJSONObject("response_format").getString("type"))

        val bigEvidence = "<chart_data>XAU_USD 2650.00</chart_data>\n<untrusted_evidence>\n" +
            "[EVENT-1] HIGH US CPI\n" +
            (1..200).joinToString("\n") { "Verbose low-priority story line number $it with extra commentary words." } +
            "\n</untrusted_evidence>"
        val compacted = AiPromptCompactor.compactForGroq("sys", listOf("user" to bigEvidence), maxEstimatedInputTokens = 1000)
        assertTrue(compacted.last().second.contains("XAU_USD 2650.00"))
        assertTrue(compacted.last().second.contains("HIGH US CPI"))
        assertTrue(AiGatewayModels.estimateTokens(compacted.last().second) < 1200)

        // Ensure Headers helper used cleanly
        val snap = GroqPolicy.extractHeaderSnapshot(
            AiGatewayModels.GROQ_QWEN_3_8_27B_ID,
            Headers.headersOf(
                "x-ratelimit-remaining-requests", "12",
                "x-ratelimit-limit-requests", "500",
                "x-ratelimit-reset-requests", "10s"
            ),
            nowMs = 1000L
        )
        assertEquals(12, snap?.remainingRequests)
        assertEquals(11_000L, snap?.resetRequestsAtMs)
    }

    @Test
    fun structuredJsonPromptAvoidsNoJsonContradictionAndQwenUsesJsonObject() {
        val jsonPrompt = AiContextBuilder.systemPromptForStructuredJson()
        assertFalse(jsonPrompt.contains("no JSON", ignoreCase = true))
        assertTrue(jsonPrompt.contains("\"summary\""))
        assertTrue(jsonPrompt.contains("\"source_ids\""))

        val qwenStructured = GroqPolicy.buildChatPayload(
            modelId = AiGatewayModels.GROQ_QWEN_3_8_27B_ID,
            systemPrompt = jsonPrompt,
            messages = listOf("user" to "Analyze Gold"),
            structuredMode = GroqStructuredMode.JSON_SCHEMA,
            isAssistantChat = false
        )
        assertEquals("json_object", qwenStructured.getJSONObject("response_format").getString("type"))
        assertEquals("none", qwenStructured.getString("reasoning_effort"))
        assertFalse(qwenStructured.has("reasoning_format"))

        val qwenChat = GroqPolicy.buildChatPayload(
            modelId = AiGatewayModels.GROQ_QWEN_3_8_27B_ID,
            systemPrompt = AiContextBuilder.systemPromptForAssistant(),
            messages = listOf("user" to "Hi"),
            structuredMode = GroqStructuredMode.NONE,
            isAssistantChat = true
        )
        assertEquals("medium", qwenChat.getString("reasoning_effort"))
        assertEquals("parsed", qwenChat.getString("reasoning_format"))
    }

    @Test
    fun taskAwareReasoningEffortStepsDownOnTightTpmOrLatency() {
        val limits = GroqRateLimits(rpm = 15, rpd = 500, tpm = 8_000L, tpd = 200_000L)
        // Ordinary with plenty of headroom -> medium
        val ord = GroqPolicy.selectReasoningEffortAndBudget(
            AiGatewayModels.GROQ_GPT_OSS_120B_ID, AiTaskComplexity.ORDINARY, limits, 1_500, remainingTpmTokens = 8_000L
        )
        assertEquals("medium", ord.reasoningEffort)
        assertEquals(2_200, ord.maxCompletionTokens)

        // Complex with plenty of headroom -> high
        val cpx = GroqPolicy.selectReasoningEffortAndBudget(
            AiGatewayModels.GROQ_GPT_OSS_120B_ID, AiTaskComplexity.COMPLEX, limits, 1_500, remainingTpmTokens = 8_000L
        )
        assertEquals("high", cpx.reasoningEffort)
        assertEquals(3_200, cpx.maxCompletionTokens)

        // Complex with tight TPM -> steps down high -> medium
        val cpxMed = GroqPolicy.selectReasoningEffortAndBudget(
            AiGatewayModels.GROQ_GPT_OSS_120B_ID, AiTaskComplexity.COMPLEX, limits, 1_500, remainingTpmTokens = 4_000L
        )
        assertEquals("medium", cpxMed.reasoningEffort)

        // Complex with very tight TPM or low remaining time -> steps down high -> medium -> low
        val cpxLow = GroqPolicy.selectReasoningEffortAndBudget(
            AiGatewayModels.GROQ_GPT_OSS_120B_ID, AiTaskComplexity.COMPLEX, limits, 1_500, remainingTpmTokens = 2_400L
        )
        assertEquals("low", cpxLow.reasoningEffort)
        val cpxTime = GroqPolicy.selectReasoningEffortAndBudget(
            AiGatewayModels.GROQ_QWEN_3_8_27B_ID, AiTaskComplexity.COMPLEX, limits, 1_500, remainingTpmTokens = 8_000L, remainingBudgetMs = 10_000L
        )
        assertEquals("low", cpxTime.reasoningEffort)

        // Ping stays minimal
        val pingGpt = GroqPolicy.selectReasoningEffortAndBudget(
            AiGatewayModels.GROQ_GPT_OSS_120B_ID, AiTaskComplexity.PING, limits, 20, remainingTpmTokens = 8_000L
        )
        assertEquals("low", pingGpt.reasoningEffort)
        assertEquals(64, pingGpt.maxCompletionTokens)
        val pingQwen = GroqPolicy.selectReasoningEffortAndBudget(
            AiGatewayModels.GROQ_QWEN_3_8_27B_ID, AiTaskComplexity.PING, limits, 20, remainingTpmTokens = 8_000L
        )
        assertEquals("none", pingQwen.reasoningEffort)
    }

    @Test
    fun digitAwareEstimatorAndChartDataCompactorStayUnderBudget() {
        val ohlcvLines = (1..80).joinToString("\n") { i ->
            val h = (i % 24).toString().padStart(2, '0')
            "28 $h:05,2654.30,2655.10,2653.90,2654.85,${120 + i}"
        }
        val naive = (ohlcvLines.length + 3) / 4
        val smart = AiGatewayModels.estimateTokens(ohlcvLines)
        assertTrue("Expected digit-aware estimate ($smart) > naive ($naive)", smart > naive)

        val prompt = "<chart_data>\n" +
            "Instrument: Gold (XAU_USD) | Snapshot Timeframe: M5\n" +
            "Last Price: 2654.85\n" +
            "Volume Profile: POC=2652.00 | VAH=2658.00 | VAL=2648.00\n" +
            "Recent 80 M5 OHLCV Bars:\n" +
            ohlcvLines + "\n</chart_data>\n<untrusted_evidence>\n" +
            "- [ID:ev1] 2026-12-29 19:00 | USD | High | US CPI\n" +
            (1..120).joinToString("\n") { "Verbose commentary line $it explaining market background noise." } +
            "\n</untrusted_evidence>"
        val compacted = AiPromptCompactor.compactForGroq("sys", listOf("user" to prompt), maxEstimatedInputTokens = 1_500)
        val out = compacted.last().second
        assertTrue(out.contains("XAU_USD"))
        assertTrue(out.contains("POC=2652.00"))
        assertTrue(out.contains("US CPI"))
        assertTrue(AiGatewayModels.estimateTokens("sys") + AiGatewayModels.estimateTokens(out) <= 1_600)
        assertEquals(
            "HTTP 413: too large",
            AiGatewayModels.formatShortFailureTag(ProviderErrorKind.CONTEXT_TOO_LARGE, 413, "Request too large")
        )
    }

    @Test
    fun auditRegressionTestsCoverTpmEmptyQueueCooldownNoneSelectedAndCompactor() = runBlocking {
        // #1: Empty rolling window + prompt exceeding TPM returns CONTEXT_TOO_LARGE instead of crashing
        val qm = QuotaManager(FakeQuotaStore())
        qm.setGroqLimits(AiGatewayModels.GROQ_GPT_OSS_120B_ID, GroqRateLimits(rpm = 15, rpd = 500, tpm = 500L, tpd = 10_000L))
        val denied = qm.checkAndReserveGroqCall(AiGatewayModels.GROQ_GPT_OSS_120B_ID, estimatedInputTokens = 800)
        assertTrue(denied is QuotaReservation.Denied)
        assertEquals(ProviderErrorKind.CONTEXT_TOO_LARGE, (denied as QuotaReservation.Denied).kind)

        // #2: Multi-key HTTP 429 on Key 1 rotates cleanly to Key 2 without setting model-wide cooldown
        lateinit var h: FakeGatewayHarness
        h = FakeGatewayHarness { call, req ->
            if (call.authHeader == "Bearer gsk_1") {
                h.jsonResp(req, 429, """{"error":{"message":"rate limit"}}""", mapOf("Retry-After" to "60"))
            } else {
                h.jsonResp(req, 200, h.groqOkBody("Key 2 rescued", call.modelId))
            }
        }
        h.keyStore.saveKey(ProviderKeyType.GROQ, "gsk_1, gsk_2")
        val rotRes = h.gateway.execute(
            AiGatewayRequest("audit_429_rot", "sys", listOf("user" to "hi")),
            GatewaySelectionMode.GPT_OSS_120B,
            autoFallbackEnabled = false
        ) as AiNewsResult.Success
        assertEquals("Key 2 rescued", rotRes.data.text)
        assertEquals(0L, h.quotaManager.getModelCooldownUntilMs(AiGatewayModels.GROQ_GPT_OSS_120B_ID))

        // #3: "None selected" placeholder resolves to default Gemini model ID
        val plan = h.gateway.buildAttemptPlan(GatewaySelectionMode.GEMINI, false, activeGeminiModelId = "None selected")
        assertEquals(AiGatewayModels.GEMINI_DEFAULT_ID, plan.first().second)

        // #4: HTTP 400 in AUTO Assistant chat falls back to next model instead of hard-stopping
        lateinit var h400: FakeGatewayHarness
        h400 = FakeGatewayHarness { call, req ->
            if (call.modelId == AiGatewayModels.GROQ_GPT_OSS_120B_ID) {
                h400.jsonResp(req, 400, """{"error":{"message":"bad param"}}""")
            } else {
                h400.jsonResp(req, 200, h400.groqOkBody("Qwen after 400", call.modelId))
            }
        }
        h400.keyStore.saveKey(ProviderKeyType.GROQ, "gsk_ok")
        val fb400 = h400.gateway.execute(
            AiGatewayRequest("audit_400_auto", "sys", listOf("user" to "hi"), requireStructuredJson = false, isAssistantChat = true),
            GatewaySelectionMode.AUTO,
            autoFallbackEnabled = true
        ) as AiNewsResult.Success
        assertEquals(AiGatewayModels.GROQ_QWEN_3_8_27B_ID, fb400.data.modelId)

        // #5 & #10: Daily/Weekly + MTF rows trim and trailing "User question:" is preserved
        val dailyRows = (1..50).joinToString("\n") { i ->
            val day = ((i % 28) + 1).toString().padStart(2, '0')
            "2026-12-$day,2650.00,2660.00,2640.00,2655.00,5000"
        }
        val mtfPrompt = "<chart_data>\nInstrument: Gold (XAU_USD) | Snapshot Timeframe: D\n$dailyRows\n</chart_data>\n" +
            "<untrusted_evidence>\nID: s1\nHeadline: Fed Holds Rates\nFull Article Content: Yields moved to a high before reversing lower. " +
            "More details ".repeat(80) + "\n</untrusted_evidence>\n\nUser question:\nWhat is the key support level?"
        val compacted = AiPromptCompactor.compactForGroq("sys", listOf("user" to mtfPrompt), maxEstimatedInputTokens = 650)
        val out = compacted.last().second
        assertTrue(out.contains("User question:\nWhat is the key support level?"))
        assertTrue(out.indexOf("Headline: Fed Holds Rates") >= 0)
        assertTrue(out.indexOf("Headline: Fed Holds Rates") < out.indexOf("Yields moved"))
    }
}
