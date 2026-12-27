package com.oanda.litechart.ainews

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Full 5-section AI News Free Edition module integrated as a native dark-theme BottomSheetDialog.
 * Tabs: News | Calendar | Insights | Assistant | Briefing
 *
 * Opening this sheet displays cached data immediately with ZERO automatic outbound API calls.
 */
object AiNewsDialog {

    private const val BG_SHEET = "#111722"
    private const val BG_SURFACE = "#181F2C"
    private const val BG_CARD = "#1D2736"
    private const val STROKE = "#2E3B4E"
    private const val ACCENT = "#E6D4AC"
    private const val TEXT_PRIMARY = "#F3F4F6"
    private const val TEXT_MUTED = "#9AA6B7"
    private const val RED_HIGH = "#EF4444"
    private const val AMBER_MED = "#F59E0B"
    private const val BLUE_LOW = "#60A5FA"
    private const val GREY_HOL = "#9CA3AF"
    private const val NEUTRAL_UNK = "#94A3B8"
    private const val BULL_GREEN = "#34D399"
    private const val BEAR_RED = "#F87171"

    private enum class Tab(val label: String) {
        NEWS("News"),
        CALENDAR("Calendar"),
        INSIGHTS("Insights"),
        ASSISTANT("Assistant"),
        BRIEFING("Briefing")
    }

    fun show(
        activity: Activity,
        repo: AiNewsRepository,
        activeSymbolProvider: () -> Pair<String, String>?, // symbol to displayName
        activeTimeframeProvider: () -> String,
        onDismissed: (() -> Unit)? = null
    ): BottomSheetDialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        fun dp(v: Int): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics
        ).toInt()

        fun rounded(color: String, radiusDp: Int, strokeColor: String? = null): GradientDrawable =
            GradientDrawable().apply {
                setColor(Color.parseColor(color))
                cornerRadius = dp(radiusDp).toFloat()
                if (strokeColor != null) setStroke(dp(1), Color.parseColor(strokeColor))
            }

        fun rippleRounded(color: String, radiusDp: Int, strokeColor: String? = STROKE): RippleDrawable {
            val base = rounded(color, radiusDp, strokeColor)
            return RippleDrawable(ColorStateList.valueOf(Color.parseColor("#33E6D4AC")), base, base)
        }

        fun makeBtn(
            label: String,
            textColor: String = TEXT_PRIMARY,
            bg: String = "#243043",
            stroke: String = STROKE
        ): Button = Button(activity).apply {
            text = label
            isAllCaps = false
            textSize = 11.5f
            setTextColor(Color.parseColor(textColor))
            background = rippleRounded(bg, 8, stroke)
            minimumHeight = dp(32)
            minHeight = dp(32)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }

        fun currentChartContext(): ChartContext? {
            if (!repo.autoChartContextEnabled) return null
            val pair = activeSymbolProvider() ?: return null
            return ChartContextResolver.resolve(pair.first, pair.second, activeTimeframeProvider())
        }

        fun openSafeUrl(rawUrl: String?) {
            val safe = ForexFactoryParser.sanitizeExternalUrl(rawUrl)
            if (safe == null) {
                Toast.makeText(activity, "No valid external link supplied by source.", Toast.LENGTH_SHORT).show()
                return
            }
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(safe)).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                }
                activity.startActivity(intent)
            } catch (_: Exception) {
                Toast.makeText(activity, "No browser available to open link.", Toast.LENGTH_SHORT).show()
            }
        }

        fun copyText(label: String, text: String) {
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            Toast.makeText(activity, "Copied to clipboard", Toast.LENGTH_SHORT).show()
        }

        val dialog = BottomSheetDialog(activity)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(BG_SHEET))
            val maxH = (activity.resources.displayMetrics.heightPixels * 0.90f).toInt()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, maxH)
            minimumHeight = (activity.resources.displayMetrics.heightPixels * 0.72f).toInt()
        }

        // ---------- Header ----------
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(10), dp(8))
            setBackgroundColor(Color.parseColor(BG_SURFACE))
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleTv = TextView(activity).apply {
            text = "AI News Free Edition"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(ACCENT))
        }
        val subtitleTv = TextView(activity).apply {
            textSize = 10.5f
            setTextColor(Color.parseColor(TEXT_MUTED))
        }
        titleCol.addView(titleTv)
        titleCol.addView(subtitleTv)

        val settingsBtn = makeBtn("Keys", ACCENT, "#222E40", "#3D4C63").apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply {
                rightMargin = dp(6)
            }
        }
        val closeBtn = makeBtn("Close", TEXT_MUTED, "#1A2332", STROKE).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30))
        }
        closeBtn.setOnClickListener { dialog.dismiss() }
        header.addView(titleCol)
        header.addView(settingsBtn)
        header.addView(closeBtn)
        root.addView(header)

        // ---------- Quota / Status Bar ----------
        fun updateHeaderSubtitle() {
            val ah = repo.quotaManager.getApiHubState()
            val gm = repo.quotaManager.getGeminiState()
            val ctx = currentChartContext()
            val ctxLabel = ctx?.let { " · ${it.displayName} ${it.timeframe}" } ?: ""
            subtitleTv.text = "APIHub ${ah.usedCount}/${ah.hardLimit} mo · Gemini ${gm.usedCount}/${gm.configuredLimit} day$ctxLabel"
        }

        // ---------- Tab Strip ----------
        val tabBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setBackgroundColor(Color.parseColor("#141B27"))
        }
        val tabScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabBar)
        }
        root.addView(tabScroll)

        val tabButtons = LinkedHashMap<Tab, TextView>()
        val contentHost = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(contentHost)

        // Shared state
        var activeTab = Tab.NEWS
        var newsSearchQuery = ""
        var newsCurrencyFilter = "ALL"
        var newsBookmarksOnly = false
        var cachedStories: List<NewsStory> = emptyList()
        var cachedCalendar: List<CalendarEvent> = emptyList()
        var cachedAnalyses: List<AiAnalysis> = emptyList()
        var cachedBriefing: AiAnalysis? = null
        var calDateStr = ForexFactoryParser.todayIstDateString()
        var calSearchQuery = ""
        var calCurrencyFilter = "ALL"
        val calEnabledImpacts = mutableSetOf(
            CalendarImpact.HIGH, CalendarImpact.MEDIUM, CalendarImpact.LOW,
            CalendarImpact.HOLIDAY, CalendarImpact.UNKNOWN
        )
        val calExpandedIds = mutableSetOf<String>()
        var conversations: List<AiChatConversation> = emptyList()
        var activeConv: AiChatConversation? = null
        var activeMessages: List<AiChatMessage> = emptyList()

        // Status banner builder
        fun statusCard(text: String, textColor: String = TEXT_MUTED, bg: String = "#17202E"): TextView =
            TextView(activity).apply {
                this.text = text
                textSize = 11.5f
                setTextColor(Color.parseColor(textColor))
                background = rounded(bg, 8, STROKE)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }

        fun analysisCard(a: AiAnalysis, headerTitle: String? = null): View {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(BG_CARD, 10, STROKE)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
            if (!headerTitle.isNullOrBlank()) {
                card.addView(TextView(activity).apply {
                    text = headerTitle
                    textSize = 12.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(ACCENT))
                    setPadding(0, 0, 0, dp(4))
                })
            }
            val metaRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(6))
            }
            val sentColor = when (a.sentiment) {
                NewsSentiment.BULLISH -> BULL_GREEN
                NewsSentiment.BEARISH -> BEAR_RED
                NewsSentiment.MIXED -> AMBER_MED
                NewsSentiment.UNCLEAR -> NEUTRAL_UNK
                NewsSentiment.NEUTRAL -> TEXT_MUTED
            }
            metaRow.addView(TextView(activity).apply {
                text = "Sentiment: ${a.sentiment.label}"
                textSize = 10.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(sentColor))
                background = rounded("#141B27", 6, sentColor)
                setPadding(dp(7), dp(3), dp(7), dp(3))
            })
            metaRow.addView(TextView(activity).apply {
                text = "  ${a.evidenceLabel}"
                textSize = 10.5f
                setTextColor(Color.parseColor(TEXT_MUTED))
            })
            card.addView(metaRow)

            card.addView(TextView(activity).apply {
                text = a.summary
                textSize = 12.5f
                setTextColor(Color.parseColor(TEXT_PRIMARY))
                setLineSpacing(dp(2).toFloat(), 1f)
            })
            if (!a.detailedSummary.isNullOrBlank() && a.detailedSummary != a.summary) {
                card.addView(TextView(activity).apply {
                    text = a.detailedSummary
                    textSize = 11.5f
                    setTextColor(Color.parseColor("#CBD5E1"))
                    setPadding(0, dp(6), 0, 0)
                })
            }
            if (!a.sentimentBasis.isNullOrBlank()) {
                card.addView(TextView(activity).apply {
                    text = "Basis (interpretation): ${a.sentimentBasis}"
                    textSize = 11f
                    setTextColor(Color.parseColor(TEXT_MUTED))
                    setPadding(0, dp(6), 0, 0)
                })
            }
            fun addSection(label: String, items: List<String>, color: String = "#CBD5E1") {
                if (items.isEmpty()) return
                card.addView(TextView(activity).apply {
                    text = label
                    textSize = 11f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(ACCENT))
                    setPadding(0, dp(7), 0, dp(2))
                })
                card.addView(TextView(activity).apply {
                    text = items.joinToString("\n") { "• $it" }
                    textSize = 11.5f
                    setTextColor(Color.parseColor(color))
                })
            }
            addSection("Key facts", a.facts)
            if (a.relevantInstruments.isNotEmpty()) {
                addSection("Relevant instruments", listOf(a.relevantInstruments.joinToString(", ")))
            }
            addSection("Possible market implications", a.marketImplications)
            addSection("Conflicting information", a.conflicts, AMBER_MED)
            addSection("Uncertainties / missing info", a.uncertainties, TEXT_MUTED)
            if (a.sourceIds.isNotEmpty()) {
                card.addView(TextView(activity).apply {
                    text = "Sources: ${a.sourceIds.joinToString(", ")}"
                    textSize = 10f
                    setTextColor(Color.parseColor(TEXT_MUTED))
                    setPadding(0, dp(6), 0, 0)
                })
            }
            val footRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, 0)
            }
            footRow.addView(TextView(activity).apply {
                text = "Model: ${a.displayModel()} · ${ForexFactoryParser.formatIstDateTime(a.createdAtMs)}"
                textSize = 10f
                setTextColor(Color.parseColor("#7D8A9E"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            val copyBtn = makeBtn("Copy", TEXT_MUTED, "#151D2B").apply {
                textSize = 10f
                minimumHeight = dp(26)
                minHeight = dp(26)
                setOnClickListener {
                    copyText("AI Analysis", buildString {
                        appendLine(a.summary)
                        a.detailedSummary?.let { appendLine("\n$it") }
                        if (a.facts.isNotEmpty()) appendLine("\nFacts:\n" + a.facts.joinToString("\n") { "- $it" })
                        if (a.marketImplications.isNotEmpty()) appendLine("\nImplications:\n" + a.marketImplications.joinToString("\n") { "- $it" })
                        if (a.conflicts.isNotEmpty()) appendLine("\nConflicts:\n" + a.conflicts.joinToString("\n") { "- $it" })
                        appendLine("\nSentiment: ${a.sentiment.label} (${a.evidenceLabel})")
                        appendLine("Model: ${a.displayModel()}")
                    })
                }
            }
            footRow.addView(copyBtn)
            card.addView(footRow)
            return card
        }

        fun showAnalysisDialog(title: String, a: AiAnalysis) {
            val sv = ScrollView(activity).apply {
                setPadding(dp(12), dp(8), dp(12), dp(8))
                addView(analysisCard(a))
            }
            AlertDialog.Builder(activity)
                .setTitle(title)
                .setView(sv)
                .setPositiveButton("Close", null)
                .show()
        }

        lateinit var renderActiveTab: () -> Unit

        fun updateTabStyles() {
            for ((tab, tv) in tabButtons) {
                val selected = tab == activeTab
                tv.setTextColor(Color.parseColor(if (selected) "#141A24" else TEXT_MUTED))
                tv.background = rounded(if (selected) ACCENT else "#1D2736", 8, if (selected) ACCENT else STROKE)
                tv.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            }
        }

        // ---------- TAB 1: MARKET NEWS ----------
        fun buildNewsTab(): View {
            val wrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            val topControls = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            val searchEt = EditText(activity).apply {
                hint = "Search headlines, currency, source…"
                setHintTextColor(Color.parseColor("#6E7B8F"))
                setTextColor(Color.parseColor(TEXT_PRIMARY))
                textSize = 12f
                isSingleLine = true
                setText(newsSearchQuery)
                background = rounded(BG_SURFACE, 8, STROKE)
                setPadding(dp(10), dp(7), dp(10), dp(7))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = dp(6)
                }
            }
            val refreshBtn = makeBtn("Refresh", ACCENT, "#222E40", "#3D4C63")
            topControls.addView(searchEt)
            topControls.addView(refreshBtn)
            wrap.addView(topControls)

            val filterRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 0, 0, dp(8))
            }
            val bmBtn = makeBtn(
                if (newsBookmarksOnly) "★ Saved ON" else "☆ Saved",
                if (newsBookmarksOnly) "#141A24" else TEXT_MUTED,
                if (newsBookmarksOnly) ACCENT else BG_CARD
            ).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply {
                    rightMargin = dp(6)
                }
            }
            filterRow.addView(bmBtn)
            val currencies = (listOf("ALL") + cachedStories.mapNotNull { it.currency }.distinct().sorted()).distinct()
            for (ccy in currencies.take(10)) {
                val sel = newsCurrencyFilter == ccy
                val chip = makeBtn(ccy, if (sel) "#141A24" else TEXT_MUTED, if (sel) ACCENT else BG_CARD).apply {
                    textSize = 10.5f
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply {
                        rightMargin = dp(4)
                    }
                    setOnClickListener {
                        newsCurrencyFilter = ccy
                        renderActiveTab()
                    }
                }
                filterRow.addView(chip)
            }
            wrap.addView(HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                addView(filterRow)
            })

            val statusTv = statusCard("Loading cached stories…")
            wrap.addView(statusTv)
            val listContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val scroll = ScrollView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                addView(listContainer)
            }
            wrap.addView(scroll)

            fun renderStoryList(customStatus: String? = null, statusColor: String = TEXT_MUTED) {
                listContainer.removeAllViews()
                val q = newsSearchQuery.trim().lowercase(Locale.US)
                val filtered = cachedStories.filter { s ->
                    val okBm = !newsBookmarksOnly || s.isBookmarked
                    val okCcy = newsCurrencyFilter == "ALL" || s.currency.equals(newsCurrencyFilter, ignoreCase = true)
                    val okQ = q.isEmpty() ||
                        s.headline.lowercase(Locale.US).contains(q) ||
                        s.summary.orEmpty().lowercase(Locale.US).contains(q) ||
                        s.source.orEmpty().lowercase(Locale.US).contains(q) ||
                        s.currency.orEmpty().lowercase(Locale.US).contains(q)
                    okBm && okCcy && okQ
                }
                val hasKey = repo.keyStore.hasKey(ProviderKeyType.APIHUB_FOREX_FACTORY)
                if (customStatus != null) {
                    statusTv.text = customStatus
                    statusTv.setTextColor(Color.parseColor(statusColor))
                } else if (!hasKey && cachedStories.isEmpty()) {
                    statusTv.text = "APIHub key not configured. Tap Keys to add your Forex Factory API key."
                    statusTv.setTextColor(Color.parseColor(AMBER_MED))
                } else if (cachedStories.isEmpty()) {
                    statusTv.text = "No cached news yet. Tap Refresh to fetch from APIHub (counts as 1 request of 80/month)."
                    statusTv.setTextColor(Color.parseColor(TEXT_MUTED))
                } else {
                    statusTv.text = "Showing ${filtered.size} of ${cachedStories.size} cached stories. Zero requests used for local search/filtering."
                    statusTv.setTextColor(Color.parseColor(TEXT_MUTED))
                }

                if (filtered.isEmpty()) {
                    listContainer.addView(statusCard("No matching stories."))
                    return
                }
                for (s in filtered) {
                    val card = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = rounded(BG_CARD, 10, STROKE)
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(8) }
                    }
                    card.addView(TextView(activity).apply {
                        text = s.headline
                        textSize = 13f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor(TEXT_PRIMARY))
                    })
                    val meta = buildList {
                        s.currency?.let { add(it) }
                        s.source?.let { add(it) }
                        if (s.publishedAtMs != null) add(ForexFactoryParser.formatIstDateTime(s.publishedAtMs))
                        else s.publishedAtIso?.let { add(it) }
                        s.impact?.let { add("Impact: $it") }
                    }.joinToString(" · ")
                    if (meta.isNotEmpty()) {
                        card.addView(TextView(activity).apply {
                            text = meta
                            textSize = 10.5f
                            setTextColor(Color.parseColor(ACCENT))
                            setPadding(0, dp(3), 0, dp(4))
                        })
                    }
                    val snippet = s.summary ?: s.body?.take(260)
                    if (!snippet.isNullOrBlank()) {
                        card.addView(TextView(activity).apply {
                            text = snippet
                            textSize = 11.5f
                            setTextColor(Color.parseColor("#CBD5E1"))
                            setPadding(0, 0, 0, dp(6))
                        })
                    }
                    val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                    val starBtn = makeBtn(
                        if (s.isBookmarked) "★ Saved" else "☆ Save",
                        if (s.isBookmarked) ACCENT else TEXT_MUTED,
                        "#151D2B"
                    ).apply {
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(4) }
                        setOnClickListener {
                            scope.launch {
                                val next = !s.isBookmarked
                                repo.toggleBookmark(s.storyId, next)
                                cachedStories = repo.getCachedNewsStories()
                                renderStoryList()
                            }
                        }
                    }
                    val detailsBtn = makeBtn("Details", TEXT_PRIMARY, "#151D2B").apply {
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(4) }
                        setOnClickListener {
                            if (!s.body.isNullOrBlank() && s.body.length > 220) {
                                AlertDialog.Builder(activity)
                                    .setTitle(s.headline)
                                    .setMessage(s.body)
                                    .setPositiveButton("Close", null)
                                    .show()
                            } else {
                                scope.launch {
                                    statusTv.text = "Loading story details…"
                                    when (val res = repo.fetchStoryDetail(s.storyId)) {
                                        is AiNewsResult.Success -> {
                                            cachedStories = repo.getCachedNewsStories()
                                            updateHeaderSubtitle()
                                            renderStoryList()
                                            AlertDialog.Builder(activity)
                                                .setTitle(res.data.headline)
                                                .setMessage(res.data.body ?: res.data.summary ?: "No additional body returned by APIHub.")
                                                .setPositiveButton("Close", null)
                                                .show()
                                        }
                                        is AiNewsResult.Failure -> {
                                            updateHeaderSubtitle()
                                            renderStoryList(res.message, BEAR_RED)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    val aiBtn = makeBtn("AI Summary", ACCENT, "#222E40", "#3D4C63").apply {
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(4) }
                        setOnClickListener {
                            isEnabled = false
                            text = "Summarizing…"
                            scope.launch {
                                val res = repo.analyzeStory(s, currentChartContext(), detailed = false)
                                isEnabled = true
                                text = "AI Summary"
                                updateHeaderSubtitle()
                                when (res) {
                                    is AiNewsResult.Success -> {
                                        cachedAnalyses = repo.getRecentAnalyses()
                                        showAnalysisDialog(
                                            if (res.fromCache) "Short AI Summary (Cached)" else "Short AI Summary",
                                            res.data
                                        )
                                    }
                                    is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    }
                    val aiDetailBtn = makeBtn("Detailed AI", ACCENT, "#1B2638", "#3D4C63").apply {
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(4) }
                        setOnClickListener {
                            isEnabled = false
                            text = "Analyzing…"
                            scope.launch {
                                val res = repo.analyzeStory(s, currentChartContext(), detailed = true)
                                isEnabled = true
                                text = "Detailed AI"
                                updateHeaderSubtitle()
                                when (res) {
                                    is AiNewsResult.Success -> {
                                        cachedAnalyses = repo.getRecentAnalyses()
                                        showAnalysisDialog(
                                            if (res.fromCache) "Detailed AI Analysis (Cached)" else "Detailed AI Analysis",
                                            res.data
                                        )
                                    }
                                    is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    }
                    actions.addView(starBtn)
                    actions.addView(detailsBtn)
                    actions.addView(aiBtn)
                    actions.addView(aiDetailBtn)
                    if (s.articleUrl != null) {
                        val openBtn = makeBtn("Source ↗", BLUE_LOW, "#151D2B").apply {
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28))
                            setOnClickListener { openSafeUrl(s.articleUrl) }
                        }
                        actions.addView(openBtn)
                    }
                    card.addView(HorizontalScrollView(activity).apply {
                        isHorizontalScrollBarEnabled = false
                        addView(actions)
                    })
                    listContainer.addView(card)
                }
            }

            bmBtn.setOnClickListener {
                newsBookmarksOnly = !newsBookmarksOnly
                renderActiveTab()
            }
            searchEt.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    newsSearchQuery = s?.toString().orEmpty()
                    renderStoryList()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
            refreshBtn.setOnClickListener {
                refreshBtn.isEnabled = false
                refreshBtn.text = "Loading…"
                scope.launch {
                    val res = repo.refreshNewsStories(force = true)
                    refreshBtn.isEnabled = true
                    refreshBtn.text = "Refresh"
                    updateHeaderSubtitle()
                    when (res) {
                        is AiNewsResult.Success -> {
                            cachedStories = res.data
                            renderStoryList(
                                if (res.fromCache) "Using recent cached news." else "Updated ${res.data.size} stories from APIHub.",
                                BULL_GREEN
                            )
                        }
                        is AiNewsResult.Failure -> renderStoryList(res.message, BEAR_RED)
                    }
                }
            }

            renderStoryList()
            return wrap
        }

        // ---------- TAB 2: ECONOMIC CALENDAR ----------
        fun buildCalendarTab(): View {
            val wrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            val today = ForexFactoryParser.todayIstDateString()
            fun shiftDate(deltaDays: Long) {
                val base = try {
                    java.time.LocalDate.parse(calDateStr)
                } catch (_: Exception) {
                    java.time.LocalDate.parse(today)
                }
                calDateStr = base.plusDays(deltaDays).toString()
                scope.launch {
                    cachedCalendar = repo.getCachedCalendarForDate(calDateStr)
                    renderActiveTab()
                }
            }
            val topRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            val prevBtn = makeBtn("◀", TEXT_PRIMARY, BG_CARD).apply {
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(30)).apply { rightMargin = dp(4) }
                setOnClickListener { shiftDate(-1) }
            }
            val todayBtn = makeBtn("Today", if (calDateStr == today) "#141A24" else TEXT_MUTED, if (calDateStr == today) ACCENT else BG_CARD).apply {
                textSize = 10.5f
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply { rightMargin = dp(4) }
                setOnClickListener {
                    calDateStr = today
                    scope.launch {
                        cachedCalendar = repo.getCachedCalendarForDate(calDateStr)
                        renderActiveTab()
                    }
                }
            }
            val nextBtn = makeBtn("▶", TEXT_PRIMARY, BG_CARD).apply {
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(30)).apply { rightMargin = dp(6) }
                setOnClickListener { shiftDate(1) }
            }
            topRow.addView(prevBtn)
            topRow.addView(todayBtn)
            topRow.addView(nextBtn)
            topRow.addView(TextView(activity).apply {
                text = "$calDateStr (IST)"
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(TEXT_PRIMARY))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            val refreshBtn = makeBtn("Refresh", ACCENT, "#222E40", "#3D4C63")
            topRow.addView(refreshBtn)
            wrap.addView(topRow)

            val calSearchEt = EditText(activity).apply {
                hint = "Search event name or currency…"
                setHintTextColor(Color.parseColor("#6E7B8F"))
                setTextColor(Color.parseColor(TEXT_PRIMARY))
                textSize = 11.5f
                isSingleLine = true
                setText(calSearchQuery)
                background = rounded(BG_SURFACE, 8, STROKE)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            wrap.addView(calSearchEt)

            // Impact filters (ALL enabled by default)
            val impactRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            for (imp in CalendarImpact.values()) {
                val enabled = calEnabledImpacts.contains(imp)
                val impColor = when (imp) {
                    CalendarImpact.HIGH -> RED_HIGH
                    CalendarImpact.MEDIUM -> AMBER_MED
                    CalendarImpact.LOW -> BLUE_LOW
                    CalendarImpact.HOLIDAY -> GREY_HOL
                    CalendarImpact.UNKNOWN -> NEUTRAL_UNK
                }
                val chip = makeBtn(
                    imp.displayLabel,
                    if (enabled) "#141A24" else TEXT_MUTED,
                    if (enabled) impColor else BG_CARD,
                    impColor
                ).apply {
                    textSize = 10f
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(27)).apply {
                        rightMargin = dp(4)
                    }
                    setOnClickListener {
                        if (calEnabledImpacts.contains(imp)) calEnabledImpacts.remove(imp)
                        else calEnabledImpacts.add(imp)
                        renderActiveTab()
                    }
                }
                impactRow.addView(chip)
            }
            wrap.addView(HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                setPadding(0, 0, 0, dp(6))
                addView(impactRow)
            })

            // Currency filter chips
            val ccyRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val ccys = (listOf("ALL") + cachedCalendar.map { it.currency }.distinct().sorted()).distinct()
            for (ccy in ccys.take(12)) {
                val sel = calCurrencyFilter == ccy
                ccyRow.addView(makeBtn(ccy, if (sel) "#141A24" else TEXT_MUTED, if (sel) ACCENT else BG_CARD).apply {
                    textSize = 10f
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(26)).apply {
                        rightMargin = dp(4)
                    }
                    setOnClickListener {
                        calCurrencyFilter = ccy
                        renderActiveTab()
                    }
                })
            }
            wrap.addView(HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                setPadding(0, 0, 0, dp(8))
                addView(ccyRow)
            })

            val statusTv = statusCard("Loading cached calendar…")
            wrap.addView(statusTv)

            val listContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            wrap.addView(ScrollView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                addView(listContainer)
            })

            fun addEventCard(e: CalendarEvent) {
                val impColor = when (e.impact) {
                    CalendarImpact.HIGH -> RED_HIGH
                    CalendarImpact.MEDIUM -> AMBER_MED
                    CalendarImpact.LOW -> BLUE_LOW
                    CalendarImpact.HOLIDAY -> GREY_HOL
                    CalendarImpact.UNKNOWN -> NEUTRAL_UNK
                }
                val expanded = calExpandedIds.contains(e.eventId)
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(BG_CARD, 10, STROKE)
                    setPadding(dp(12), dp(9), dp(12), dp(9))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(7) }
                    setOnClickListener {
                        if (expanded) calExpandedIds.remove(e.eventId) else calExpandedIds.add(e.eventId)
                        renderActiveTab()
                    }
                }
                val row1 = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                row1.addView(TextView(activity).apply {
                    text = e.currency
                    textSize = 10.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(ACCENT))
                    setPadding(0, 0, dp(8), 0)
                })
                row1.addView(TextView(activity).apply {
                    text = e.impact.displayLabel
                    textSize = 9.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#141A24"))
                    background = rounded(impColor, 5)
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                })
                row1.addView(TextView(activity).apply {
                    text = "${e.date} · ${e.timeLabel}"
                    textSize = 10.5f
                    setTextColor(Color.parseColor(TEXT_MUTED))
                    gravity = Gravity.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                card.addView(row1)
                card.addView(TextView(activity).apply {
                    text = e.title
                    textSize = 12.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(TEXT_PRIMARY))
                    setPadding(0, dp(4), 0, 0)
                })
                if (expanded) {
                    val details = buildString {
                        appendLine("Actual: ${e.displayActual()}")
                        appendLine("Forecast: ${e.displayForecast()}")
                        appendLine("Previous: ${e.displayPrevious()}")
                        e.revisedPrevious?.let { appendLine("Revised previous: $it") }
                        e.actualVsForecast?.let { appendLine("Actual vs forecast: $it") }
                        e.revisionDirection?.let { appendLine("Revision direction: $it") }
                        e.notice?.let { appendLine("Notice: $it") }
                        e.historyAvailable?.let { appendLine("Historical data: ${if (it) "Available" else "Not available"}") }
                    }.trim()
                    card.addView(TextView(activity).apply {
                        text = details
                        textSize = 11.5f
                        setTextColor(Color.parseColor("#CBD5E1"))
                        setPadding(0, dp(6), 0, dp(6))
                    })
                    val explainBtn = makeBtn("Explain with AI", ACCENT, "#222E40", "#3D4C63").apply {
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28))
                        setOnClickListener {
                            isEnabled = false
                            text = "Explaining…"
                            scope.launch {
                                val res = repo.explainEvent(e, currentChartContext())
                                isEnabled = true
                                text = "Explain with AI"
                                updateHeaderSubtitle()
                                when (res) {
                                    is AiNewsResult.Success -> {
                                        cachedAnalyses = repo.getRecentAnalyses()
                                        showAnalysisDialog(
                                            if (res.fromCache) "${e.title} (Cached)" else e.title,
                                            res.data
                                        )
                                    }
                                    is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    }
                    card.addView(explainBtn)
                }
                listContainer.addView(card)
            }

            fun renderCalendar(customStatus: String? = null, statusColor: String = TEXT_MUTED) {
                listContainer.removeAllViews()
                val q = calSearchQuery.trim().lowercase(Locale.US)
                val filtered = cachedCalendar.filter { e ->
                    calEnabledImpacts.contains(e.impact) &&
                        (calCurrencyFilter == "ALL" || e.currency.equals(calCurrencyFilter, ignoreCase = true)) &&
                        (q.isEmpty() || e.title.lowercase(Locale.US).contains(q) || e.currency.lowercase(Locale.US).contains(q))
                }
                val hasKey = repo.keyStore.hasKey(ProviderKeyType.APIHUB_FOREX_FACTORY)
                if (customStatus != null) {
                    statusTv.text = customStatus
                    statusTv.setTextColor(Color.parseColor(statusColor))
                } else if (!hasKey && cachedCalendar.isEmpty()) {
                    statusTv.text = "APIHub key not configured. Tap Keys to add your Forex Factory API key."
                    statusTv.setTextColor(Color.parseColor(AMBER_MED))
                } else if (cachedCalendar.isEmpty()) {
                    statusTv.text = "No cached events for $calDateStr. Tap Refresh to fetch all impact levels (1 of 80/mo)."
                    statusTv.setTextColor(Color.parseColor(TEXT_MUTED))
                } else {
                    statusTv.text = "Showing ${filtered.size} of ${cachedCalendar.size} events ($calDateStr · IST). Tap to expand."
                    statusTv.setTextColor(Color.parseColor(TEXT_MUTED))
                }

                val timed = filtered.filter { !it.isAllDay }
                val allDay = filtered.filter { it.isAllDay }
                if (timed.isEmpty() && allDay.isEmpty()) {
                    listContainer.addView(statusCard("No events match the active local filters."))
                    return
                }
                for (e in timed) addEventCard(e)
                if (allDay.isNotEmpty()) {
                    listContainer.addView(TextView(activity).apply {
                        text = "ALL-DAY & HOLIDAYS"
                        textSize = 10.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor(GREY_HOL))
                        setPadding(dp(2), dp(8), 0, dp(4))
                    })
                    for (e in allDay) addEventCard(e)
                }
            }

            calSearchEt.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    calSearchQuery = s?.toString().orEmpty()
                    renderCalendar()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
            refreshBtn.setOnClickListener {
                refreshBtn.isEnabled = false
                refreshBtn.text = "Loading…"
                scope.launch {
                    val res = repo.refreshCalendarForDate(calDateStr, force = true)
                    refreshBtn.isEnabled = true
                    refreshBtn.text = "Refresh"
                    updateHeaderSubtitle()
                    when (res) {
                        is AiNewsResult.Success -> {
                            cachedCalendar = res.data
                            renderCalendar(
                                if (res.fromCache) "Using recent cached calendar." else "Loaded ${res.data.size} events for $calDateStr.",
                                BULL_GREEN
                            )
                        }
                        is AiNewsResult.Failure -> renderCalendar(res.message, BEAR_RED)
                    }
                }
            }

            renderCalendar()
            return wrap
        }

        // ---------- TAB 3: AI INSIGHTS ----------
        fun buildInsightsTab(): View {
            val wrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            val topBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            topBar.addView(TextView(activity).apply {
                text = "AI Insights (${repo.getActiveModelIdDisplay()})"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(TEXT_PRIMARY))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            val analyzeBtn = makeBtn("Analyze Latest", ACCENT, "#222E40", "#3D4C63")
            topBar.addView(analyzeBtn)
            wrap.addView(topBar)

            val statusTv = statusCard(
                "Sentiment is an AI interpretation, never a trading signal. Cached analyses consume zero quota."
            )
            wrap.addView(statusTv)

            val listContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            wrap.addView(ScrollView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                addView(listContainer)
            })

            fun renderInsights() {
                listContainer.removeAllViews()
                if (cachedAnalyses.isEmpty()) {
                    listContainer.addView(
                        statusCard("No saved analyses yet. Tap \"Analyze Latest\" or \"AI Analyze\" on any news story or calendar event.")
                    )
                    return
                }
                for (a in cachedAnalyses) {
                    val label = when (a.targetType) {
                        "briefing" -> "Daily Briefing · ${a.targetId}"
                        "event" -> "Calendar Event Explanation"
                        "story" -> "News Story Analysis"
                        else -> "Market Intelligence Synthesis"
                    }
                    listContainer.addView(analysisCard(a, label))
                }
            }

            analyzeBtn.setOnClickListener {
                analyzeBtn.isEnabled = false
                analyzeBtn.text = "Analyzing…"
                statusTv.text = "Querying Google Gemini Free Tier (${repo.getActiveModelIdDisplay()}) using cached data…"
                scope.launch {
                    val res = repo.analyzeLatestOverview(currentChartContext())
                    analyzeBtn.isEnabled = true
                    analyzeBtn.text = "Analyze Latest"
                    updateHeaderSubtitle()
                    when (res) {
                        is AiNewsResult.Success -> {
                            cachedAnalyses = repo.getRecentAnalyses()
                            statusTv.text = if (res.fromCache) {
                                "Loaded identical analysis from cache (0 requests used)."
                            } else {
                                "Analysis complete via ${res.data.displayModel()}."
                            }
                            statusTv.setTextColor(Color.parseColor(BULL_GREEN))
                            renderInsights()
                        }
                        is AiNewsResult.Failure -> {
                            statusTv.text = res.message
                            statusTv.setTextColor(Color.parseColor(BEAR_RED))
                        }
                    }
                }
            }

            renderInsights()
            return wrap
        }

        // ---------- TAB 4: AI ASSISTANT ----------
        fun buildAssistantTab(): View {
            val wrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(10))
            }
            val topBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            val newChatBtn = makeBtn("+ New", ACCENT, "#222E40", "#3D4C63").apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(4) }
            }
            val histBtn = makeBtn("History", TEXT_PRIMARY).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(4) }
            }
            val clearBtn = makeBtn("Clear", BEAR_RED).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28))
            }
            val ctxChip = TextView(activity).apply {
                val c = currentChartContext()
                text = if (c != null) "${c.displayName} · ${c.timeframe}" else "No chart ctx"
                textSize = 10f
                setTextColor(Color.parseColor(if (c != null) ACCENT else TEXT_MUTED))
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            topBar.addView(newChatBtn)
            topBar.addView(histBtn)
            topBar.addView(clearBtn)
            topBar.addView(ctxChip)
            wrap.addView(topBar)

            val msgList = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val scroll = ScrollView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                addView(msgList)
            }
            wrap.addView(scroll)

            // Quick suggested prompts
            val suggestRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val ctx = currentChartContext()
            val prompts = listOfNotNull(
                "What are today's most important developments?",
                ctx?.let { "What is driving ${it.displayName} today?" },
                "What upcoming economic events should I watch?",
                "Summarize latest USD developments."
            )
            val inputEt = EditText(activity).apply {
                hint = "Ask about cached news or events…"
                setHintTextColor(Color.parseColor("#6E7B8F"))
                setTextColor(Color.parseColor(TEXT_PRIMARY))
                textSize = 12.5f
                maxLines = 3
                imeOptions = EditorInfo.IME_ACTION_SEND
                background = rounded(BG_SURFACE, 8, STROKE)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = dp(6)
                }
            }
            for (p in prompts) {
                suggestRow.addView(makeBtn(p, TEXT_MUTED, BG_CARD).apply {
                    textSize = 10f
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(26)).apply {
                        rightMargin = dp(4)
                    }
                    setOnClickListener { inputEt.setText(p); inputEt.setSelection(p.length) }
                })
            }
            wrap.addView(HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                setPadding(0, dp(4), 0, dp(6))
                addView(suggestRow)
            })

            val sendRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
            }
            val sendBtn = makeBtn("Send", "#141A24", ACCENT, ACCENT)
            sendRow.addView(inputEt)
            sendRow.addView(sendBtn)
            wrap.addView(sendRow)

            fun renderMessages(banner: String? = null, bannerColor: String = TEXT_MUTED) {
                msgList.removeAllViews()
                if (banner != null) {
                    msgList.addView(statusCard(banner, bannerColor))
                }
                if (activeMessages.isEmpty()) {
                    msgList.addView(statusCard(
                        "Grounded in cached APIHub news & calendar data only (Google Gemini Free Tier). No auto-calls are sent on open. If data is missing, the assistant will tell you."
                    ))
                    return
                }
                for (m in activeMessages) {
                    val isUser = m.role == "user"
                    val bubble = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = rounded(if (isUser) "#25344B" else BG_CARD, 10, if (isUser) "#3A4E6C" else STROKE)
                        setPadding(dp(11), dp(8), dp(11), dp(8))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            bottomMargin = dp(7)
                            if (isUser) leftMargin = dp(28) else rightMargin = dp(18)
                        }
                    }
                    bubble.addView(TextView(activity).apply {
                        text = if (isUser) "You" else "Assistant · ${m.modelId ?: "Free model (unspecified)"}"
                        textSize = 10f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor(if (isUser) ACCENT else TEXT_MUTED))
                    })
                    bubble.addView(TextView(activity).apply {
                        text = m.content
                        textSize = 12.5f
                        setTextColor(Color.parseColor(TEXT_PRIMARY))
                        setPadding(0, dp(3), 0, 0)
                    })
                    if (!isUser) {
                        val foot = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(0, dp(4), 0, 0)
                        }
                        foot.addView(TextView(activity).apply {
                            text = if (m.sourceIds.isNotEmpty()) "Sources: ${m.sourceIds.joinToString(", ")}" else ""
                            textSize = 9.5f
                            setTextColor(Color.parseColor(TEXT_MUTED))
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        foot.addView(makeBtn("Copy", TEXT_MUTED, "#151D2B").apply {
                            textSize = 10f
                            minimumHeight = dp(24)
                            minHeight = dp(24)
                            setOnClickListener { copyText("Assistant Reply", m.content) }
                        })
                        bubble.addView(foot)
                    }
                    msgList.addView(bubble)
                }
                scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
            }

            newChatBtn.setOnClickListener {
                scope.launch {
                    activeConv = repo.createConversation(currentChartContext())
                    conversations = repo.getConversations()
                    activeMessages = emptyList()
                    renderMessages("Started a new conversation.", BULL_GREEN)
                }
            }
            histBtn.setOnClickListener {
                scope.launch {
                    conversations = repo.getConversations()
                    if (conversations.isEmpty()) {
                        Toast.makeText(activity, "No previous conversations yet.", Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    val labels = conversations.map {
                        "${it.title} · ${ForexFactoryParser.formatIstDateTime(it.updatedAtMs)}"
                    }.toTypedArray()
                    AlertDialog.Builder(activity)
                        .setTitle("Conversation History")
                        .setItems(labels) { _, which ->
                            val picked = conversations[which]
                            scope.launch {
                                activeConv = picked
                                activeMessages = repo.getMessages(picked.conversationId)
                                renderMessages()
                            }
                        }
                        .setNegativeButton("Close", null)
                        .show()
                }
            }
            clearBtn.setOnClickListener {
                AlertDialog.Builder(activity)
                    .setTitle("Clear chat history?")
                    .setMessage("Deletes local assistant conversations. Cached news, calendar, bookmarks, and API keys are preserved.")
                    .setPositiveButton("Clear") { _, _ ->
                        scope.launch {
                            repo.clearAllConversations()
                            conversations = emptyList()
                            activeConv = null
                            activeMessages = emptyList()
                            renderMessages("Chat history cleared.", TEXT_MUTED)
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            sendBtn.setOnClickListener {
                val q = inputEt.text.toString().trim()
                if (q.isEmpty()) return@setOnClickListener
                sendBtn.isEnabled = false
                sendBtn.text = "…"
                inputEt.setText("")
                scope.launch {
                    val conv = activeConv ?: repo.createConversation(currentChartContext()).also {
                        activeConv = it
                        conversations = repo.getConversations()
                    }
                    val res = repo.sendAssistantMessage(conv, q, currentChartContext())
                    activeMessages = repo.getMessages(conv.conversationId)
                    sendBtn.isEnabled = true
                    sendBtn.text = "Send"
                    updateHeaderSubtitle()
                    when (res) {
                        is AiNewsResult.Success -> renderMessages()
                        is AiNewsResult.Failure -> renderMessages(res.message, BEAR_RED)
                    }
                }
            }

            renderMessages()
            return wrap
        }

        // ---------- TAB 5: DAILY BRIEFING ----------
        fun buildBriefingTab(): View {
            val wrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            val today = ForexFactoryParser.todayIstDateString()
            val topBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            topBar.addView(TextView(activity).apply {
                text = "Daily Briefing · $today"
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(TEXT_PRIMARY))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            val genBtn = makeBtn(
                if (cachedBriefing != null) "Refresh Briefing" else "Generate Briefing",
                ACCENT, "#222E40", "#3D4C63"
            )
            topBar.addView(genBtn)
            wrap.addView(topBar)

            val statusTv = statusCard("Manual only — never runs automatically in the background or when the date changes.")
            wrap.addView(statusTv)

            val container = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            wrap.addView(ScrollView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                addView(container)
            })

            fun renderBriefing() {
                container.removeAllViews()
                val b = cachedBriefing
                if (b == null) {
                    container.addView(statusCard(
                        "No briefing generated for today yet. First refresh News/Calendar so data is cached, then tap \"Generate Briefing\"."
                    ))
                } else {
                    container.addView(analysisCard(b, "Daily Market Briefing · $today"))
                }
            }

            genBtn.setOnClickListener {
                genBtn.isEnabled = false
                genBtn.text = "Generating…"
                statusTv.text = "Building briefing from cached data via Google Gemini (${repo.getActiveModelIdDisplay()})…"
                scope.launch {
                    val res = repo.generateDailyBriefing(currentChartContext(), forceRefresh = cachedBriefing != null)
                    genBtn.isEnabled = true
                    genBtn.text = "Refresh Briefing"
                    updateHeaderSubtitle()
                    when (res) {
                        is AiNewsResult.Success -> {
                            cachedBriefing = res.data
                            cachedAnalyses = repo.getRecentAnalyses()
                            statusTv.text = if (res.fromCache) "Showing cached today briefing." else "Briefing ready via ${res.data.displayModel()}."
                            statusTv.setTextColor(Color.parseColor(BULL_GREEN))
                            renderBriefing()
                        }
                        is AiNewsResult.Failure -> {
                            statusTv.text = res.message
                            statusTv.setTextColor(Color.parseColor(BEAR_RED))
                        }
                    }
                }
            }

            renderBriefing()
            return wrap
        }

        renderActiveTab = {
            updateTabStyles()
            updateHeaderSubtitle()
            contentHost.removeAllViews()
            val view = when (activeTab) {
                Tab.NEWS -> buildNewsTab()
                Tab.CALENDAR -> buildCalendarTab()
                Tab.INSIGHTS -> buildInsightsTab()
                Tab.ASSISTANT -> buildAssistantTab()
                Tab.BRIEFING -> buildBriefingTab()
            }
            contentHost.addView(
                view,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            )
        }

        for (tab in Tab.values()) {
            val tv = TextView(activity).apply {
                text = tab.label
                textSize = 11.5f
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(6), dp(12), dp(6))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = dp(6)
                }
                setOnClickListener {
                    activeTab = tab
                    renderActiveTab()
                }
            }
            tabButtons[tab] = tv
            tabBar.addView(tv)
        }

        settingsBtn.setOnClickListener {
            AiProviderSettingsDialog.show(activity, repo) {
                updateHeaderSubtitle()
                scope.launch {
                    cachedStories = repo.getCachedNewsStories()
                    cachedCalendar = repo.getCachedTodayCalendar()
                    cachedAnalyses = repo.getRecentAnalyses()
                    cachedBriefing = repo.getCachedTodayBriefing()
                    renderActiveTab()
                }
            }
        }

        dialog.setContentView(root)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.setOnShowListener {
            val sheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            if (sheet != null) {
                sheet.setBackgroundColor(Color.parseColor(BG_SHEET))
                BottomSheetBehavior.from(sheet).apply {
                    state = BottomSheetBehavior.STATE_EXPANDED
                    skipCollapsed = true
                }
            }
        }
        dialog.setOnDismissListener {
            scope.cancel()
            onDismissed?.invoke()
        }

        // Load cached state immediately — ZERO network requests on open.
        updateHeaderSubtitle()
        renderActiveTab()
        scope.launch {
            cachedStories = repo.getCachedNewsStories()
            cachedCalendar = repo.getCachedTodayCalendar()
            cachedAnalyses = repo.getRecentAnalyses()
            cachedBriefing = repo.getCachedTodayBriefing()
            conversations = repo.getConversations()
            activeConv = conversations.firstOrNull()
            activeMessages = activeConv?.let { repo.getMessages(it.conversationId) } ?: emptyList()
            renderActiveTab()
        }

        dialog.show()
        return dialog
    }
}
