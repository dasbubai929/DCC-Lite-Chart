package com.oanda.litechart.ainews

import android.app.Activity
import android.app.Dialog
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
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.oanda.litechart.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/**
 * 4-tab Market AI module powered by RecyclerView + ListAdapter for smooth mobile scrolling.
 *
 * Tabs: News (Investing | Analysis | TV News | Ideas) | Calendar (7-day strip) | Insights | Assistant
 */
object AiNewsDialog {

    private const val BG_SHEET = "#101620"
    private const val BG_SURFACE = "#151C28"
    private const val BG_CARD = "#1A2332"
    private const val BG_SUBCARD = "#121926"
    private const val BG_INPUT = "#0D131D"
    private const val STROKE = "#2B384C"
    private const val DIVIDER = "#222E40"
    private const val ACCENT = "#E6D4AC"
    private const val ACCENT_DARK = "#141A24"
    private const val TEXT_PRIMARY = "#F3F4F6"
    private const val TEXT_SECONDARY = "#CBD5E1"
    private const val TEXT_MUTED = "#8E9BB0"
    private const val RED_HIGH = "#EF4444"
    private const val AMBER_MED = "#F59E0B"
    private const val BLUE_LOW = "#60A5FA"
    private const val NEUTRAL_UNK = "#94A3B8"
    private const val BULL_GREEN = "#34D399"
    private const val BEAR_RED = "#F87171"
    private const val OK_BG = "#112922"
    private const val WARN_BG = "#2A2213"
    private const val ERR_BG = "#2C1619"

    private enum class Tab(val label: String) {
        NEWS("News"),
        CALENDAR("Calendar"),
        INSIGHTS("Insights"),
        ASSISTANT("Assistant")
    }

    private enum class NewsSection(val label: String) {
        INVESTING("Investing"),
        ANALYSIS("Analysis"),
        TV_NEWS("TV News"),
        IDEAS("Ideas")
    }

    private fun impactSymbol(imp: CalendarImpact): String = when (imp) {
        CalendarImpact.HIGH -> "●"
        CalendarImpact.MEDIUM -> "▲"
        CalendarImpact.LOW -> "◆"
        else -> "·"
    }

    private fun impactColor(imp: CalendarImpact): String = when (imp) {
        CalendarImpact.HIGH -> RED_HIGH
        CalendarImpact.MEDIUM -> AMBER_MED
        CalendarImpact.LOW -> BLUE_LOW
        else -> NEUTRAL_UNK
    }

    fun show(
        activity: Activity,
        repo: AiNewsRepository,
        activeSymbolProvider: () -> Pair<String, String>?,
        activeTimeframeProvider: () -> String,
        chartSnapshotProvider: (suspend () -> ChartSnapshot?)? = null,
        onDismissed: (() -> Unit)? = null
    ): BottomSheetDialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        AiImageLoader.init(activity)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val mainHandler = Handler(Looper.getMainLooper())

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

        fun pill(label: String, fgHex: String, bgHex: String, strokeHex: String = fgHex): TextView =
            TextView(activity).apply {
                text = label
                textSize = 9.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(fgHex))
                background = rounded(bgHex, 20, strokeHex)
                setPadding(dp(7), dp(2), dp(7), dp(2))
                maxLines = 1
            }

        fun makeBtn(
            label: String,
            textColor: String = TEXT_PRIMARY,
            bg: String = "#222E40",
            stroke: String = STROKE,
            bold: Boolean = false,
            heightDp: Int = 34
        ): Button = Button(activity).apply {
            text = label
            isAllCaps = false
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            if (bold) setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(textColor))
            background = rippleRounded(bg, 8, stroke)
            minimumHeight = dp(heightDp)
            minHeight = dp(heightDp)
            minimumWidth = 0
            minWidth = 0
            stateListAnimator = null
            setPadding(dp(11), 0, dp(11), 0)
        }

        fun currentChartContext(): ChartContext? {
            if (!repo.autoChartContextEnabled) return null
            val pair = activeSymbolProvider() ?: return null
            return ChartContextResolver.resolve(pair.first, pair.second, activeTimeframeProvider())
        }

        fun currentActiveDccSymbol(): String? = activeSymbolProvider()?.first
        fun currentTvSymbol(): String? = TradingViewSymbolMapper.mapToTradingViewSymbol(currentActiveDccSymbol())

        suspend fun currentChartSnapshot(): ChartSnapshot? {
            if (!repo.autoChartContextEnabled) return null
            return chartSnapshotProvider?.invoke()
        }

        fun openSafeUrl(rawUrl: String?) {
            val safe = MarketTextUtils.sanitizeExternalUrl(rawUrl)
            if (safe == null) {
                Toast.makeText(activity, "No valid external link supplied by source.", Toast.LENGTH_SHORT).show()
                return
            }
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(safe)).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                })
            } catch (_: Exception) {
                Toast.makeText(activity, "No browser available to open link.", Toast.LENGTH_SHORT).show()
            }
        }

        fun formatAiText(raw: String): CharSequence {
            if (raw.isEmpty()) return raw
            val lines = raw.split('\n')
            val out = SpannableStringBuilder()
            val boldRegex = Regex("\\*\\*(.+?)\\*\\*")
            for (i in lines.indices) {
                if (i > 0) out.append('\n')
                var line = lines[i]
                val bulletMatch = Regex("^(\\s*)[*\\-]\\s+").find(line)
                if (bulletMatch != null) {
                    line = bulletMatch.groupValues[1] + "• " + line.substring(bulletMatch.range.last + 1)
                }
                var cursor = 0
                for (m in boldRegex.findAll(line)) {
                    if (m.range.first > cursor) out.append(line.substring(cursor, m.range.first))
                    val start = out.length
                    out.append(m.groupValues[1])
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    cursor = m.range.last + 1
                }
                if (cursor < line.length) out.append(line.substring(cursor))
            }
            return out
        }

        fun formatRelativeAge(tsMs: Long): String? {
            if (tsMs <= 0L) return null
            val diffSec = ((System.currentTimeMillis() - tsMs) / 1000L).coerceAtLeast(0L)
            return when {
                diffSec < 60L -> "just now"
                diffSec < 3600L -> "${diffSec / 60L}m ago"
                diffSec < 86_400L -> "${diffSec / 3600L}h ago"
                else -> "${diffSec / 86_400L}d ago"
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
            val maxH = (activity.resources.displayMetrics.heightPixels * 0.92f).toInt()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, maxH)
        }

        val handleWrap = FrameLayout(activity).apply {
            setBackgroundColor(Color.parseColor(BG_SURFACE))
            setPadding(0, dp(7), 0, dp(2))
        }
        handleWrap.addView(View(activity).apply {
            background = rounded("#36455D", 3)
            layoutParams = FrameLayout.LayoutParams(dp(38), dp(4), Gravity.CENTER)
        })
        root.addView(handleWrap)

        // ---------- Header ----------
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(6), dp(12), dp(8))
            setBackgroundColor(Color.parseColor(BG_SURFACE))
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) }
        }
        titleCol.addView(TextView(activity).apply {
            text = "Market AI"
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(ACCENT))
        })
        val chipStrip = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(4), 0, 0) }
        val invChipTv = pill("Inv 0/80", TEXT_SECONDARY, BG_CARD, STROKE).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(4) }
        }
        val tvChipTv = pill("TV 0/80", TEXT_SECONDARY, BG_CARD, STROKE).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(4) }
        }
        val gmChipTv = pill("Gem 0/40", TEXT_SECONDARY, BG_CARD, STROKE).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(4) }
        }
        val ctxHeaderChip = pill("", ACCENT, "#221F17", "#52462A")
        chipStrip.addView(invChipTv); chipStrip.addView(tvChipTv); chipStrip.addView(gmChipTv); chipStrip.addView(ctxHeaderChip)
        titleCol.addView(HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false; addView(chipStrip) })

        val settingsBtn = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_ai_settings_gear)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = rippleRounded(BG_SUBCARD, 8, STROKE)
            setPadding(dp(7), dp(7), dp(7), dp(7))
            contentDescription = "AI Settings"
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply { rightMargin = dp(6) }
        }
        val closeBtn = makeBtn("Close", TEXT_MUTED, BG_SUBCARD, STROKE, heightDp = 32).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32))
            setOnClickListener { dialog.dismiss() }
        }
        header.addView(titleCol); header.addView(settingsBtn); header.addView(closeBtn)
        root.addView(header)

        // Thin indeterminate top progress bar (smooth refresh without full-sheet jump)
        val topProgressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.INVISIBLE
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor(ACCENT))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(2))
        }

        fun updateHeaderChips() {
            val invKeys = repo.keyStore.getKeyList(ProviderKeyType.APIHUB_INVESTING)
            val tvKeys = repo.keyStore.getKeyList(ProviderKeyType.APIHUB_TRADINGVIEW)
            val inv = repo.quotaManager.getPoolSummary(ApiHubProvider.INVESTING, invKeys)
            val tv = repo.quotaManager.getPoolSummary(ApiHubProvider.TRADINGVIEW, tvKeys)
            val gm = repo.quotaManager.getGeminiState()
            invChipTv.text = "Inv ${inv.totalUsed}/${inv.totalLimit}"
            invChipTv.setTextColor(Color.parseColor(when {
                inv.totalKeys > 0 && inv.eligibleKeys == 0 && inv.any402 -> BEAR_RED
                inv.totalKeys > 0 && inv.eligibleKeys == 0 -> AMBER_MED
                else -> TEXT_SECONDARY
            }))
            tvChipTv.text = "TV ${tv.totalUsed}/${tv.totalLimit}"
            tvChipTv.setTextColor(Color.parseColor(when {
                tv.totalKeys > 0 && tv.eligibleKeys == 0 && tv.any402 -> BEAR_RED
                tv.totalKeys > 0 && tv.eligibleKeys == 0 -> AMBER_MED
                else -> TEXT_SECONDARY
            }))
            gmChipTv.text = when (repo.gatewaySelectionMode) {
                GatewaySelectionMode.AUTO -> "AI Auto"
                GatewaySelectionMode.GEMINI -> if (gm.providerEnforced) "Gem · Auto" else "Gem ${gm.usedCount}/${gm.configuredLimit}"
                GatewaySelectionMode.GPT_OSS_120B -> "GPT-OSS"
                GatewaySelectionMode.QWEN_3_8_27B -> "Qwen 3.8"
            }
            gmChipTv.setTextColor(Color.parseColor(if (repo.gatewaySelectionMode == GatewaySelectionMode.GEMINI && !gm.providerEnforced && gm.usedCount >= gm.configuredLimit) AMBER_MED else TEXT_SECONDARY))
            val ctx = currentChartContext()
            if (ctx != null) { ctxHeaderChip.text = "${ctx.displayName} · ${ctx.timeframe}"; ctxHeaderChip.visibility = View.VISIBLE }
            else ctxHeaderChip.visibility = View.GONE
        }

        // ---------- 4 Top-Level Tabs ----------
        val tabBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setBackgroundColor(Color.parseColor(BG_SURFACE))
        }
        root.addView(HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(Color.parseColor(BG_SURFACE))
            addView(tabBar)
        })
        root.addView(topProgressBar)
        root.addView(View(activity).apply {
            setBackgroundColor(Color.parseColor(DIVIDER))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        })

        val tabButtons = LinkedHashMap<Tab, TextView>()
        val contentHost = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(contentHost)

        // Restore last viewed tab/section/date cleanly
        val today = MarketTextUtils.todayIstDateString()
        var activeTab = try { Tab.valueOf(repo.lastActiveTabName) } catch (_: Exception) { Tab.NEWS }
        var activeNewsSection = try { NewsSection.valueOf(repo.lastNewsSectionName) } catch (_: Exception) { NewsSection.INVESTING }
        var calDateStr = repo.lastCalDateStr ?: today

        var initialLoadDone = false
        var newsSearchQuery = ""
        var newsCurrencyFilter = "ALL"
        var newsBookmarksOnly = false
        var cachedInvNews: List<NewsStory> = emptyList()
        var cachedInvAnalysis: List<NewsStory> = emptyList()
        var cachedTvNews: List<NewsStory> = emptyList()
        var cachedTvIdeas: List<TradingViewIdea> = emptyList()
        var cachedCalendar: List<CalendarEvent> = emptyList()
        var highImpactDates: Set<String> = emptySet()
        var cachedAnalyses: List<AiAnalysis> = emptyList()
        var lastInvNewsMs = 0L
        var lastInvAnalysisMs = 0L
        var lastTvNewsMs = 0L
        var lastTvIdeasMs = 0L
        var lastCalFetchMs = 0L
        var invNewsNextPage: Int? = 2
        var invAnalysisNextPage: Int? = 2
        var tvNewsNextPage: Int? = null
        var tvIdeasNextPage: Int? = null
        var isLoadingMoreFeed = false
        lateinit var openKeysSettings: () -> Unit
        var calSearchQuery = ""
        var calCurrencyFilter = "ALL"
        val calEnabledImpacts = mutableSetOf(CalendarImpact.HIGH, CalendarImpact.MEDIUM, CalendarImpact.LOW)
        val calExpandedIds = mutableSetOf<String>()
        var conversations: List<AiChatConversation> = emptyList()
        var activeConv: AiChatConversation? = null
        var activeMessages: List<AiChatMessage> = emptyList()
        var activeChatScroll: NestedScrollView? = null
        var assistantInFlight = false
        var assistantJob: Job? = null
        var inFlightConvId: String? = null
        var pendingAssistantQuestion: String? = null
        var assistantDraft: String = ""
        var activeAssistantInputEt: EditText? = null
        var activeAssistantSyncSend: (() -> Unit)? = null
        var activeAssistantRender: ((String?, String, String, String) -> Unit)? = null
        var insightsInFlight = false
        var insightsJob: Job? = null
        var activeInsightsBtn: Button? = null
        var activeInsightsStatusTv: TextView? = null
        var activeInsightsRender: (() -> Unit)? = null
        val inFlightDetailIds = mutableSetOf<String>()
        val inFlightStoryAiKeys = mutableSetOf<String>()
        val failedAutoFetchWeeks = mutableSetOf<String>()
        val failedTvAutoKeys = mutableSetOf<String>()
        var newsSearchRunnable: Runnable? = null
        var calSearchRunnable: Runnable? = null
        var activeNewsRender: ((String?, String, String, String) -> Unit)? = null
        var activeLoadingCount = 0
        fun setBusy(busy: Boolean) {
            activeLoadingCount = (activeLoadingCount + if (busy) 1 else -1).coerceAtLeast(0)
            topProgressBar.visibility = if (activeLoadingCount > 0) View.VISIBLE else View.INVISIBLE
        }

        val majorCurrencies = listOf("USD", "EUR", "GBP", "JPY", "AUD", "CAD", "CHF", "NZD")
        fun orderedCurrencyChips(available: List<String>, activeFilter: String): List<String> {
            val availSorted = available.distinct().sortedWith(
                compareBy<String>(
                    { c -> val idx = majorCurrencies.indexOf(c.uppercase(Locale.US)); if (idx >= 0) idx else Int.MAX_VALUE },
                    { it }
                )
            )
            return (listOf("ALL") + listOfNotNull(activeFilter.takeIf { it != "ALL" }) + availSorted)
                .distinct().take(12)
        }

        val childDialogs = ArrayList<Dialog>()
        fun showSafeAlert(builder: AlertDialog.Builder): AlertDialog? {
            if (activity.isFinishing || activity.isDestroyed || !dialog.isShowing) return null
            val d = builder.create()
            childDialogs.add(d)
            d.setOnDismissListener { childDialogs.remove(d) }
            d.show()
            return d
        }

        fun hideKeyboard() {
            try {
                val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                val token = dialog.currentFocus?.windowToken ?: dialog.window?.decorView?.windowToken
                if (token != null) imm?.hideSoftInputFromWindow(token, 0)
            } catch (_: Exception) {}
        }

        fun statusBanner(text: String, textColor: String = TEXT_MUTED, bg: String = BG_SUBCARD, stroke: String = STROKE): TextView =
            TextView(activity).apply {
                this.text = text; textSize = 11.2f
                setTextColor(Color.parseColor(textColor))
                background = rounded(bg, 9, stroke)
                setPadding(dp(11), dp(7), dp(11), dp(7))
                setLineSpacing(dp(1).toFloat(), 1f)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(7) }
            }

        fun buildSearchBox(hintText: String, initial: String, isCalendar: Boolean, onChanged: (String) -> Unit): LinearLayout {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                background = rounded(BG_INPUT, 9, STROKE); setPadding(dp(11), 0, dp(6), 0)
                layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f)
            }
            val et = EditText(activity).apply {
                hint = hintText; setHintTextColor(Color.parseColor("#5C6A80"))
                setTextColor(Color.parseColor(TEXT_PRIMARY)); textSize = 12f; isSingleLine = true; background = null
                setText(initial)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            }
            val clearTv = TextView(activity).apply {
                text = "✕"; textSize = 12f; setTextColor(Color.parseColor(TEXT_MUTED)); gravity = Gravity.CENTER
                visibility = if (initial.isNotEmpty()) View.VISIBLE else View.GONE
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
                setOnClickListener { et.setText("") }
            }
            et.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    val v = s?.toString().orEmpty()
                    clearTv.visibility = if (v.isNotEmpty()) View.VISIBLE else View.GONE
                    val r = Runnable { onChanged(v) }
                    if (isCalendar) {
                        calSearchRunnable?.let { mainHandler.removeCallbacks(it) }
                        calSearchRunnable = r
                    } else {
                        newsSearchRunnable?.let { mainHandler.removeCallbacks(it) }
                        newsSearchRunnable = r
                    }
                    mainHandler.postDelayed(r, 180L)
                }
                override fun afterTextChanged(s: Editable?) {}
            })
            row.addView(et); row.addView(clearTv)
            return row
        }

        fun showStoryDetailDialog(story: NewsStory) {
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor(BG_SHEET))
                setPadding(dp(16), dp(12), dp(16), dp(10))
            }
            val metaParts = buildList {
                story.currency?.let { add(it) }; story.source?.let { add(it) }
                story.author?.takeIf { it != story.source }?.let { add("By $it") }
                story.publishedAtMs?.let { add(MarketTextUtils.formatIstDateTime(it)) }
                story.commentCount?.let { add("$it comments") }
            }
            if (metaParts.isNotEmpty()) {
                box.addView(TextView(activity).apply {
                    text = metaParts.joinToString(" · "); textSize = 10.5f; setTextColor(Color.parseColor(TEXT_MUTED))
                    setPadding(0, 0, 0, dp(8))
                })
            }
            box.addView(TextView(activity).apply {
                text = AiContextBuilder.fullStoryText(story).ifBlank { "No additional article text returned." }
                textSize = 12.5f; setTextColor(Color.parseColor(TEXT_PRIMARY))
                setLineSpacing(dp(2).toFloat(), 1f); setTextIsSelectable(true)
            })
            val sv = ScrollView(activity).apply { setBackgroundColor(Color.parseColor(BG_SHEET)); addView(box) }
            val builder = AlertDialog.Builder(activity).setTitle(story.headline).setView(sv).setPositiveButton("Close", null)
            if (story.articleUrl != null) builder.setNeutralButton("Open Source ↗") { _, _ -> openSafeUrl(story.articleUrl) }
            showSafeAlert(builder)
        }

        fun showIdeaDetailDialog(idea: TradingViewIdea) {
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor(BG_SHEET))
                setPadding(dp(16), dp(12), dp(16), dp(10))
            }
            val meta = buildList {
                add(idea.tvSymbol); idea.timeframe?.let { add(it) }
                idea.direction?.let { add(it.uppercase(Locale.US)) }
                idea.author?.let { add("by $it") }
                idea.createdAtMs?.let { add(MarketTextUtils.formatIstDateTime(it)) }
            }.joinToString(" · ")
            box.addView(TextView(activity).apply {
                text = meta; textSize = 10.5f; setTextColor(Color.parseColor(TEXT_MUTED)); setPadding(0, 0, 0, dp(8))
            })
            if (!idea.imageUrl.isNullOrBlank()) {
                val img = ImageView(activity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER; background = rounded(BG_SUBCARD, 8, STROKE)
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(190)).apply { bottomMargin = dp(8) }
                    setOnClickListener { FullscreenImageViewer.show(activity, scope, idea.title, idea.imageUrl) }
                }
                box.addView(img)
                AiImageLoader.load(scope, img, idea.imageUrl)
            }
            box.addView(TextView(activity).apply {
                text = (idea.fullText ?: idea.description).orEmpty().ifBlank { "No text description provided." }
                textSize = 12.5f; setTextColor(Color.parseColor(TEXT_PRIMARY))
                setLineSpacing(dp(2).toFloat(), 1f); setTextIsSelectable(true)
            })
            val sv = ScrollView(activity).apply { setBackgroundColor(Color.parseColor(BG_SHEET)); addView(box) }
            val builder = AlertDialog.Builder(activity).setTitle(idea.title).setView(sv).setPositiveButton("Close", null)
            if (idea.url != null) builder.setNeutralButton("TradingView ↗") { _, _ -> openSafeUrl(idea.url) }
            showSafeAlert(builder)
        }

        fun openSourceById(sourceId: String) {
            scope.launch {
                val story = repo.getStoryById(sourceId)
                if (story != null) { showStoryDetailDialog(story); return@launch }
                val ev = repo.getCachedCalendarEventsForIds(setOf(sourceId)).firstOrNull()
                if (ev != null) {
                    showSafeAlert(
                        AlertDialog.Builder(activity)
                            .setTitle(ev.title)
                            .setMessage("${ev.currency} · ${ev.impact.displayLabel} · ${ev.date} ${ev.timeLabel}\nActual: ${ev.displayActual()}\nForecast: ${ev.displayForecast()}\nPrevious: ${ev.displayPrevious()}")
                            .setPositiveButton("Close", null)
                    )
                } else {
                    Toast.makeText(activity, "Source '$sourceId' is no longer in local cache.", Toast.LENGTH_SHORT).show()
                }
            }
        }

        fun analysisCard(a: AiAnalysis, headerTitle: String? = null, onDelete: (() -> Unit)? = null): View {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL; background = rounded(BG_CARD, 12, STROKE)
                setPadding(dp(13), dp(11), dp(13), dp(11))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) }
            }
            if (!headerTitle.isNullOrBlank()) {
                card.addView(TextView(activity).apply {
                    text = headerTitle; textSize = 12.5f; setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(ACCENT)); setPadding(0, 0, 0, dp(6))
                })
            }
            val metaRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, 0, dp(7)) }
            val sentColor = when (a.sentiment) {
                NewsSentiment.BULLISH -> BULL_GREEN; NewsSentiment.BEARISH -> BEAR_RED
                NewsSentiment.MIXED -> AMBER_MED; NewsSentiment.UNCLEAR -> NEUTRAL_UNK; NewsSentiment.NEUTRAL -> TEXT_MUTED
            }
            val sentBg = when (a.sentiment) {
                NewsSentiment.BULLISH -> OK_BG; NewsSentiment.BEARISH -> ERR_BG; NewsSentiment.MIXED -> WARN_BG; else -> BG_SUBCARD
            }
            metaRow.addView(pill("Sentiment: ${a.sentiment.label}", sentColor, sentBg, sentColor).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) }
            })
            metaRow.addView(TextView(activity).apply { text = a.evidenceLabel; textSize = 10.5f; setTextColor(Color.parseColor(TEXT_MUTED)) })
            card.addView(metaRow)
            card.addView(TextView(activity).apply {
                text = formatAiText(a.summary); textSize = 12.5f; setTextColor(Color.parseColor(TEXT_PRIMARY))
                setLineSpacing(dp(2).toFloat(), 1f); setTextIsSelectable(true)
            })
            if (!a.detailedSummary.isNullOrBlank() && a.detailedSummary != a.summary) {
                card.addView(TextView(activity).apply {
                    text = formatAiText(a.detailedSummary); textSize = 12f; setTextColor(Color.parseColor(TEXT_SECONDARY))
                    setLineSpacing(dp(2).toFloat(), 1f); setPadding(0, dp(7), 0, 0); setTextIsSelectable(true)
                })
            }
            fun addSection(label: String, items: List<String>, color: String = TEXT_SECONDARY) {
                if (items.isEmpty()) return
                card.addView(TextView(activity).apply { text = label; textSize = 11f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor(ACCENT)); setPadding(0, dp(8), 0, dp(2)) })
                card.addView(TextView(activity).apply { text = items.joinToString("\n") { "• $it" }; textSize = 11.5f; setTextColor(Color.parseColor(color)); setLineSpacing(dp(1).toFloat(), 1f) })
            }
            addSection("Key facts", a.facts)
            if (a.relevantInstruments.isNotEmpty()) addSection("Relevant instruments", listOf(a.relevantInstruments.joinToString(", ")))
            addSection("Possible market implications", a.marketImplications)
            addSection("Conflicting information", a.conflicts, AMBER_MED)
            addSection("Uncertainties / missing info", a.uncertainties, TEXT_MUTED)
            if (a.sourceIds.isNotEmpty()) {
                val srcRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(7), 0, 0) }
                for (id in a.sourceIds.take(6)) {
                    srcRow.addView(pill(id, BLUE_LOW, BG_SUBCARD, "#2B405E").apply {
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(4) }
                        setOnClickListener { openSourceById(id) }
                    })
                }
                card.addView(HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false; addView(srcRow) })
            }
            card.addView(View(activity).apply {
                setBackgroundColor(Color.parseColor(DIVIDER))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply { topMargin = dp(8); bottomMargin = dp(6) }
            })
            if (!a.fallbackNotice.isNullOrBlank()) {
                card.addView(TextView(activity).apply {
                    text = a.fallbackNotice
                    textSize = 10f
                    setTextColor(Color.parseColor(AMBER_MED))
                    background = rounded(WARN_BG, 7, "#59451F")
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) }
                })
            }
            val footRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            footRow.addView(TextView(activity).apply {
                text = "${a.displayModelLabel()} · ${MarketTextUtils.formatIstDateTime(a.createdAtMs)}"; textSize = 10f
                setTextColor(Color.parseColor("#7D8A9E")); layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) }
            })
            if (onDelete != null) {
                footRow.addView(makeBtn("Delete", BEAR_RED, "#241920", "#4A2A31", heightDp = 28).apply {
                    textSize = 10.5f; layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(5) }
                    setOnClickListener { onDelete() }
                })
            }
            footRow.addView(makeBtn("Copy", TEXT_SECONDARY, BG_SUBCARD, STROKE, heightDp = 28).apply {
                textSize = 10.5f; setOnClickListener { copyText("AI Analysis", a.summary) }
            })
            card.addView(footRow)
            return card
        }

        fun showAnalysisDialog(title: String, a: AiAnalysis) {
            val sv = ScrollView(activity).apply {
                setBackgroundColor(Color.parseColor(BG_SHEET)); setPadding(dp(12), dp(10), dp(12), dp(6))
                addView(analysisCard(a))
            }
            showSafeAlert(AlertDialog.Builder(activity).setTitle(title).setView(sv).setPositiveButton("Close", null))
        }

        fun showEventDetailHistoryDialog(event: CalendarEvent) {
            val indId = InvestingParser.extractNumericEventId(event.indicatorId)
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor(BG_SHEET))
                setPadding(dp(14), dp(10), dp(14), dp(10))
            }
            val statusTv = statusBanner("Loading event details & history…")
            box.addView(statusTv)
            val detailCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val histCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            box.addView(detailCol)
            box.addView(TextView(activity).apply {
                text = "Release History"; textSize = 11.5f; setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(ACCENT)); setPadding(0, dp(10), 0, dp(5))
            })
            box.addView(histCol)
            val loadMoreBtn = makeBtn("Load More History", ACCENT, "#1F2A3C", "#3D4C63", heightDp = 34).apply {
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(34)).apply { topMargin = dp(6) }
            }
            box.addView(loadMoreBtn)
            var currentHistory: CalendarEventHistoryPage? = null

            fun renderDetail(d: CalendarEventDetail?) {
                detailCol.removeAllViews()
                if (d == null) return
                val meta = listOfNotNull(d.currency, d.category, d.cycle?.let { "Cycle: $it" }, d.source?.let { "Source: $it" }).joinToString(" · ")
                if (meta.isNotEmpty()) detailCol.addView(TextView(activity).apply { text = meta; textSize = 10.5f; setTextColor(Color.parseColor(TEXT_MUTED)); setPadding(0, 0, 0, dp(5)) })
                if (!d.description.isNullOrBlank()) detailCol.addView(TextView(activity).apply { text = d.description; textSize = 12f; setTextColor(Color.parseColor(TEXT_SECONDARY)); setLineSpacing(dp(2).toFloat(), 1f); setTextIsSelectable(true) })
                (d.sourceUrl ?: d.url)?.let { link ->
                    detailCol.addView(makeBtn("Open Source ↗", BLUE_LOW, BG_SUBCARD, "#2B405E", heightDp = 30).apply {
                        textSize = 10.5f; layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply { topMargin = dp(6) }
                        setOnClickListener { openSafeUrl(link) }
                    })
                }
            }
            fun renderHistory(page: CalendarEventHistoryPage?) {
                histCol.removeAllViews()
                if (page == null || page.occurrences.isEmpty()) {
                    histCol.addView(TextView(activity).apply { text = "No historical releases loaded yet."; textSize = 11f; setTextColor(Color.parseColor(TEXT_MUTED)) })
                    loadMoreBtn.visibility = View.GONE; return
                }
                for (o in page.occurrences) {
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL; background = rounded(BG_CARD, 8, DIVIDER)
                        setPadding(dp(9), dp(7), dp(9), dp(7))
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) }
                    }
                    val dt = if (o.epochMs != null) MarketTextUtils.formatIstDateTime(o.epochMs) else o.timeIso.orEmpty()
                    row.addView(TextView(activity).apply { text = listOfNotNull(dt.takeIf { it.isNotBlank() }, o.referencePeriod).joinToString(" · "); textSize = 10f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor(TEXT_SECONDARY)) })
                    row.addView(TextView(activity).apply {
                        text = listOfNotNull("A: ${o.actual ?: "Pending"}", "F: ${o.forecast ?: "—"}", "P: ${o.previous ?: "—"}", o.revisedPrevious?.let { "Rev: $it" }).joinToString("  |  ")
                        textSize = 11f; setTextColor(Color.parseColor(TEXT_PRIMARY)); setPadding(0, dp(2), 0, 0)
                    })
                    histCol.addView(row)
                }
                loadMoreBtn.visibility = if (!page.nextCursor.isNullOrBlank()) View.VISIBLE else View.GONE
            }
            loadMoreBtn.setOnClickListener {
                val cur = currentHistory?.nextCursor ?: return@setOnClickListener
                if (indId == null) return@setOnClickListener
                loadMoreBtn.isEnabled = false; loadMoreBtn.text = "Loading…"
                scope.launch {
                    val res = repo.fetchEventHistory(indId, cursor = cur, force = true)
                    loadMoreBtn.isEnabled = true; loadMoreBtn.text = "Load More History"; updateHeaderChips()
                    when (res) {
                        is AiNewsResult.Success -> { currentHistory = res.data; renderHistory(res.data) }
                        is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                    }
                }
            }
            showSafeAlert(AlertDialog.Builder(activity).setTitle(event.title).setView(ScrollView(activity).apply { setBackgroundColor(Color.parseColor(BG_SHEET)); addView(box) }).setPositiveButton("Close", null)) ?: return
            if (indId == null) { statusTv.text = "Investing.com indicator ID unavailable for this event."; return }
            scope.launch {
                val cachedD = repo.getCachedEventDetail(indId)
                val cachedH = repo.getCachedEventHistory(indId)
                if (cachedD != null) renderDetail(cachedD)
                if (cachedH != null) { currentHistory = cachedH; renderHistory(cachedH) }
                val dRes = if (cachedD == null) repo.fetchEventDetail(indId) else AiNewsResult.Success(cachedD, fromCache = true)
                val hRes = if (cachedH == null) repo.fetchEventHistory(indId) else AiNewsResult.Success(cachedH, fromCache = true)
                updateHeaderChips()
                if (dRes is AiNewsResult.Success) renderDetail(dRes.data)
                if (hRes is AiNewsResult.Success) { currentHistory = hRes.data; renderHistory(hRes.data) }
                val err = (dRes as? AiNewsResult.Failure)?.message ?: (hRes as? AiNewsResult.Failure)?.message
                if (err != null) { statusTv.text = err; statusTv.setTextColor(Color.parseColor(BEAR_RED)); statusTv.background = rounded(ERR_BG, 9, "#5E2A30") }
                else { statusTv.text = "Loaded from Investing.com."; statusTv.setTextColor(Color.parseColor(BULL_GREEN)); statusTv.background = rounded(OK_BG, 9, "#1D4A3C") }
            }
        }

        lateinit var renderActiveTab: () -> Unit

        fun updateTabStyles() {
            for ((tab, tv) in tabButtons) {
                val selected = tab == activeTab
                tv.setTextColor(Color.parseColor(if (selected) ACCENT_DARK else TEXT_MUTED))
                tv.background = rounded(if (selected) ACCENT else BG_CARD, 20, if (selected) ACCENT else STROKE)
                tv.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            }
        }

        // ---------- TAB 1: NEWS (RecyclerView + ListAdapter + Load More + Save on TV News) ----------
        fun buildNewsTab(): View {
            val wrap = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(6)) }
            val segRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL; background = rounded(BG_SUBCARD, 10, STROKE); setPadding(dp(3), dp(3), dp(3), dp(3))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(36)).apply { bottomMargin = dp(8) }
            }
            val segBtns = LinkedHashMap<NewsSection, TextView>()
            fun updateSegStyles() {
                for ((sec, tv) in segBtns) {
                    val sel = sec == activeNewsSection
                    tv.background = if (sel) rounded(ACCENT, 8) else null
                    tv.setTextColor(Color.parseColor(if (sel) ACCENT_DARK else TEXT_MUTED))
                    tv.setTypeface(null, if (sel) Typeface.BOLD else Typeface.NORMAL)
                }
            }
            lateinit var renderNewsSection: (String?, String, String, String) -> Unit
            lateinit var syncFilterChips: () -> Unit
            var maybeAutoFetchTv: () -> Unit = {}

            for (sec in NewsSection.values()) {
                val tv = TextView(activity).apply {
                    text = sec.label; textSize = 10.5f; gravity = Gravity.CENTER; maxLines = 1
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                    setOnClickListener {
                        if (activeNewsSection == sec) return@setOnClickListener
                        activeNewsSection = sec; repo.lastNewsSectionName = sec.name
                        updateSegStyles(); syncFilterChips()
                        renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                        maybeAutoFetchTv()
                    }
                }
                segBtns[sec] = tv; segRow.addView(tv)
            }
            updateSegStyles(); wrap.addView(segRow)

            val topControls = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(7) }
            }
            val searchBox = buildSearchBox("Search headlines, symbols, author…", newsSearchQuery, isCalendar = false) { q ->
                newsSearchQuery = q; renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE)
            }
            (searchBox.layoutParams as LinearLayout.LayoutParams).rightMargin = dp(6)
            val refreshBtn = makeBtn("Refresh", ACCENT_DARK, ACCENT, ACCENT, bold = true, heightDp = 38)
            topControls.addView(searchBox); topControls.addView(refreshBtn); wrap.addView(topControls)

            val filterRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 0, 0, dp(7)) }
            val filterScroll = HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false; addView(filterRow) }
            val bmBtn = makeBtn(
                if (newsBookmarksOnly) "★ Saved" else "☆ Saved",
                if (newsBookmarksOnly) ACCENT_DARK else TEXT_SECONDARY,
                if (newsBookmarksOnly) ACCENT else BG_CARD,
                if (newsBookmarksOnly) ACCENT else STROKE, bold = newsBookmarksOnly, heightDp = 30
            ).apply {
                textSize = 10.5f; layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply { rightMargin = dp(6) }
            }
            filterRow.addView(bmBtn)
            val newsCcyButtons = LinkedHashMap<String, Button>()
            fun styleFilterBtn(btn: Button, selected: Boolean) {
                btn.setTextColor(Color.parseColor(if (selected) ACCENT_DARK else TEXT_MUTED))
                btn.background = rippleRounded(if (selected) ACCENT else BG_CARD, 8, if (selected) ACCENT else STROKE)
                btn.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            }
            syncFilterChips = {
                val showCcy = activeNewsSection != NewsSection.IDEAS
                filterScroll.visibility = if (showCcy) View.VISIBLE else View.GONE
                if (showCcy) {
                    bmBtn.text = if (newsBookmarksOnly) "★ Saved" else "☆ Saved"
                    styleFilterBtn(bmBtn, newsBookmarksOnly)
                    val hideCcyPills = activeNewsSection == NewsSection.TV_NEWS
                    val desired = if (hideCcyPills) emptyList() else {
                        val srcList = if (activeNewsSection == NewsSection.ANALYSIS) cachedInvAnalysis else cachedInvNews
                        val avail = srcList.mapNotNull { it.currency }.distinct().sorted()
                        if (newsCurrencyFilter != "ALL" && avail.isNotEmpty() && avail.none { it.equals(newsCurrencyFilter, ignoreCase = true) }) newsCurrencyFilter = "ALL"
                        orderedCurrencyChips(avail, newsCurrencyFilter)
                    }
                    if (newsCcyButtons.keys.toList() != desired) {
                        newsCcyButtons.values.forEach { filterRow.removeView(it) }; newsCcyButtons.clear()
                        for (ccy in desired) {
                            val b = makeBtn(ccy, TEXT_MUTED, BG_CARD, STROKE, heightDp = 30).apply {
                                textSize = 10.5f; layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply { rightMargin = dp(4) }
                                setOnClickListener { newsCurrencyFilter = ccy; syncFilterChips(); renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE) }
                            }
                            newsCcyButtons[ccy] = b; filterRow.addView(b)
                        }
                    }
                    for ((ccy, b) in newsCcyButtons) styleFilterBtn(b, newsCurrencyFilter.equals(ccy, ignoreCase = true))
                }
            }
            syncFilterChips(); wrap.addView(filterScroll)

            val statusTv = statusBanner("Loading local cache…")
            wrap.addView(statusTv)
            val ctaBtn = makeBtn("Configure Keys", ACCENT_DARK, ACCENT, ACCENT, bold = true, heightDp = 36).apply {
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply { bottomMargin = dp(7) }
                setOnClickListener { openKeysSettings() }
            }
            wrap.addView(ctaBtn)

            val rv = RecyclerView(activity).apply {
                layoutManager = LinearLayoutManager(activity)
                itemAnimator = null
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            wrap.addView(rv)

            fun loadMoreCurrentFeed() {
                if (isLoadingMoreFeed) return
                val sec = activeNewsSection
                isLoadingMoreFeed = true; setBusy(true)
                renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                scope.launch {
                    val err = when (sec) {
                        NewsSection.INVESTING -> {
                            val p = invNewsNextPage ?: return@launch
                            when (val r = repo.refreshInvestingNews(force = true, page = p)) {
                                is AiNewsResult.Success -> { cachedInvNews = r.data.items; invNewsNextPage = r.data.nextPage; null }
                                is AiNewsResult.Failure -> r.message
                            }
                        }
                        NewsSection.ANALYSIS -> {
                            val p = invAnalysisNextPage ?: return@launch
                            when (val r = repo.refreshInvestingAnalysis(force = true, page = p)) {
                                is AiNewsResult.Success -> { cachedInvAnalysis = r.data.items; invAnalysisNextPage = r.data.nextPage; null }
                                is AiNewsResult.Failure -> r.message
                            }
                        }
                        NewsSection.TV_NEWS -> {
                            val p = tvNewsNextPage ?: return@launch
                            when (val r = repo.loadOrFetchTradingViewNews(currentActiveDccSymbol(), force = true, page = p)) {
                                is AiNewsResult.Success -> { cachedTvNews = r.data.items; tvNewsNextPage = r.data.nextPage; null }
                                is AiNewsResult.Failure -> r.message
                            }
                        }
                        NewsSection.IDEAS -> {
                            val p = tvIdeasNextPage ?: return@launch
                            when (val r = repo.loadOrFetchTradingViewIdeas(currentActiveDccSymbol(), force = true, page = p)) {
                                is AiNewsResult.Success -> { cachedTvIdeas = r.data.items; tvIdeasNextPage = r.data.nextPage; null }
                                is AiNewsResult.Failure -> r.message
                            }
                        }
                    }
                    isLoadingMoreFeed = false; setBusy(false); updateHeaderChips()
                    if (err != null) renderNewsSection(err, BEAR_RED, ERR_BG, "#5E2A30")
                    else renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                }
            }

            val storyAdapter = StoryListAdapter(
                activity = activity, scope = scope,
                onBookmark = { s ->
                    scope.launch {
                        repo.toggleBookmark(s.storyId, !s.isBookmarked)
                        cachedInvNews = repo.getCachedInvestingNews()
                        cachedInvAnalysis = repo.getCachedInvestingAnalysis()
                        currentTvSymbol()?.let { cachedTvNews = repo.getCachedTradingViewNews(it) }
                        renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                    }
                },
                onFullText = { s ->
                    if (MarketTextUtils.hasStoryDetail(s) || InvestingParser.extractRemoteId(s.storyId) == null) {
                        showStoryDetailDialog(s)
                    } else if (inFlightDetailIds.add(s.storyId)) {
                        setBusy(true); renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                        scope.launch {
                            val res = try { repo.fetchStoryDetail(s) } finally { inFlightDetailIds.remove(s.storyId); setBusy(false) }
                            updateHeaderChips()
                            when (res) {
                                is AiNewsResult.Success -> {
                                    cachedInvNews = repo.getCachedInvestingNews()
                                    cachedInvAnalysis = repo.getCachedInvestingAnalysis()
                                    activeNewsRender?.invoke(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                                    showStoryDetailDialog(res.data)
                                }
                                is AiNewsResult.Failure -> {
                                    activeNewsRender?.invoke(res.message, BEAR_RED, ERR_BG, "#5E2A30")
                                    Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    }
                },
                onSummary = { s ->
                    val sumKey = "sum:${s.storyId}"
                    if (inFlightStoryAiKeys.add(sumKey)) {
                        setBusy(true); renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                        scope.launch {
                            // Single Summary button runs full detailed structured analysis (detailed = true).
                            val res = try { repo.analyzeStory(s, currentChartContext()) } finally { inFlightStoryAiKeys.remove(sumKey); setBusy(false) }
                            updateHeaderChips(); activeNewsRender?.invoke(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                            when (res) {
                                is AiNewsResult.Success -> { cachedAnalyses = repo.getRecentAnalyses(); showAnalysisDialog(s.headline, res.data) }
                                is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                },
                onOpenUrl = { openSafeUrl(it) },
                onZoomImage = { title, url -> FullscreenImageViewer.show(activity, scope, title, url) },
                onLoadMore = { loadMoreCurrentFeed() }
            )

            val ideaAdapter = IdeaListAdapter(
                activity = activity, scope = scope,
                onFullIdea = { idea ->
                    val detKey = "idea:${idea.ideaId}"
                    if (!idea.fullText.isNullOrBlank()) showIdeaDetailDialog(idea)
                    else if (inFlightDetailIds.add(detKey)) {
                        setBusy(true); renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                        scope.launch {
                            val res = try { repo.fetchTradingViewIdeaDetail(idea) } finally { inFlightDetailIds.remove(detKey); setBusy(false) }
                            updateHeaderChips()
                            when (res) {
                                is AiNewsResult.Success -> {
                                    currentTvSymbol()?.let { cachedTvIdeas = repo.getCachedTradingViewIdeas(it) }
                                    activeNewsRender?.invoke(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                                    showIdeaDetailDialog(res.data)
                                }
                                is AiNewsResult.Failure -> {
                                    activeNewsRender?.invoke(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                                    Toast.makeText(activity, res.message, Toast.LENGTH_SHORT).show()
                                    showIdeaDetailDialog(idea)
                                }
                            }
                        }
                    }
                },
                onOpenUrl = { openSafeUrl(it) },
                onZoomImage = { title, url -> FullscreenImageViewer.show(activity, scope, title, url) },
                onLoadMore = { loadMoreCurrentFeed() }
            )

            fun setStatus(msg: String, fg: String, bg: String, stroke: String) {
                statusTv.text = msg; statusTv.setTextColor(Color.parseColor(fg)); statusTv.background = rounded(bg, 9, stroke)
            }

            renderNewsSection = { customStatus, fg, bg, stroke ->
                val q = newsSearchQuery.trim().lowercase(Locale.US)
                ctaBtn.visibility = View.GONE
                when (activeNewsSection) {
                    NewsSection.INVESTING, NewsSection.ANALYSIS -> {
                        if (rv.adapter !== storyAdapter) rv.adapter = storyAdapter
                        val isAn = activeNewsSection == NewsSection.ANALYSIS
                        val src = if (isAn) cachedInvAnalysis else cachedInvNews
                        val lastMs = if (isAn) lastInvAnalysisMs else lastInvNewsMs
                        val nextP = if (isAn) invAnalysisNextPage else invNewsNextPage
                        val filtered = src.filter { s ->
                            (!newsBookmarksOnly || s.isBookmarked) &&
                                MarketTextUtils.storyMatchesCurrency(s, newsCurrencyFilter) &&
                                (q.isEmpty() || s.headline.lowercase(Locale.US).contains(q) || s.summary.orEmpty().lowercase(Locale.US).contains(q) || s.source.orEmpty().lowercase(Locale.US).contains(q) || s.author.orEmpty().lowercase(Locale.US).contains(q))
                        }
                        val hasKey = repo.keyStore.hasKey(ProviderKeyType.APIHUB_INVESTING)
                        when {
                            customStatus != null -> setStatus(customStatus, fg, bg, stroke)
                            !initialLoadDone -> setStatus("Loading cached ${if (isAn) "analysis" else "news"}…", TEXT_MUTED, BG_SUBCARD, STROKE)
                            !hasKey && src.isEmpty() -> { setStatus("Investing.com key not configured.", AMBER_MED, WARN_BG, "#59451F"); ctaBtn.visibility = View.VISIBLE }
                            src.isEmpty() -> setStatus("No cached Investing.com ${if (isAn) "analysis" else "news"} yet. Tap Refresh.", TEXT_MUTED, BG_SUBCARD, STROKE)
                            else -> setStatus("Showing ${filtered.size} of ${src.size} items${formatRelativeAge(lastMs)?.let { " · Updated $it" }.orEmpty()}", TEXT_MUTED, BG_SUBCARD, STROKE)
                        }
                        val rows = ArrayList<StoryFeedRow>(filtered.size + 1)
                        for (s in filtered) rows.add(StoryFeedRow.Story(s, isTv = false, inFlightDetailIds.contains(s.storyId), inFlightStoryAiKeys.contains("sum:${s.storyId}")))
                        if (hasKey && nextP != null && src.isNotEmpty() && q.isEmpty()) rows.add(StoryFeedRow.LoadMore("Load More", isLoadingMoreFeed))
                        storyAdapter.submitList(rows)
                    }

                    NewsSection.TV_NEWS -> {
                        if (rv.adapter !== storyAdapter) rv.adapter = storyAdapter
                        val tvSym = currentTvSymbol()
                        val hasKey = repo.keyStore.hasKey(ProviderKeyType.APIHUB_TRADINGVIEW)
                        val filtered = cachedTvNews.filter { s ->
                            (!newsBookmarksOnly || s.isBookmarked) &&
                                (q.isEmpty() || s.headline.lowercase(Locale.US).contains(q) || s.source.orEmpty().lowercase(Locale.US).contains(q))
                        }
                        when {
                            customStatus != null -> setStatus(customStatus, fg, bg, stroke)
                            tvSym == null -> setStatus("Unsupported symbol for TradingView (${currentActiveDccSymbol() ?: "none"}).", AMBER_MED, WARN_BG, "#59451F")
                            !hasKey && cachedTvNews.isEmpty() -> { setStatus("TradingView key not configured.", AMBER_MED, WARN_BG, "#59451F"); ctaBtn.visibility = View.VISIBLE }
                            cachedTvNews.isEmpty() -> setStatus("$tvSym · No cached news yet.", TEXT_MUTED, BG_SUBCARD, STROKE)
                            else -> setStatus("$tvSym · ${filtered.size} news items${formatRelativeAge(lastTvNewsMs)?.let { " · Updated $it" }.orEmpty()}", TEXT_MUTED, BG_SUBCARD, STROKE)
                        }
                        val rows = ArrayList<StoryFeedRow>(filtered.size + 1)
                        for (s in filtered) rows.add(StoryFeedRow.Story(s, isTv = true, false, inFlightStoryAiKeys.contains("sum:${s.storyId}")))
                        if (hasKey && tvSym != null && tvNewsNextPage != null && cachedTvNews.isNotEmpty() && q.isEmpty()) rows.add(StoryFeedRow.LoadMore("Load More News", isLoadingMoreFeed))
                        storyAdapter.submitList(rows)
                    }

                    NewsSection.IDEAS -> {
                        if (rv.adapter !== ideaAdapter) rv.adapter = ideaAdapter
                        val tvSym = currentTvSymbol()
                        val hasKey = repo.keyStore.hasKey(ProviderKeyType.APIHUB_TRADINGVIEW)
                        val filtered = cachedTvIdeas.filter { idea ->
                            q.isEmpty() || idea.title.lowercase(Locale.US).contains(q) || idea.description.orEmpty().lowercase(Locale.US).contains(q) || idea.author.orEmpty().lowercase(Locale.US).contains(q)
                        }
                        when {
                            customStatus != null -> setStatus(customStatus, fg, bg, stroke)
                            tvSym == null -> setStatus("Unsupported symbol for TradingView (${currentActiveDccSymbol() ?: "none"}).", AMBER_MED, WARN_BG, "#59451F")
                            !hasKey && cachedTvIdeas.isEmpty() -> { setStatus("TradingView key not configured.", AMBER_MED, WARN_BG, "#59451F"); ctaBtn.visibility = View.VISIBLE }
                            cachedTvIdeas.isEmpty() -> setStatus("$tvSym · No cached ideas yet.", TEXT_MUTED, BG_SUBCARD, STROKE)
                            else -> setStatus("$tvSym · ${filtered.size} ideas${formatRelativeAge(lastTvIdeasMs)?.let { " · Updated $it" }.orEmpty()}", TEXT_MUTED, BG_SUBCARD, STROKE)
                        }
                        val rows = ArrayList<IdeaFeedRow>(filtered.size + 1)
                        for (idea in filtered) rows.add(IdeaFeedRow.Idea(idea, inFlightDetailIds.contains("idea:${idea.ideaId}")))
                        if (hasKey && tvSym != null && tvIdeasNextPage != null && cachedTvIdeas.isNotEmpty() && q.isEmpty()) rows.add(IdeaFeedRow.LoadMore("Load More Ideas", isLoadingMoreFeed))
                        ideaAdapter.submitList(rows)
                    }
                }
            }

            maybeAutoFetchTv = {
                val sec = activeNewsSection
                val dccSym = currentActiveDccSymbol()
                val tvSym = currentTvSymbol()
                val hasKey = repo.keyStore.hasKey(ProviderKeyType.APIHUB_TRADINGVIEW)
                if (hasKey && tvSym != null && (sec == NewsSection.TV_NEWS || sec == NewsSection.IDEAS)) {
                    val failKey = "${sec.name}:$tvSym"
                    if (!failedTvAutoKeys.contains(failKey)) {
                        scope.launch {
                            if (sec == NewsSection.TV_NEWS) {
                                val last = repo.getLastTvNewsFetchMs(tvSym); val cached = repo.getCachedTradingViewNews(tvSym)
                                cachedTvNews = cached; lastTvNewsMs = last
                                if (cached.isNotEmpty() && (System.currentTimeMillis() - last) < 30L * 60_000L) {
                                    if (activeNewsSection == sec) renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE); return@launch
                                }
                                setBusy(true)
                                val res = repo.loadOrFetchTradingViewNews(dccSym, force = false, page = 1)
                                setBusy(false); updateHeaderChips()
                                if (activeNewsSection != sec) return@launch
                                when (res) {
                                    is AiNewsResult.Success -> { cachedTvNews = res.data.items; tvNewsNextPage = res.data.nextPage; lastTvNewsMs = repo.getLastTvNewsFetchMs(tvSym); renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE) }
                                    is AiNewsResult.Failure -> { failedTvAutoKeys.add(failKey); renderNewsSection(res.message, BEAR_RED, ERR_BG, "#5E2A30") }
                                }
                            } else {
                                val last = repo.getLastTvIdeasFetchMs(tvSym); val cached = repo.getCachedTradingViewIdeas(tvSym)
                                cachedTvIdeas = cached; lastTvIdeasMs = last
                                if (cached.isNotEmpty() && (System.currentTimeMillis() - last) < 60L * 60_000L) {
                                    if (activeNewsSection == sec) renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE); return@launch
                                }
                                setBusy(true)
                                val res = repo.loadOrFetchTradingViewIdeas(dccSym, force = false, page = 1)
                                setBusy(false); updateHeaderChips()
                                if (activeNewsSection != sec) return@launch
                                when (res) {
                                    is AiNewsResult.Success -> { cachedTvIdeas = res.data.items; tvIdeasNextPage = res.data.nextPage; lastTvIdeasMs = repo.getLastTvIdeasFetchMs(tvSym); renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE) }
                                    is AiNewsResult.Failure -> { failedTvAutoKeys.add(failKey); renderNewsSection(res.message, BEAR_RED, ERR_BG, "#5E2A30") }
                                }
                            }
                        }
                    }
                }
            }

            bmBtn.setOnClickListener { newsBookmarksOnly = !newsBookmarksOnly; syncFilterChips(); renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE) }
            refreshBtn.setOnClickListener {
                val sec = activeNewsSection
                refreshBtn.isEnabled = false; setBusy(true)
                scope.launch {
                    val err = when (sec) {
                        NewsSection.INVESTING -> when (val r = repo.refreshInvestingNews(force = true, page = 1)) {
                            is AiNewsResult.Success -> { cachedInvNews = r.data.items; invNewsNextPage = r.data.nextPage; lastInvNewsMs = repo.getLastInvestingNewsFetchMs(); null }
                            is AiNewsResult.Failure -> r.message
                        }
                        NewsSection.ANALYSIS -> when (val r = repo.refreshInvestingAnalysis(force = true, page = 1)) {
                            is AiNewsResult.Success -> { cachedInvAnalysis = r.data.items; invAnalysisNextPage = r.data.nextPage; lastInvAnalysisMs = repo.getLastInvestingAnalysisFetchMs(); null }
                            is AiNewsResult.Failure -> r.message
                        }
                        NewsSection.TV_NEWS -> {
                            val tvSym = currentTvSymbol(); if (tvSym != null) failedTvAutoKeys.remove("TV_NEWS:$tvSym")
                            when (val r = repo.loadOrFetchTradingViewNews(currentActiveDccSymbol(), force = true, page = 1)) {
                                is AiNewsResult.Success -> { cachedTvNews = r.data.items; tvNewsNextPage = r.data.nextPage; if (tvSym != null) lastTvNewsMs = repo.getLastTvNewsFetchMs(tvSym); null }
                                is AiNewsResult.Failure -> r.message
                            }
                        }
                        NewsSection.IDEAS -> {
                            val tvSym = currentTvSymbol(); if (tvSym != null) failedTvAutoKeys.remove("IDEAS:$tvSym")
                            when (val r = repo.loadOrFetchTradingViewIdeas(currentActiveDccSymbol(), force = true, page = 1)) {
                                is AiNewsResult.Success -> { cachedTvIdeas = r.data.items; tvIdeasNextPage = r.data.nextPage; if (tvSym != null) lastTvIdeasMs = repo.getLastTvIdeasFetchMs(tvSym); null }
                                is AiNewsResult.Failure -> r.message
                            }
                        }
                    }
                    refreshBtn.isEnabled = true; setBusy(false); updateHeaderChips(); syncFilterChips()
                    if (err == null) renderNewsSection("Updated from ${if (sec == NewsSection.TV_NEWS || sec == NewsSection.IDEAS) "TradingView" else "Investing.com"}.", BULL_GREEN, OK_BG, "#1D4A3C")
                    else renderNewsSection(err, BEAR_RED, ERR_BG, "#5E2A30")
                }
            }
            activeNewsRender = renderNewsSection
            renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE)
            if (activeNewsSection == NewsSection.TV_NEWS || activeNewsSection == NewsSection.IDEAS) maybeAutoFetchTv()
            return wrap
        }

        // ---------- TAB 2: CALENDAR (RecyclerView + 7-day strip w/ High-impact red dot + NEXT badge) ----------
        fun buildCalendarTab(): View {
            val wrap = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(6)) }
            lateinit var renderCalendar: (String?, String, String, String) -> Unit
            lateinit var syncCalCcyChips: () -> Unit
            lateinit var navigateToDate: (String) -> Unit
            var calAutoFetchWeekKey: String? = null

            val topRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) }
            }
            val jumpTodayBtn = makeBtn("↩ Today", ACCENT, "#221F17", "#52462A", bold = true, heightDp = 30).apply {
                textSize = 10f; layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply { rightMargin = dp(6) }
            }
            val dateLabelTv = TextView(activity).apply {
                textSize = 11f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor(TEXT_PRIMARY))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val refreshBtn = makeBtn("Refresh", ACCENT_DARK, ACCENT, ACCENT, bold = true, heightDp = 32)
            val weekStripRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
            }
            val dayFmt = DateTimeFormatter.ofPattern("EEE, dd MMM", Locale.US)
            val shortDayFmt = DateTimeFormatter.ofPattern("EEE", Locale.US)

            fun syncDateHeader() {
                val selectedLd = try { LocalDate.parse(calDateStr) } catch (_: Exception) { LocalDate.parse(today) }
                val isToday = calDateStr == today
                dateLabelTv.text = "${selectedLd.format(dayFmt)}${if (isToday) " (Today)" else ""}\nAsia/Kolkata (IST)"
                jumpTodayBtn.visibility = if (isToday) View.GONE else View.VISIBLE

                weekStripRow.removeAllViews()
                val (weekStartStr, _) = MarketTextUtils.weekRangeIst(calDateStr)
                val monday = try { LocalDate.parse(weekStartStr) } catch (_: Exception) { selectedLd }
                for (offset in 0L..6L) {
                    val d = monday.plusDays(offset); val dStr = d.toString()
                    val isSel = dStr == calDateStr; val isDtoday = dStr == today
                    val hasHigh = highImpactDates.contains(dStr)
                    val cell = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                        background = rippleRounded(if (isSel) ACCENT else BG_CARD, 9, when { isSel -> ACCENT; isDtoday -> "#8C7644"; else -> STROKE })
                        setPadding(dp(2), dp(5), dp(2), dp(4))
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { if (offset < 6L) rightMargin = dp(4) }
                        setOnClickListener { navigateToDate(dStr) }
                    }
                    cell.addView(TextView(activity).apply {
                        text = d.format(shortDayFmt); textSize = 9.5f
                        setTypeface(null, if (isSel || isDtoday) Typeface.BOLD else Typeface.NORMAL)
                        setTextColor(Color.parseColor(when { isSel -> ACCENT_DARK; isDtoday -> ACCENT; else -> TEXT_MUTED })); gravity = Gravity.CENTER
                    })
                    cell.addView(TextView(activity).apply {
                        text = d.dayOfMonth.toString() + if (isDtoday && !isSel) " •" else ""
                        textSize = 11.5f; setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor(when { isSel -> ACCENT_DARK; isDtoday -> ACCENT; else -> TEXT_PRIMARY })); gravity = Gravity.CENTER
                    })
                    // Subtle red dot indicator on days containing High-impact releases
                    cell.addView(View(activity).apply {
                        background = rounded(if (isSel) "#991B1B" else RED_HIGH, 4)
                        visibility = if (hasHigh) View.VISIBLE else View.INVISIBLE
                        layoutParams = LinearLayout.LayoutParams(dp(4), dp(4)).apply { topMargin = dp(2) }
                    })
                    weekStripRow.addView(cell)
                }
            }

            navigateToDate = { targetDate ->
                calDateStr = targetDate; repo.lastCalDateStr = targetDate; syncDateHeader()
                scope.launch {
                    val (weekStart, weekEnd) = MarketTextUtils.weekRangeIst(targetDate)
                    highImpactDates = repo.getHighImpactDatesForWeek(weekStart, weekEnd)
                    val events = repo.getCachedCalendarForDate(targetDate)
                    val fetchMs = repo.getCachedCalendarFetchMs(targetDate)
                    if (calDateStr != targetDate) return@launch
                    cachedCalendar = events; lastCalFetchMs = fetchMs
                    syncDateHeader(); syncCalCcyChips()
                    val hasKey = repo.keyStore.hasKey(ProviderKeyType.APIHUB_INVESTING)
                    if (fetchMs == 0L && hasKey && calAutoFetchWeekKey != weekStart && !failedAutoFetchWeeks.contains(weekStart)) {
                        calAutoFetchWeekKey = weekStart; setBusy(true)
                        val res = repo.refreshCalendarForDate(targetDate, force = false)
                        setBusy(false); if (calAutoFetchWeekKey == weekStart) calAutoFetchWeekKey = null
                        updateHeaderChips(); if (calDateStr != targetDate) return@launch
                        when (res) {
                            is AiNewsResult.Success -> {
                                failedAutoFetchWeeks.remove(weekStart)
                                cachedCalendar = res.data; lastCalFetchMs = repo.getCachedCalendarFetchMs(targetDate)
                                highImpactDates = repo.getHighImpactDatesForWeek(weekStart, weekEnd)
                                syncDateHeader(); syncCalCcyChips()
                                renderCalendar(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                            }
                            is AiNewsResult.Failure -> { failedAutoFetchWeeks.add(weekStart); renderCalendar(res.message, BEAR_RED, ERR_BG, "#5E2A30") }
                        }
                    } else renderCalendar(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                }
            }

            topRow.addView(makeBtn("◀", TEXT_PRIMARY, BG_CARD, STROKE, heightDp = 32).apply {
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply { rightMargin = dp(6) }
                setOnClickListener { navigateToDate((try { LocalDate.parse(calDateStr) } catch (_: Exception) { LocalDate.parse(today) }).minusDays(7).toString()) }
            })
            topRow.addView(dateLabelTv)
            jumpTodayBtn.setOnClickListener { navigateToDate(today) }; topRow.addView(jumpTodayBtn)
            topRow.addView(makeBtn("▶", TEXT_PRIMARY, BG_CARD, STROKE, heightDp = 32).apply {
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply { rightMargin = dp(6) }
                setOnClickListener { navigateToDate((try { LocalDate.parse(calDateStr) } catch (_: Exception) { LocalDate.parse(today) }).plusDays(7).toString()) }
            })
            topRow.addView(refreshBtn)
            wrap.addView(topRow); wrap.addView(weekStripRow); syncDateHeader()

            wrap.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(7) }
                addView(buildSearchBox("Search event name, country, currency…", calSearchQuery, isCalendar = true) { q ->
                    calSearchQuery = q; renderCalendar(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                })
            })

            val impactRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val impactBtns = LinkedHashMap<CalendarImpact, Button>()
            fun syncCalImpactChips() {
                for ((imp, b) in impactBtns) {
                    val enabled = calEnabledImpacts.contains(imp); val col = impactColor(imp)
                    b.setTextColor(Color.parseColor(if (enabled) ACCENT_DARK else TEXT_MUTED))
                    b.background = rippleRounded(if (enabled) col else BG_CARD, 8, col)
                    b.setTypeface(null, if (enabled) Typeface.BOLD else Typeface.NORMAL)
                }
            }
            for (imp in listOf(CalendarImpact.HIGH, CalendarImpact.MEDIUM, CalendarImpact.LOW)) {
                val b = makeBtn("${impactSymbol(imp)} ${imp.displayLabel}", TEXT_MUTED, BG_CARD, impactColor(imp), heightDp = 29).apply {
                    textSize = 10f; layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(29)).apply { rightMargin = dp(5) }
                    setOnClickListener { if (calEnabledImpacts.contains(imp)) calEnabledImpacts.remove(imp) else calEnabledImpacts.add(imp); syncCalImpactChips(); renderCalendar(null, TEXT_MUTED, BG_SUBCARD, STROKE) }
                }
                impactBtns[imp] = b; impactRow.addView(b)
            }
            syncCalImpactChips(); wrap.addView(HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false; setPadding(0, 0, 0, dp(6)); addView(impactRow) })

            val ccyRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val calCcyBtns = LinkedHashMap<String, Button>()
            syncCalCcyChips = {
                val avail = cachedCalendar.map { it.currency }.distinct().sorted()
                if (calCurrencyFilter != "ALL" && avail.isNotEmpty() && avail.none { it.equals(calCurrencyFilter, ignoreCase = true) }) calCurrencyFilter = "ALL"
                val desired = orderedCurrencyChips(avail, calCurrencyFilter)
                if (calCcyBtns.keys.toList() != desired) {
                    calCcyBtns.values.forEach { ccyRow.removeView(it) }; calCcyBtns.clear()
                    for (ccy in desired) {
                        val b = makeBtn(ccy, TEXT_MUTED, BG_CARD, STROKE, heightDp = 27).apply {
                            textSize = 10f; layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(27)).apply { rightMargin = dp(4) }
                            setOnClickListener { calCurrencyFilter = ccy; syncCalCcyChips(); renderCalendar(null, TEXT_MUTED, BG_SUBCARD, STROKE) }
                        }
                        calCcyBtns[ccy] = b; ccyRow.addView(b)
                    }
                }
                for ((ccy, b) in calCcyBtns) {
                    val sel = calCurrencyFilter.equals(ccy, ignoreCase = true)
                    b.setTextColor(Color.parseColor(if (sel) ACCENT_DARK else TEXT_MUTED))
                    b.background = rippleRounded(if (sel) ACCENT else BG_CARD, 8, if (sel) ACCENT else STROKE)
                    b.setTypeface(null, if (sel) Typeface.BOLD else Typeface.NORMAL)
                }
            }
            syncCalCcyChips(); wrap.addView(HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false; setPadding(0, 0, 0, dp(7)); addView(ccyRow) })

            val statusTv = statusBanner("Loading cached calendar…"); wrap.addView(statusTv)
            val ctaBtn = makeBtn("Configure Keys", ACCENT_DARK, ACCENT, ACCENT, bold = true, heightDp = 36).apply {
                visibility = View.GONE; layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply { bottomMargin = dp(7) }
                setOnClickListener { openKeysSettings() }
            }
            wrap.addView(ctaBtn)

            val calAdapter = CalendarListAdapter(
                activity = activity,
                onToggleExpand = { id -> if (!calExpandedIds.add(id)) calExpandedIds.remove(id); renderCalendar(null, TEXT_MUTED, BG_SUBCARD, STROKE) },
                onDetailsHistory = { showEventDetailHistoryDialog(it) },
                onExplain = { e ->
                    setBusy(true)
                    scope.launch {
                        val res = repo.explainEvent(e, currentChartContext())
                        setBusy(false); updateHeaderChips()
                        when (res) {
                            is AiNewsResult.Success -> { cachedAnalyses = repo.getRecentAnalyses(); showAnalysisDialog(e.title, res.data) }
                            is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            )
            wrap.addView(RecyclerView(activity).apply {
                layoutManager = LinearLayoutManager(activity); itemAnimator = null; adapter = calAdapter
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            })

            renderCalendar = { customStatus, fg, bg, stroke ->
                syncCalImpactChips(); ctaBtn.visibility = View.GONE
                val q = calSearchQuery.trim().lowercase(Locale.US)
                val filtered = cachedCalendar.filter { e ->
                    (calEnabledImpacts.contains(e.impact) || (e.impact == CalendarImpact.UNKNOWN && calEnabledImpacts.size == 3)) &&
                        (calCurrencyFilter == "ALL" || e.currency.equals(calCurrencyFilter, ignoreCase = true)) &&
                        (q.isEmpty() || e.title.lowercase(Locale.US).contains(q) || e.currency.lowercase(Locale.US).contains(q) || e.country.orEmpty().lowercase(Locale.US).contains(q))
                }
                val hasKey = repo.keyStore.hasKey(ProviderKeyType.APIHUB_INVESTING)
                when {
                    customStatus != null -> { statusTv.text = customStatus; statusTv.setTextColor(Color.parseColor(fg)); statusTv.background = rounded(bg, 9, stroke) }
                    !initialLoadDone -> statusTv.text = "Loading cached events…"
                    !hasKey && cachedCalendar.isEmpty() -> { statusTv.text = "Investing.com key not configured."; statusTv.setTextColor(Color.parseColor(AMBER_MED)); statusTv.background = rounded(WARN_BG, 9, "#59451F"); ctaBtn.visibility = View.VISIBLE }
                    cachedCalendar.isEmpty() -> { statusTv.text = "No cached events for $calDateStr."; statusTv.setTextColor(Color.parseColor(TEXT_MUTED)); statusTv.background = rounded(BG_SUBCARD, 9, STROKE) }
                    else -> { statusTv.text = "Showing ${filtered.size} of ${cachedCalendar.size} events${formatRelativeAge(lastCalFetchMs)?.let { " · Updated $it" }.orEmpty()}"; statusTv.setTextColor(Color.parseColor(TEXT_MUTED)); statusTv.background = rounded(BG_SUBCARD, 9, STROKE) }
                }
                val nowMs = System.currentTimeMillis()
                val nextUpcomingId = filtered.firstOrNull { !it.isAllDay && it.actual.isNullOrBlank() && (it.epochMs ?: 0L) >= nowMs }?.eventId
                calAdapter.submitList(filtered.map { CalendarFeedRow(it, calExpandedIds.contains(it.eventId), it.eventId == nextUpcomingId) })
            }

            refreshBtn.setOnClickListener {
                val reqDate = calDateStr; val (ws, we) = MarketTextUtils.weekRangeIst(reqDate)
                refreshBtn.isEnabled = false; setBusy(true)
                scope.launch {
                    val res = repo.refreshCalendarForDate(reqDate, force = true)
                    refreshBtn.isEnabled = true; setBusy(false); updateHeaderChips()
                    if (calDateStr != reqDate) return@launch
                    when (res) {
                        is AiNewsResult.Success -> {
                            failedAutoFetchWeeks.remove(ws); cachedCalendar = res.data; lastCalFetchMs = repo.getCachedCalendarFetchMs(reqDate)
                            highImpactDates = repo.getHighImpactDatesForWeek(ws, we); syncDateHeader(); syncCalCcyChips()
                            renderCalendar("Week updated · ${res.data.size} events.", BULL_GREEN, OK_BG, "#1D4A3C")
                        }
                        is AiNewsResult.Failure -> renderCalendar(res.message, BEAR_RED, ERR_BG, "#5E2A30")
                    }
                }
            }
            renderCalendar(null, TEXT_MUTED, BG_SUBCARD, STROKE)
            return wrap
        }

        // ---------- TAB 3: INSIGHTS ----------
        fun buildInsightsTab(): View {
            val wrap = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(10)) }
            val topBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
            }
            topBar.addView(TextView(activity).apply { text = "AI Insights"; textSize = 13f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor(TEXT_PRIMARY)); layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f) })
            topBar.addView(pill("Snap: ${ChartSnapshotConfig.displayLabel(repo.chartSnapshotTimeframe)}", ACCENT, "#221F17", "#52462A").apply { layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) } })
            val clearBtn = makeBtn("Clear", BEAR_RED, "#241920", "#4A2A31", heightDp = 34).apply { textSize = 10.5f; layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)).apply { rightMargin = dp(6) } }
            val analyzeBtn = makeBtn(if (insightsInFlight) "Analyzing…" else "Analyze Chart", ACCENT_DARK, ACCENT, ACCENT, bold = true, heightDp = 34).apply {
                isEnabled = !insightsInFlight
            }
            topBar.addView(clearBtn); topBar.addView(analyzeBtn); wrap.addView(topBar)

            val statusTv = statusBanner(
                if (insightsInFlight) "Analyzing chart via ${repo.getActiveGatewayShortLabel()}…" else ""
            ).apply { visibility = if (insightsInFlight) View.VISIBLE else View.GONE }
            wrap.addView(statusTv)
            activeInsightsBtn = analyzeBtn
            activeInsightsStatusTv = statusTv
            val listContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            wrap.addView(NestedScrollView(activity).apply { isNestedScrollingEnabled = true; layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f); addView(listContainer) })

            fun renderInsights() {
                clearBtn.visibility = if (cachedAnalyses.isNotEmpty()) View.VISIBLE else View.GONE
                listContainer.removeAllViews()
                if (!initialLoadDone) { listContainer.addView(statusBanner("Loading saved analyses…")); return }
                if (cachedAnalyses.isEmpty()) { listContainer.addView(statusBanner("No saved analyses yet.")); return }
                for (a in cachedAnalyses) {
                    val label = when { a.targetType == "event" -> "Calendar Event Explanation"; a.targetType == "story" -> "News Summary"; else -> "Active Chart Insight" }
                    listContainer.addView(analysisCard(a, label, onDelete = {
                        showSafeAlert(AlertDialog.Builder(activity).setTitle("Delete this insight?").setPositiveButton("Delete") { _, _ ->
                            scope.launch { repo.deleteAnalysis(a.analysisId); cachedAnalyses = cachedAnalyses.filterNot { it.analysisId == a.analysisId }; renderInsights() }
                        }.setNegativeButton("Cancel", null))
                    }))
                }
            }
            activeInsightsRender = ::renderInsights
            clearBtn.setOnClickListener {
                showSafeAlert(AlertDialog.Builder(activity).setTitle("Clear saved insights?").setPositiveButton("Clear") { _, _ ->
                    insightsJob?.cancel(); insightsInFlight = false
                    activeInsightsBtn?.apply { isEnabled = true; text = "Analyze Chart" }
                    activeInsightsStatusTv?.visibility = View.GONE
                    scope.launch { repo.clearAllAnalyses(); cachedAnalyses = emptyList(); activeInsightsRender?.invoke() }
                }.setNegativeButton("Cancel", null))
            }
            analyzeBtn.setOnClickListener {
                if (insightsInFlight) return@setOnClickListener
                insightsInFlight = true; analyzeBtn.isEnabled = false; analyzeBtn.text = "Analyzing…"; setBusy(true)
                statusTv.visibility = View.VISIBLE; statusTv.text = "Analyzing chart via ${repo.getActiveGatewayShortLabel()}…"
                insightsJob = scope.launch {
                    val res = try { repo.analyzeLatestOverview(currentChartContext(), currentChartSnapshot()) } finally {
                        insightsJob = null; insightsInFlight = false; setBusy(false)
                        activeInsightsBtn?.apply { isEnabled = true; text = "Analyze Chart" }
                    }
                    updateHeaderChips()
                    val stView = activeInsightsStatusTv
                    when (res) {
                        is AiNewsResult.Success -> {
                            cachedAnalyses = repo.getRecentAnalyses()
                            stView?.apply {
                                visibility = View.VISIBLE
                                text = when {
                                    res.fromCache -> "Loaded from cache (${res.data.displayModelLabel()})."
                                    !res.data.fallbackNotice.isNullOrBlank() -> res.data.fallbackNotice
                                    else -> "Insight complete via ${res.data.displayModelLabel()}."
                                }
                                setTextColor(Color.parseColor(BULL_GREEN)); background = rounded(OK_BG, 9, "#1D4A3C")
                            }
                            if (activeTab == Tab.INSIGHTS) activeInsightsRender?.invoke()
                        }
                        is AiNewsResult.Failure -> {
                            stView?.apply {
                                visibility = View.VISIBLE
                                text = res.message; setTextColor(Color.parseColor(BEAR_RED)); background = rounded(ERR_BG, 9, "#5E2A30")
                            }
                        }
                    }
                }
            }
            renderInsights(); return wrap
        }

        // ---------- TAB 4: ASSISTANT (Clickable source ID pills + Scroll-to-latest; NO quick-prompt chips) ----------
        fun buildAssistantTab(): View {
            val wrap = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(10)) }
            val topBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
            }
            val newChatBtn = makeBtn("+ New", ACCENT, "#1F2A3C", "#3D4C63", heightDp = 30).apply { textSize = 10.5f; layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply { rightMargin = dp(5) } }
            val histBtn = makeBtn("History", TEXT_PRIMARY, BG_CARD, STROKE, heightDp = 30).apply { textSize = 10.5f; layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply { rightMargin = dp(5) } }
            val clearBtn = makeBtn("Clear", BEAR_RED, "#241920", "#4A2A31", heightDp = 30).apply { textSize = 10.5f; layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)) }
            topBar.addView(newChatBtn); topBar.addView(histBtn); topBar.addView(clearBtn)
            topBar.addView(TextView(activity).apply {
                text = "Snap: ${ChartSnapshotConfig.displayLabel(repo.chartSnapshotTimeframe)} · ${repo.getActiveGatewayShortLabel()}"
                textSize = 10f; setTextColor(Color.parseColor(TEXT_MUTED)); gravity = Gravity.END; maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(6) }
            })
            wrap.addView(topBar)

            val chatFrame = FrameLayout(activity).apply { layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f) }
            val msgList = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val scroll = NestedScrollView(activity).apply {
                isNestedScrollingEnabled = true
                layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
                addView(msgList)
            }
            val scrollLatestBtn = makeBtn("↓ Latest", ACCENT_DARK, ACCENT, ACCENT, bold = true, heightDp = 28).apply {
                textSize = 10f; visibility = View.GONE
                layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, dp(28), Gravity.BOTTOM or Gravity.END).apply { rightMargin = dp(8); bottomMargin = dp(8) }
                setOnClickListener { scroll.fullScroll(View.FOCUS_DOWN) }
            }
            scroll.setOnScrollChangeListener(NestedScrollView.OnScrollChangeListener { v, _, scrollY, _, _ ->
                val child = v.getChildAt(0)
                val atBottom = child == null || (child.height - (scrollY + v.height)) < dp(80)
                scrollLatestBtn.visibility = if (atBottom || activeMessages.isEmpty()) View.GONE else View.VISIBLE
            })
            chatFrame.addView(scroll); chatFrame.addView(scrollLatestBtn)
            activeChatScroll = scroll; wrap.addView(chatFrame)

            val inputEt = EditText(activity).apply {
                hint = "Ask about your chart, indicators, or news…"; setHintTextColor(Color.parseColor("#5C6A80"))
                setTextColor(Color.parseColor(TEXT_PRIMARY)); textSize = 12.5f
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                setHorizontallyScrolling(false); maxLines = 3; imeOptions = EditorInfo.IME_ACTION_SEND
                background = rounded(BG_INPUT, 10, STROKE); setPadding(dp(12), dp(9), dp(12), dp(9))
                if (assistantDraft.isNotEmpty()) { setText(assistantDraft); setSelection(assistantDraft.length) }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) }
            }
            activeAssistantInputEt = inputEt
            val sendBtn = makeBtn("Send", ACCENT_DARK, ACCENT, ACCENT, bold = true, heightDp = 40)
            wrap.addView(LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM; setPadding(0, dp(8), 0, 0); addView(inputEt); addView(sendBtn) })

            fun renderMessages(banner: String? = null, fg: String = TEXT_MUTED, bg: String = BG_SUBCARD, stroke: String = STROKE) {
                newChatBtn.visibility = if (activeMessages.isNotEmpty() && !assistantInFlight) View.VISIBLE else View.GONE
                msgList.removeAllViews()
                if (banner != null) msgList.addView(statusBanner(banner, fg, bg, stroke))
                val showPending = assistantInFlight && pendingAssistantQuestion != null && (inFlightConvId == null || activeConv?.conversationId == inFlightConvId)
                if (activeMessages.isEmpty() && !showPending) {
                    if (!repo.hasAnyAiKey()) {
                        msgList.addView(statusBanner("No AI API key configured. Add a Gemini or Groq key in AI Settings.", AMBER_MED, WARN_BG, "#59451F"))
                        msgList.addView(makeBtn("Configure Keys", ACCENT_DARK, ACCENT, ACCENT, bold = true, heightDp = 36).apply { setOnClickListener { openKeysSettings() } })
                    } else {
                        msgList.addView(statusBanner("Grounded in your active chart snapshot plus cached Investing.com & TradingView news and calendar events."))
                    }
                    scrollLatestBtn.visibility = View.GONE; return
                }
                for (m in activeMessages) {
                    val isUser = m.role == "user"
                    val bubble = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = rounded(if (isUser) "#22324A" else BG_CARD, 12, if (isUser) "#3A5070" else STROKE)
                        setPadding(dp(12), dp(9), dp(12), dp(9))
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(8); if (isUser) leftMargin = dp(32) else rightMargin = dp(18)
                        }
                    }
                    bubble.addView(TextView(activity).apply {
                        text = if (isUser) "You" else AiGatewayModels.displayNameFor(m.modelId)
                        textSize = 10f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor(if (isUser) ACCENT else TEXT_MUTED))
                    })
                    if (!isUser && !m.fallbackNotice.isNullOrBlank()) {
                        bubble.addView(TextView(activity).apply {
                            text = m.fallbackNotice
                            textSize = 9.5f
                            setTextColor(Color.parseColor(AMBER_MED))
                            background = rounded(WARN_BG, 6, "#59451F")
                            setPadding(dp(7), dp(3), dp(7), dp(3))
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { topMargin = dp(4); bottomMargin = dp(2) }
                        })
                    }
                    bubble.addView(TextView(activity).apply { text = if (isUser) m.content else formatAiText(m.content); textSize = 12.5f; setTextColor(Color.parseColor(TEXT_PRIMARY)); setLineSpacing(dp(2).toFloat(), 1f); setPadding(0, dp(3), 0, 0); setTextIsSelectable(true) })
                    if (!isUser) {
                        val foot = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, 0) }
                        if (m.sourceIds.isNotEmpty()) {
                            val srcStrip = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                            for (sid in m.sourceIds.take(5)) {
                                srcStrip.addView(pill(sid, BLUE_LOW, BG_SUBCARD, "#2B405E").apply {
                                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(4) }
                                    setOnClickListener { openSourceById(sid) }
                                })
                            }
                            foot.addView(HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false; layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) }; addView(srcStrip) })
                        } else {
                            foot.addView(View(activity).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
                        }
                        foot.addView(makeBtn("Copy", TEXT_MUTED, BG_SUBCARD, STROKE, heightDp = 26).apply { textSize = 10f; setOnClickListener { copyText("Assistant Reply", m.content) } })
                        bubble.addView(foot)
                    }
                    msgList.addView(bubble)
                }
                if (showPending) msgList.addView(statusBanner("You: $pendingAssistantQuestion\n(Waiting for reply…)", ACCENT, "#1E2C42", "#3A5070"))
                scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
            }

            fun syncSend() { sendBtn.isEnabled = !assistantInFlight; sendBtn.text = if (assistantInFlight) "…" else "Send" }
            activeAssistantSyncSend = ::syncSend
            activeAssistantRender = ::renderMessages
            newChatBtn.setOnClickListener {
                if (assistantInFlight) return@setOnClickListener
                activeConv = null; activeMessages = emptyList(); pendingAssistantQuestion = null; inFlightConvId = null; assistantDraft = ""; inputEt.setText(""); renderMessages("Ready for a new conversation.", BULL_GREEN, OK_BG, "#1D4A3C")
            }
            histBtn.setOnClickListener {
                scope.launch {
                    conversations = repo.getConversations()
                    if (conversations.isEmpty()) { Toast.makeText(activity, "No previous conversations yet.", Toast.LENGTH_SHORT).show(); return@launch }
                    showSafeAlert(AlertDialog.Builder(activity).setTitle("Conversation History").setItems(conversations.map { "${it.title} · ${MarketTextUtils.formatIstDateTime(it.updatedAtMs)}" }.toTypedArray()) { _, which ->
                        val picked = conversations[which]; scope.launch { activeConv = picked; activeMessages = repo.getMessages(picked.conversationId); renderMessages() }
                    }.setNegativeButton("Close", null))
                }
            }
            clearBtn.setOnClickListener {
                showSafeAlert(AlertDialog.Builder(activity).setTitle("Clear chat history?").setPositiveButton("Clear") { _, _ ->
                    assistantJob?.cancel(); assistantInFlight = false; inFlightConvId = null; pendingAssistantQuestion = null; assistantDraft = ""
                    scope.launch { repo.clearAllConversations(); conversations = emptyList(); activeConv = null; activeMessages = emptyList(); activeAssistantSyncSend?.invoke(); activeAssistantRender?.invoke("Chat history cleared.", TEXT_MUTED, BG_SUBCARD, STROKE) }
                }.setNegativeButton("Cancel", null))
            }
            sendBtn.setOnClickListener {
                if (assistantInFlight) return@setOnClickListener
                val q = inputEt.text.toString().trim(); if (q.isEmpty()) return@setOnClickListener
                assistantInFlight = true; pendingAssistantQuestion = q; assistantDraft = ""; syncSend(); setBusy(true); inputEt.setText("")
                renderMessages("Waiting for AI (${repo.getActiveGatewayShortLabel()})…", ACCENT, "#221F17", "#52462A")
                assistantJob = scope.launch {
                    val existing = activeConv; val nowTs = System.currentTimeMillis(); val ctx = currentChartContext()
                    val conv = existing ?: AiChatConversation(UUID.randomUUID().toString(), "New Chat", nowTs, nowTs, ctx?.symbol, ctx?.timeframe).also { activeConv = it }
                    inFlightConvId = conv.conversationId
                    val res = repo.sendAssistantMessage(conv, q, ctx, currentChartSnapshot(), persistConversationIfMissing = existing == null)
                    assistantJob = null; assistantInFlight = false; pendingAssistantQuestion = null; inFlightConvId = null; activeAssistantSyncSend?.invoke(); setBusy(false); updateHeaderChips()
                    val same = activeConv?.conversationId == conv.conversationId
                    if (same) activeMessages = repo.getMessages(conv.conversationId)
                    when (res) {
                        is AiNewsResult.Success -> { conversations = repo.getConversations(); if (same && activeTab == Tab.ASSISTANT) activeAssistantRender?.invoke(null, TEXT_MUTED, BG_SUBCARD, STROKE) }
                        is AiNewsResult.Failure -> {
                            if (existing == null && same && activeMessages.isEmpty()) activeConv = null
                            if (same) {
                                assistantDraft = q
                                if (activeTab == Tab.ASSISTANT) {
                                    activeAssistantInputEt?.let { et -> if (et.text.isNullOrBlank()) { et.setText(q); et.setSelection(q.length) } }
                                    activeAssistantRender?.invoke(res.message, BEAR_RED, ERR_BG, "#5E2A30")
                                }
                            }
                        }
                    }
                }
            }
            inputEt.setOnEditorActionListener { _, actionId, _ -> if (actionId == EditorInfo.IME_ACTION_SEND) { sendBtn.performClick(); true } else false }
            syncSend(); renderMessages(if (assistantInFlight) "Waiting for AI (${repo.getActiveGatewayShortLabel()})…" else null, if (assistantInFlight) ACCENT else TEXT_MUTED, if (assistantInFlight) "#221F17" else BG_SUBCARD, if (assistantInFlight) "#52462A" else STROKE); return wrap
        }

        renderActiveTab = {
            if (activeTab != Tab.ASSISTANT) {
                activeAssistantInputEt?.let { assistantDraft = it.text?.toString().orEmpty() }
                hideKeyboard()
            }
            updateTabStyles(); updateHeaderChips()
            activeChatScroll = null; activeNewsRender = null
            activeInsightsBtn = null; activeInsightsStatusTv = null; activeInsightsRender = null
            activeAssistantInputEt = null; activeAssistantSyncSend = null; activeAssistantRender = null
            contentHost.removeAllViews()
            val view = when (activeTab) { Tab.NEWS -> buildNewsTab(); Tab.CALENDAR -> buildCalendarTab(); Tab.INSIGHTS -> buildInsightsTab(); Tab.ASSISTANT -> buildAssistantTab() }
            contentHost.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }

        for (tab in Tab.values()) {
            val tv = TextView(activity).apply {
                text = tab.label; textSize = 11.5f; gravity = Gravity.CENTER; setPadding(dp(13), dp(6), dp(13), dp(6))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(31)).apply { rightMargin = dp(6) }
                setOnClickListener { activeTab = tab; repo.lastActiveTabName = tab.name; renderActiveTab() }
            }
            tabButtons[tab] = tv; tabBar.addView(tv)
        }

        openKeysSettings = {
            var ref: Dialog? = null
            val sd = AiProviderSettingsDialog.show(
                activity = activity, repo = repo,
                activeSymbolProvider = { currentActiveDccSymbol() },
                onDismissed = { ref?.let { childDialogs.remove(it) } },
                onChanged = {
                    failedAutoFetchWeeks.clear(); failedTvAutoKeys.clear(); updateHeaderChips()
                    scope.launch {
                        cachedInvNews = repo.getCachedInvestingNews(); lastInvNewsMs = repo.getLastInvestingNewsFetchMs()
                        cachedInvAnalysis = repo.getCachedInvestingAnalysis(); lastInvAnalysisMs = repo.getLastInvestingAnalysisFetchMs()
                        currentTvSymbol()?.let { sym -> cachedTvNews = repo.getCachedTradingViewNews(sym); lastTvNewsMs = repo.getLastTvNewsFetchMs(sym); cachedTvIdeas = repo.getCachedTradingViewIdeas(sym); lastTvIdeasMs = repo.getLastTvIdeasFetchMs(sym) }
                        val (ws, we) = MarketTextUtils.weekRangeIst(calDateStr)
                        highImpactDates = repo.getHighImpactDatesForWeek(ws, we)
                        cachedCalendar = repo.getCachedCalendarForDate(calDateStr); lastCalFetchMs = repo.getCachedCalendarFetchMs(calDateStr)
                        cachedAnalyses = repo.getRecentAnalyses(); renderActiveTab()
                    }
                }
            )
            if (sd != null) { ref = sd; childDialogs.add(sd) }
        }
        settingsBtn.setOnClickListener { openKeysSettings() }

        dialog.setContentView(root)
        BottomSheetChromeHelper.configureWindow(dialog, secure = false)
        dialog.setOnShowListener {
            BottomSheetChromeHelper.attachBehaviorAndInsets(
                activity = activity, dialog = dialog, root = root,
                bgSheetHex = BG_SHEET, heightRatio = 0.92f,
                dragTargets = listOf(handleWrap, header, titleCol),
                onImeOpened = { activeChatScroll?.post { activeChatScroll?.fullScroll(View.FOCUS_DOWN) } }
            )
        }
        dialog.setOnDismissListener {
            newsSearchRunnable?.let { mainHandler.removeCallbacks(it) }
            calSearchRunnable?.let { mainHandler.removeCallbacks(it) }
            scope.cancel()
            childDialogs.toList().forEach { d -> try { if (d.isShowing) d.dismiss() } catch (_: Exception) {} }
            childDialogs.clear(); onDismissed?.invoke()
        }

        updateHeaderChips(); renderActiveTab()
        scope.launch {
            cachedInvNews = repo.getCachedInvestingNews(); lastInvNewsMs = repo.getLastInvestingNewsFetchMs()
            cachedInvAnalysis = repo.getCachedInvestingAnalysis(); lastInvAnalysisMs = repo.getLastInvestingAnalysisFetchMs()
            currentTvSymbol()?.let { sym -> cachedTvNews = repo.getCachedTradingViewNews(sym); lastTvNewsMs = repo.getLastTvNewsFetchMs(sym); cachedTvIdeas = repo.getCachedTradingViewIdeas(sym); lastTvIdeasMs = repo.getLastTvIdeasFetchMs(sym) }
            val (ws, we) = MarketTextUtils.weekRangeIst(calDateStr)
            highImpactDates = repo.getHighImpactDatesForWeek(ws, we)
            cachedCalendar = repo.getCachedCalendarForDate(calDateStr); lastCalFetchMs = repo.getCachedCalendarFetchMs(calDateStr)
            cachedAnalyses = repo.getRecentAnalyses(); conversations = repo.getConversations()
            activeConv = conversations.firstOrNull(); activeMessages = activeConv?.let { repo.getMessages(it.conversationId) } ?: emptyList()
            initialLoadDone = true; renderActiveTab()
        }
        dialog.show()
        return dialog
    }
}
