package com.oanda.litechart.ainews

import com.oanda.litechart.ainews.AiNetworkHelper.awaitExecute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

enum class GeminiModelMode {
    AUTOMATIC,   // Automatically picks best verified Free-Tier Flash / Flash-Lite available on the project
    INDIVIDUAL   // Exact verified Free-Tier model ID selected by user
}

data class GeminiVerifiedSpec(
    val id: String,
    val displayName: String,
    val tierNote: String,
    val priority: Int, // Lower = preferred default for Automatic mode
    val supportsTextInput: Boolean = true,
    val supportsTextOutput: Boolean = true
)

data class GeminiFreeModelInfo(
    val id: String,
    val displayName: String,
    val tierNote: String,
    val inputTokenLimit: Int?,
    val outputTokenLimit: Int?,
    val supportedMethods: List<String>,
    val eligibilityConfirmedFree: Boolean,
    val availableInProject: Boolean
)

data class GeminiCatalogueState(
    val models: List<GeminiFreeModelInfo>,
    val lastRefreshedMs: Long,
    val sourceUrl: String = GeminiModelCatalogue.MODELS_URL
)

/**
 * Conservative Free-Tier eligibility allowlist & dynamic project availability filter
 * for Google Gemini Developer API (v1beta).
 *
 * Google's GET /v1beta/models endpoint does NOT return per-model pricing.
 * Therefore, a model is ONLY selectable when ALL of these hold:
 * 1. Its ID is explicitly present in VERIFIED_FREE_TIER_SPECS (zero input & output cost
 *    under Google AI Studio Free Tier per official pricing documentation).
 * 2. It is returned by GET /v1beta/models for the user's actual project.
 * 3. Its supportedGenerationMethods includes "generateContent".
 *
 * Pro, Argon, Carbon, Ultra, Imagen, Veo, Embedding, TTS, deprecated 2.5-flash,
 * and unknown models are STRICTLY excluded — even if the API key can call them.
 */
object GeminiModelEligibility {

    val DEFAULT_RECOMMENDED_MODEL_ID = "gemini-3.5-flash-lite"

    // Ordered by preference for Automatic Recommended Free Model selection.
    val VERIFIED_FREE_TIER_SPECS: List<GeminiVerifiedSpec> = listOf(
        GeminiVerifiedSpec(
            id = "gemini-3.5-flash-lite",
            displayName = "Gemini 3.5 Flash-Lite",
            tierNote = "Free Tier verified · Fast recommended default for summaries & analysis",
            priority = 1
        ),
        GeminiVerifiedSpec(
            id = "gemini-3.8-flash",
            displayName = "Gemini 3.8 Flash",
            tierNote = "Free Tier verified · Deeper reasoning for detailed news analysis",
            priority = 2
        ),
        GeminiVerifiedSpec(
            id = "gemini-3.1-flash-lite",
            displayName = "Gemini 3.1 Flash-Lite",
            tierNote = "Free Tier verified · Ultra-low latency lightweight tasks",
            priority = 3
        ),
        GeminiVerifiedSpec(
            id = "gemini-2.5-flash-lite",
            displayName = "Gemini 2.5 Flash-Lite",
            tierNote = "Free Tier verified · Legacy Flash-Lite (existing projects)",
            priority = 4
        )
    )

    private val SPEC_BY_ID: Map<String, GeminiVerifiedSpec> =
        VERIFIED_FREE_TIER_SPECS.associateBy { it.id }

    fun normalizeModelId(raw: String): String {
        return raw.trim()
            .removePrefix("models/")
            .lowercase(Locale.US)
    }

    fun isVerifiedFreeModelId(rawModelId: String): Boolean {
        val id = normalizeModelId(rawModelId)
        return SPEC_BY_ID.containsKey(id)
    }

    fun specFor(rawModelId: String): GeminiVerifiedSpec? =
        SPEC_BY_ID[normalizeModelId(rawModelId)]

    /**
     * Picks the highest-priority verified Free-Tier model actually present in [projectModels].
     */
    fun pickRecommendedFreeModel(projectModels: List<GeminiFreeModelInfo>): GeminiFreeModelInfo? {
        return projectModels
            .filter { it.eligibilityConfirmedFree && it.availableInProject }
            .minByOrNull { SPEC_BY_ID[it.id]?.priority ?: Int.MAX_VALUE }
    }

    /**
     * Parses GET /v1beta/models JSON and intersects strictly with VERIFIED_FREE_TIER_SPECS
     * and supportedGenerationMethods containing "generateContent".
     */
    fun parseAndFilterCatalogue(rawJson: String): List<GeminiFreeModelInfo> {
        val root = try {
            JSONObject(rawJson)
        } catch (_: Exception) {
            return emptyList()
        }
        val arr = root.optJSONArray("models") ?: return emptyList()
        val out = ArrayList<GeminiFreeModelInfo>()
        val seen = HashSet<String>()

        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val rawName = optClean(obj, "name") ?: continue
            val id = normalizeModelId(rawName)
            // Strict Free-Tier allowlist gate — reject everything not verified free.
            val spec = SPEC_BY_ID[id] ?: continue

            val methodsArr = obj.optJSONArray("supportedGenerationMethods")
            val methods = ArrayList<String>()
            if (methodsArr != null) {
                for (j in 0 until methodsArr.length()) {
                    val m = methodsArr.optString(j, "").trim()
                    if (m.isNotEmpty()) methods.add(m)
                }
            }
            if (!methods.any { it.equals("generateContent", ignoreCase = true) }) continue

            if (!seen.add(id)) continue
            val apiDisplay = optClean(obj, "displayName") ?: spec.displayName
            val inLim = if (obj.has("inputTokenLimit") && !obj.isNull("inputTokenLimit")) {
                obj.optInt("inputTokenLimit", -1).takeIf { it > 0 }
            } else null
            val outLim = if (obj.has("outputTokenLimit") && !obj.isNull("outputTokenLimit")) {
                obj.optInt("outputTokenLimit", -1).takeIf { it > 0 }
            } else null

            out.add(
                GeminiFreeModelInfo(
                    id = id,
                    displayName = ForexFactoryParser.sanitizeText(apiDisplay),
                    tierNote = spec.tierNote,
                    inputTokenLimit = inLim,
                    outputTokenLimit = outLim,
                    supportedMethods = methods,
                    eligibilityConfirmedFree = true,
                    availableInProject = true
                )
            )
        }

        return out.sortedBy { SPEC_BY_ID[it.id]?.priority ?: Int.MAX_VALUE }
    }

    fun serializeCatalogue(models: List<GeminiFreeModelInfo>, refreshedMs: Long): String {
        val arr = JSONArray()
        for (m in models) {
            val mArr = JSONArray()
            for (method in m.supportedMethods) mArr.put(method)
            arr.put(JSONObject().apply {
                put("id", m.id)
                put("display_name", m.displayName)
                put("tier_note", m.tierNote)
                if (m.inputTokenLimit != null) put("input_token_limit", m.inputTokenLimit)
                if (m.outputTokenLimit != null) put("output_token_limit", m.outputTokenLimit)
                put("methods", mArr)
            })
        }
        return JSONObject().apply {
            put("version", 1)
            put("refreshed_ms", refreshedMs)
            put("models", arr)
        }.toString()
    }

    fun deserializeCatalogue(rawJson: String): GeminiCatalogueState? {
        return try {
            val root = JSONObject(rawJson)
            val refreshedMs = root.optLong("refreshed_ms", 0L)
            val arr = root.optJSONArray("models") ?: return null
            val out = ArrayList<GeminiFreeModelInfo>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = normalizeModelId(obj.optString("id", ""))
                val spec = SPEC_BY_ID[id] ?: continue // Re-enforce allowlist on load!
                val mArr = obj.optJSONArray("methods")
                val methods = ArrayList<String>()
                if (mArr != null) {
                    for (j in 0 until mArr.length()) {
                        val s = mArr.optString(j, "").trim()
                        if (s.isNotEmpty()) methods.add(s)
                    }
                }
                out.add(
                    GeminiFreeModelInfo(
                        id = id,
                        displayName = optClean(obj, "display_name") ?: spec.displayName,
                        tierNote = spec.tierNote,
                        inputTokenLimit = obj.optInt("input_token_limit", -1).takeIf { it > 0 },
                        outputTokenLimit = obj.optInt("output_token_limit", -1).takeIf { it > 0 },
                        supportedMethods = methods,
                        eligibilityConfirmedFree = true,
                        availableInProject = true
                    )
                )
            }
            GeminiCatalogueState(
                models = out.sortedBy { SPEC_BY_ID[it.id]?.priority ?: Int.MAX_VALUE },
                lastRefreshedMs = refreshedMs
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun optClean(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val v = obj.optString(key, "").trim()
        return if (v.isEmpty() || v.equals("null", ignoreCase = true)) null else v
    }
}

/**
 * Fetches available models from Google Gemini Developer API (GET /v1beta/models)
 * using the x-goog-api-key header (never query param), and caches the filtered Free-Tier list.
 * Catalogue refreshes do NOT consume the 40/day AI inference quota.
 */
class GeminiModelCatalogue(
    private val cacheFile: File,
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    fun loadCached(): GeminiCatalogueState {
        return try {
            if (!cacheFile.isFile) GeminiCatalogueState(emptyList(), 0L)
            else GeminiModelEligibility.deserializeCatalogue(cacheFile.readText(Charsets.UTF_8))
                ?: GeminiCatalogueState(emptyList(), 0L)
        } catch (_: Exception) {
            GeminiCatalogueState(emptyList(), 0L)
        }
    }

    fun isStale(state: GeminiCatalogueState, nowMs: Long = System.currentTimeMillis()): Boolean {
        return state.lastRefreshedMs <= 0L || (nowMs - state.lastRefreshedMs) > CACHE_TTL_MS
    }

    fun clearCache() {
        try {
            if (cacheFile.exists()) cacheFile.delete()
        } catch (_: Exception) {}
    }

    suspend fun refreshFromNetwork(apiKey: String?): AiNewsResult<GeminiCatalogueState> =
        withContext(Dispatchers.IO) {
            val cleanKey = apiKey?.trim().orEmpty()
            if (cleanKey.isEmpty()) {
                return@withContext AiNewsResult.Failure(
                    ProviderErrorKind.MISSING_KEY,
                    "Add your Google AI Studio API key first to verify Free-Tier models available on your project."
                )
            }
            try {
                val merged = ArrayList<GeminiFreeModelInfo>()
                val seen = HashSet<String>()
                var pageToken: String? = null
                for (page in 0 until 3) {
                    val urlBuilder = MODELS_URL.toHttpUrlOrNull()?.newBuilder()
                        ?.addQueryParameter("pageSize", "200")
                        ?: return@withContext AiNewsResult.Failure(ProviderErrorKind.UNKNOWN, "Invalid Gemini models URL.")
                    if (!pageToken.isNullOrBlank()) {
                        urlBuilder.addQueryParameter("pageToken", pageToken)
                    }
                    val req = Request.Builder()
                        .url(urlBuilder.build())
                        .get()
                        .addHeader("x-goog-api-key", cleanKey)
                        .addHeader("Accept", "application/json")
                        .build()
                    val (code, body) = httpClient.awaitExecute(req).use { resp ->
                        resp.code to resp.body?.string().orEmpty()
                    }
                    if (code !in 200..299) {
                        val kind = when (code) {
                            401, 403 -> ProviderErrorKind.INVALID_KEY
                            429 -> ProviderErrorKind.RATE_LIMITED_429
                            else -> ProviderErrorKind.NETWORK_ERROR
                        }
                        val msg = when (code) {
                            401, 403 -> "Google Gemini denied access to model list (HTTP $code). Check your API key."
                            429 -> "Gemini rate limit reached while refreshing models (HTTP 429)."
                            else -> "Could not refresh Gemini models (HTTP $code)."
                        }
                        return@withContext AiNewsResult.Failure(kind, msg, httpCode = code)
                    }
                    for (m in GeminiModelEligibility.parseAndFilterCatalogue(body)) {
                        if (seen.add(m.id)) merged.add(m)
                    }
                    pageToken = try {
                        val root = JSONObject(body)
                        if (root.has("nextPageToken") && !root.isNull("nextPageToken")) {
                            root.optString("nextPageToken", "").trim().takeIf { it.isNotEmpty() }
                        } else null
                    } catch (_: Exception) { null }
                    if (pageToken.isNullOrBlank()) break
                }
                val sorted = merged.sortedBy { GeminiModelEligibility.specFor(it.id)?.priority ?: Int.MAX_VALUE }
                val now = System.currentTimeMillis()
                val state = GeminiCatalogueState(sorted, now)
                try {
                    val tmp = File(cacheFile.parentFile, cacheFile.name + ".tmp")
                    val json = GeminiModelEligibility.serializeCatalogue(sorted, now)
                    tmp.writeText(json, Charsets.UTF_8)
                    if (!tmp.renameTo(cacheFile)) {
                        cacheFile.writeText(json, Charsets.UTF_8)
                        tmp.delete()
                    }
                } catch (_: Exception) {}
                AiNewsResult.Success(state)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                AiNewsResult.Failure(
                    ProviderErrorKind.NETWORK_ERROR,
                    "Network error refreshing Gemini models (${e.javaClass.simpleName}). Showing cached list."
                )
            }
        }

    companion object {
        const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        const val MODELS_URL = "$BASE_URL/models"
        private const val CACHE_TTL_MS = 24L * 60L * 60L * 1000L

        fun defaultHttpClient(): OkHttpClient = AiNetworkHelper.catalogueClient
    }
}
