package com.oanda.litechart.ainews

import org.json.JSONObject
import java.util.Locale

/**
 * Pure Kotlin defensive parser for APIHub TradingView endpoints:
 * - GET /v1/symbol/news
 * - GET /v1/symbol/ideas
 * - GET /v1/idea/details
 */
object TradingViewParser {

    fun parseSymbolNews(
        rawJson: String,
        tvSymbol: String,
        dccSymbol: String?,
        retrievedAtMs: Long = System.currentTimeMillis()
    ): Pair<List<NewsStory>, Int?> {
        val root = try { JSONObject(rawJson.trim()) } catch (_: Exception) { null }
        val page = MarketTextUtils.optIntOrNull(root, "page") ?: 1
        val pages = MarketTextUtils.optIntOrNull(root, "pages") ?: 1
        val nextPage = if (page < pages) page + 1 else null
        val arr = MarketTextUtils.extractArray(rawJson, "news", "data", "items", "articles")
            ?: return emptyList<NewsStory>() to null
        val seen = HashSet<String>()
        val out = ArrayList<NewsStory>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val rawTitle = MarketTextUtils.optNonBlank(obj, "title", "headline", "name") ?: continue
            val headline = MarketTextUtils.sanitizeText(rawTitle)
            if (headline.isBlank()) continue
            val rawId = MarketTextUtils.optNonBlank(obj, "id", "news_id", "story_id", "uuid")
            val storyId = if (rawId != null) "tv_n_${rawId}" else "tv_n_${headline.lowercase(Locale.US).hashCode().toUInt()}"
            if (!seen.add(storyId)) continue

            val source = MarketTextUtils.optNonBlank(obj, "provider", "source", "publisher")
                ?.let { MarketTextUtils.sanitizeText(it) } ?: "TradingView"
            val summary = MarketTextUtils.optNonBlank(obj, "summary", "description", "snippet")
                ?.let { MarketTextUtils.sanitizeText(it) }
            val dateIso = MarketTextUtils.optNonBlank(obj, "published", "published_at", "date", "time", "created_at")
            val publishedMs = MarketTextUtils.parseEpochMs(dateIso, assumeUtcIfNoZone = true)
            val safeUrl = MarketTextUtils.sanitizeExternalUrl(
                MarketTextUtils.optNonBlank(obj, "link", "url", "story_url", "source_url")
            )
            val imageUrl = MarketTextUtils.sanitizeImageUrl(
                MarketTextUtils.optNonBlank(obj, "image", "image_url", "thumbnail")
            )
            val related = ArrayList<String>()
            val relArr = obj.optJSONArray("related_symbols") ?: obj.optJSONArray("relatedSymbols") ?: obj.optJSONArray("symbols")
            if (relArr != null) {
                for (j in 0 until relArr.length()) {
                    val item = relArr.opt(j) ?: continue
                    val label = when (item) {
                        is JSONObject -> MarketTextUtils.optNonBlank(item, "symbol", "name")
                        is String -> item.trim().takeIf { it.isNotEmpty() }
                        else -> null
                    }
                    if (!label.isNullOrBlank()) related.add(MarketTextUtils.sanitizeText(label))
                }
            }
            if (!related.contains(tvSymbol)) related.add(0, tvSymbol)
            val cleanDcc = dccSymbol?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
            val categories = buildList {
                add(tvSymbol)
                if (cleanDcc != null) add(cleanDcc)
                addAll(related)
            }.distinct()

            out.add(
                NewsStory(
                    storyId = storyId,
                    headline = headline,
                    summary = summary,
                    body = null,
                    source = source,
                    publishedAtIso = dateIso,
                    publishedAtMs = publishedMs,
                    articleUrl = safeUrl,
                    currency = cleanDcc ?: tvSymbol.substringAfter(':'),
                    categories = categories,
                    impact = null,
                    commentCount = null,
                    retrievedAtMs = retrievedAtMs,
                    provider = "tradingview",
                    imageUrl = imageUrl,
                    relatedSymbols = related.distinct()
                )
            )
        }
        return out.sortedByDescending { it.publishedAtMs ?: it.retrievedAtMs } to nextPage
    }

    fun parseSymbolIdeas(
        rawJson: String,
        tvSymbol: String,
        dccSymbol: String?,
        retrievedAtMs: Long = System.currentTimeMillis()
    ): Pair<List<TradingViewIdea>, Int?> {
        val root = try { JSONObject(rawJson.trim()) } catch (_: Exception) { null }
        val page = MarketTextUtils.optIntOrNull(root, "page") ?: 1
        val pages = MarketTextUtils.optIntOrNull(root, "pages") ?: 1
        val nextPage = if (page < pages) page + 1 else null
        val arr = MarketTextUtils.extractArray(rawJson, "ideas", "data", "items")
            ?: return emptyList<TradingViewIdea>() to null
        val seen = HashSet<String>()
        val out = ArrayList<TradingViewIdea>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val idea = parseIdeaObject(obj, tvSymbol, dccSymbol, retrievedAtMs) ?: continue
            if (seen.add(idea.ideaId)) out.add(idea)
        }
        return out.sortedByDescending { it.createdAtMs ?: it.retrievedAtMs } to nextPage
    }

    fun parseIdeaDetails(
        rawJson: String,
        fallbackTvSymbol: String,
        fallbackDccSymbol: String?,
        retrievedAtMs: Long = System.currentTimeMillis()
    ): TradingViewIdea? {
        return try {
            val root = JSONObject(rawJson.trim())
            val obj = root.optJSONObject("idea") ?: root.optJSONObject("data") ?: root
            parseIdeaObject(obj, fallbackTvSymbol, fallbackDccSymbol, retrievedAtMs, detailFetchedAtMs = retrievedAtMs)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseIdeaObject(
        obj: JSONObject,
        fallbackTvSymbol: String,
        fallbackDccSymbol: String?,
        retrievedAtMs: Long,
        detailFetchedAtMs: Long? = null
    ): TradingViewIdea? {
        val rawTitle = MarketTextUtils.optNonBlank(obj, "title", "name") ?: return null
        val title = MarketTextUtils.sanitizeText(rawTitle)
        if (title.isBlank()) return null

        val ideaId = MarketTextUtils.optNonBlank(obj, "idea_id", "ideaId", "id")
            ?: "tv_i_${title.lowercase(Locale.US).hashCode().toUInt()}"
        val symbol = MarketTextUtils.optNonBlank(obj, "symbol")?.uppercase(Locale.US) ?: fallbackTvSymbol
        val description = MarketTextUtils.optNonBlank(obj, "description", "summary")
            ?.let { MarketTextUtils.sanitizeText(it) }
        val fullText = MarketTextUtils.optNonBlank(obj, "text", "body", "full_text")
            ?.let { MarketTextUtils.sanitizeText(it) }
        val imageUrl = MarketTextUtils.sanitizeImageUrl(MarketTextUtils.optNonBlank(obj, "image", "image_url", "chart_image"))
        val url = MarketTextUtils.sanitizeExternalUrl(MarketTextUtils.optNonBlank(obj, "url", "link"))
        val timeframe = MarketTextUtils.optNonBlank(obj, "interval", "timeframe", "resolution")
            ?.let { MarketTextUtils.sanitizeText(it) }
        val direction = MarketTextUtils.optNonBlank(obj, "direction", "bias")
            ?.lowercase(Locale.US)
            ?.takeIf { it == "long" || it == "short" }

        val authorObj = obj.optJSONObject("author")
        val author = when {
            authorObj != null -> MarketTextUtils.optNonBlank(authorObj, "username", "name", "display_name")
            else -> MarketTextUtils.optNonBlank(obj, "author", "username")
        }?.let { MarketTextUtils.sanitizeText(it) }

        val likes = MarketTextUtils.optIntOrNull(obj, "likes", "likes_count")?.takeIf { it >= 0 }
        val comments = MarketTextUtils.optIntOrNull(obj, "comments", "comments_count")?.takeIf { it >= 0 }
        val views = MarketTextUtils.optIntOrNull(obj, "views", "views_count")?.takeIf { it >= 0 }

        val createdIso = MarketTextUtils.optNonBlank(obj, "created_at", "published_at", "date", "time")
        val createdMs = MarketTextUtils.parseEpochMs(createdIso, assumeUtcIfNoZone = true)

        val tags = ArrayList<String>()
        val tagsArr = obj.optJSONArray("tags")
        if (tagsArr != null) {
            for (j in 0 until tagsArr.length()) {
                val t = tagsArr.optString(j, "").trim()
                if (t.isNotEmpty()) tags.add(MarketTextUtils.sanitizeText(t))
            }
        }

        return TradingViewIdea(
            ideaId = ideaId,
            dccSymbol = fallbackDccSymbol?.trim()?.uppercase(Locale.US) ?: symbol.substringAfter(':'),
            tvSymbol = symbol,
            title = title,
            description = description,
            fullText = fullText,
            imageUrl = imageUrl,
            url = url,
            timeframe = timeframe,
            direction = direction,
            author = author,
            likes = likes,
            comments = comments,
            views = views,
            createdAtIso = createdIso,
            createdAtMs = createdMs,
            isVideo = MarketTextUtils.optBooleanOrNull(obj, "is_video") == true,
            isEducation = MarketTextUtils.optBooleanOrNull(obj, "is_education") == true,
            isEditorsPick = MarketTextUtils.optBooleanOrNull(obj, "is_editors_pick") == true,
            isHot = MarketTextUtils.optBooleanOrNull(obj, "is_hot") == true,
            tags = tags.distinct(),
            retrievedAtMs = retrievedAtMs,
            detailFetchedAtMs = detailFetchedAtMs
        )
    }
}
