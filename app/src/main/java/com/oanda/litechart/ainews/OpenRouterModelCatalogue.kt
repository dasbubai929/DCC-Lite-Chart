package com.oanda.litechart.ainews

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.math.BigDecimal
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class OpenRouterModelMode {
    AUTOMATIC,   // openrouter/free
    INDIVIDUAL   // verified :free model ID chosen by user
}

data class FreeModelInfo(
    val id: String,
    val name: String,
    val provider: String?,
    val contextLength: Int?,
    val maxCompletionTokens: Int?,
    val promptPriceRaw: String,
    val completionPriceRaw: String,
    val isTextInput: Boolean,
    val isTextOutput: Boolean
) {
    fun displayProvider(): String = provider?.takeIf { it.isNotBlank() } ?: id.substringBefore("/", missingDelimiterValue = "OpenRouter")
}

data class ModelCatalogueState(
    val models: List<FreeModelInfo>,
    val lastRefreshedMs: Long,
    val sourceUrl: String = OpenRouterModelCatalogue.MODELS_URL
)

/**
 * Pure Kotlin strict free-model eligibility validator and parser for GET /api/v1/models.
 *
 * ALL rules must pass before a model can appear in the selectable list:
 * 1. Model ID ends with ":free".
 * 2. pricing.prompt exists and parses to exact numeric 0.
 * 3. pricing.completion exists and parses to exact numeric 0.
 * 4. Not "openrouter/auto" or any paid/router ID.
 * 5. Supports text input and text output (chat completions compatible).
 * 6. Has non-blank id and display name.
 */
object OpenRouterModelValidator {

    fun isExactZeroPrice(raw: String?): Boolean {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return false
        return try {
            BigDecimal(s).compareTo(BigDecimal.ZERO) == 0
        } catch (_: Exception) {
            false
        }
    }

    fun parseAndFilterCatalogue(rawJson: String): List<FreeModelInfo> {
        val root = try {
            JSONObject(rawJson)
        } catch (_: Exception) {
            return emptyList()
        }
        val data = root.optJSONArray("data") ?: return emptyList()
        val out = ArrayList<FreeModelInfo>()
        val seen = HashSet<String>()
        for (i in 0 until data.length()) {
            val obj = data.optJSONObject(i) ?: continue
            val candidate = validateModelObject(obj) ?: continue
            if (seen.add(candidate.id)) out.add(candidate)
        }
        return out.sortedBy { it.name.lowercase(Locale.US) }
    }

    fun validateModelObject(obj: JSONObject): FreeModelInfo? {
        val id = if (obj.has("id") && !obj.isNull("id")) obj.optString("id", "").trim() else ""
        if (id.isEmpty() || id == "openrouter/auto" || id == "openrouter/free") return null
        // Rule 1: Must explicitly end with ":free"
        if (!id.endsWith(":free", ignoreCase = false)) return null

        val name = if (obj.has("name") && !obj.isNull("name")) obj.optString("name", "").trim() else ""
        if (name.isEmpty()) return null

        // Rules 2 & 3: pricing.prompt and pricing.completion MUST exist and equal 0
        val pricing = obj.optJSONObject("pricing") ?: return null
        if (!pricing.has("prompt") || pricing.isNull("prompt")) return null
        if (!pricing.has("completion") || pricing.isNull("completion")) return null
        val promptRaw = pricing.opt("prompt")?.toString()?.trim().orEmpty()
        val completionRaw = pricing.opt("completion")?.toString()?.trim().orEmpty()
        if (!isExactZeroPrice(promptRaw) || !isExactZeroPrice(completionRaw)) return null

        // Rule 5: Text input + text output capability (reject image-only, embedding-only, audio-only)
        var textIn = true
        var textOut = true
        val arch = obj.optJSONObject("architecture")
        if (arch != null) {
            val inMods = arch.optJSONArray("input_modalities")
            if (inMods != null && inMods.length() > 0) {
                textIn = containsStringIgnoreCase(inMods, "text")
            }
            val outMods = arch.optJSONArray("output_modalities")
            if (outMods != null && outMods.length() > 0) {
                textOut = containsStringIgnoreCase(outMods, "text")
            } else {
                val modality = arch.optString("modality", "").lowercase(Locale.US)
                if (modality.isNotEmpty() && modality.contains("->")) {
                    val left = modality.substringBefore("->")
                    val right = modality.substringAfter("->")
                    textIn = left.contains("text")
                    textOut = right.contains("text")
                }
            }
        }
        if (!textIn || !textOut) return null

        val contextLength = if (obj.has("context_length") && !obj.isNull("context_length")) {
            obj.optInt("context_length", -1).takeIf { it > 0 }
        } else null

        val topProvider = obj.optJSONObject("top_provider")
        val maxCompletion = if (topProvider != null && topProvider.has("max_completion_tokens") && !topProvider.isNull("max_completion_tokens")) {
            topProvider.optInt("max_completion_tokens", -1).takeIf { it > 0 }
        } else null

        val providerName = when {
            id.contains("/") -> id.substringBefore("/")
            else -> null
        }

        return FreeModelInfo(
            id = id,
            name = ForexFactoryParser.sanitizeText(name),
            provider = providerName,
            contextLength = contextLength,
            maxCompletionTokens = maxCompletion,
            promptPriceRaw = promptRaw,
            completionPriceRaw = completionRaw,
            isTextInput = textIn,
            isTextOutput = textOut
        )
    }

    private fun containsStringIgnoreCase(arr: JSONArray, needle: String): Boolean {
        for (i in 0 until arr.length()) {
            if (arr.optString(i, "").equals(needle, ignoreCase = true)) return true
        }
        return false
    }

    fun serializeCatalogue(models: List<FreeModelInfo>, refreshedMs: Long): String {
        val arr = JSONArray()
        for (m in models) {
            arr.put(JSONObject().apply {
                put("id", m.id)
                put("name", m.name)
                if (m.provider != null) put("provider", m.provider)
                if (m.contextLength != null) put("context_length", m.contextLength)
                if (m.maxCompletionTokens != null) put("max_completion_tokens", m.maxCompletionTokens)
                put("prompt_price", m.promptPriceRaw)
                put("completion_price", m.completionPriceRaw)
            })
        }
        return JSONObject().apply {
            put("version", 1)
            put("refreshed_ms", refreshedMs)
            put("models", arr)
        }.toString()
    }

    fun deserializeCatalogue(rawJson: String): ModelCatalogueState? {
        return try {
            val root = JSONObject(rawJson)
            val refreshedMs = root.optLong("refreshed_ms", 0L)
            val arr = root.optJSONArray("models") ?: return null
            val out = ArrayList<FreeModelInfo>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                val name = obj.optString("name", "").trim()
                val pp = obj.optString("prompt_price", "")
                val cp = obj.optString("completion_price", "")
                if (!id.endsWith(":free") || name.isEmpty() || !isExactZeroPrice(pp) || !isExactZeroPrice(cp)) continue
                out.add(
                    FreeModelInfo(
                        id = id,
                        name = name,
                        provider = if (obj.has("provider") && !obj.isNull("provider")) obj.optString("provider") else null,
                        contextLength = obj.optInt("context_length", -1).takeIf { it > 0 },
                        maxCompletionTokens = obj.optInt("max_completion_tokens", -1).takeIf { it > 0 },
                        promptPriceRaw = pp,
                        completionPriceRaw = cp,
                        isTextInput = true,
                        isTextOutput = true
                    )
                )
            }
            ModelCatalogueState(out.sortedBy { it.name.lowercase(Locale.US) }, refreshedMs)
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Fetches and caches OpenRouter's live model catalogue from GET /api/v1/models.
 * Catalogue refreshes are NOT AI inference calls and do NOT consume daily inference quota.
 */
class OpenRouterModelCatalogue(
    private val cacheFile: File,
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    fun loadCached(): ModelCatalogueState {
        return try {
            if (!cacheFile.isFile) ModelCatalogueState(emptyList(), 0L)
            else OpenRouterModelValidator.deserializeCatalogue(cacheFile.readText(Charsets.UTF_8))
                ?: ModelCatalogueState(emptyList(), 0L)
        } catch (_: Exception) {
            ModelCatalogueState(emptyList(), 0L)
        }
    }

    fun isStale(state: ModelCatalogueState, nowMs: Long = System.currentTimeMillis()): Boolean {
        return state.lastRefreshedMs <= 0L || (nowMs - state.lastRefreshedMs) > CACHE_TTL_MS
    }

    suspend fun refreshFromNetwork(optionalApiKey: String? = null): AiNewsResult<ModelCatalogueState> =
        withContext(Dispatchers.IO) {
            val builder = Request.Builder()
                .url(MODELS_URL)
                .get()
                .addHeader("Accept", "application/json")
            if (!optionalApiKey.isNullOrBlank()) {
                builder.addHeader("Authorization", "Bearer ${optionalApiKey.trim()}")
            }
            try {
                httpClient.newCall(builder.build()).execute().use { resp ->
                    val code = resp.code
                    val body = resp.body?.string().orEmpty()
                    if (code !in 200..299) {
                        return@withContext AiNewsResult.Failure(
                            kind = if (code == 429) ProviderErrorKind.RATE_LIMITED_429 else ProviderErrorKind.NETWORK_ERROR,
                            message = "Could not refresh OpenRouter model catalogue (HTTP $code).",
                            httpCode = code
                        )
                    }
                    val verified = OpenRouterModelValidator.parseAndFilterCatalogue(body)
                    val now = System.currentTimeMillis()
                    val state = ModelCatalogueState(verified, now)
                    try {
                        val tmp = File(cacheFile.parentFile, cacheFile.name + ".tmp")
                        tmp.writeText(OpenRouterModelValidator.serializeCatalogue(verified, now), Charsets.UTF_8)
                        if (!tmp.renameTo(cacheFile)) {
                            cacheFile.writeText(OpenRouterModelValidator.serializeCatalogue(verified, now), Charsets.UTF_8)
                            tmp.delete()
                        }
                    } catch (_: Exception) {}
                    AiNewsResult.Success(state)
                }
            } catch (_: Exception) {
                AiNewsResult.Failure(
                    ProviderErrorKind.NETWORK_ERROR,
                    "Network error refreshing OpenRouter models. Showing cached catalogue."
                )
            }
        }

    companion object {
        const val MODELS_URL = "https://openrouter.ai/api/v1/models"
        private const val CACHE_TTL_MS = 24L * 60L * 60L * 1000L

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    }
}
