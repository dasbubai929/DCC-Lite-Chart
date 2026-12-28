package com.oanda.litechart.ainews

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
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
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.oanda.litechart.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.util.Locale
import java.util.UUID

/**
 * 4-tab Market AI module (Option A: segmented pills inside News tab).
 *
 * Tabs:
 * - News: segmented pills for Investing | Analysis | TV News | Ideas
 * - Calendar: Investing.com economic calendar (Low/Medium/High only, UTC→IST, Details & History)
 * - Insights: Saved & on-demand Gemini chart/macro insights
 * - Assistant: Grounded conversational assistant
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
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(safe)).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                }
                activity.startActivity(intent)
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
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        }
        titleCol.addView(TextView(activity).apply {
            text = "Market AI"
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(ACCENT))
        })
        val chipStrip = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, 0)
        }
        val invChipTv = pill("Inv 0/80", TEXT_SECONDARY, BG_CARD, STROKE).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(4)
            }
        }
        val tvChipTv = pill("TV 0/80", TEXT_SECONDARY, BG_CARD, STROKE).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(4)
            }
        }
        val gmChipTv = pill("Gem 0/40", TEXT_SECONDARY, BG_CARD, STROKE).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(4)
            }
        }
        val ctxHeaderChip = pill("", ACCENT, "#221F17", "#52462A")
        chipStrip.addView(invChipTv)
        chipStrip.addView(tvChipTv)
        chipStrip.addView(gmChipTv)
        chipStrip.addView(ctxHeaderChip)
        titleCol.addView(HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipStrip)
        })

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
        }
        closeBtn.setOnClickListener { dialog.dismiss() }
        header.addView(titleCol)
        header.addView(settingsBtn)
        header.addView(closeBtn)
        root.addView(header)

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
            gmChipTv.text = if (gm.providerEnforced) "Gem ${gm.usedCount}·Auto" else "Gem ${gm.usedCount}/${gm.configuredLimit}"
            gmChipTv.setTextColor(Color.parseColor(if (!gm.providerEnforced && gm.usedCount >= gm.configuredLimit) AMBER_MED else TEXT_SECONDARY))
            val ctx = currentChartContext()
            if (ctx != null) {
                ctxHeaderChip.text = "${ctx.displayName} · ${ctx.timeframe}"
                ctxHeaderChip.visibility = View.VISIBLE
            } else {
                ctxHeaderChip.visibility = View.GONE
            }
        }

        // ---------- 4 Top-Level Tabs ----------
        val tabBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(6), dp(12), dp(8))
            setBackgroundColor(Color.parseColor(BG_SURFACE))
        }
        val tabScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(Color.parseColor(BG_SURFACE))
            addView(tabBar)
        }
        root.addView(tabScroll)
        root.addView(View(activity).apply {
            setBackgroundColor(Color.parseColor(DIVIDER))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        })

        val tabButtons = LinkedHashMap<Tab, TextView>()
        val contentHost = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(contentHost)

        // Shared state
        var activeTab = Tab.NEWS
        var activeNewsSection = NewsSection.INVESTING
        var initialLoadDone = false
        var newsSearchQuery = ""
        var newsCurrencyFilter = "ALL"
        var newsBookmarksOnly = false
        var cachedInvNews: List<NewsStory> = emptyList()
        var cachedInvAnalysis: List<NewsStory> = emptyList()
        var cachedTvNews: List<NewsStory> = emptyList()
        var cachedTvIdeas: List<TradingViewIdea> = emptyList()
        var cachedCalendar: List<CalendarEvent> = emptyList()
        var cachedAnalyses: List<AiAnalysis> = emptyList()
        var lastInvNewsMs: Long = 0L
        var lastInvAnalysisMs: Long = 0L
        var lastTvNewsMs: Long = 0L
        var lastTvIdeasMs: Long = 0L
        var lastCalFetchMs: Long = 0L
        lateinit var openKeysSettings: () -> Unit
        var calDateStr = MarketTextUtils.todayIstDateString()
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
        var insightsInFlight = false
        var insightsJob: Job? = null
        val inFlightDetailIds = mutableSetOf<String>()
        val inFlightStoryAiKeys = mutableSetOf<String>()
        val failedAutoFetchWeeks = mutableSetOf<String>()
        val failedTvAutoKeys = mutableSetOf<String>()
        var activeNewsRender: ((String?, String, String, String) -> Unit)? = null
        var activeNewsSyncChips: (() -> Unit)? = null
        var activeSearchRunnable: Runnable? = null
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
                this.text = text
                textSize = 11.5f
                setTextColor(Color.parseColor(textColor))
                background = rounded(bg, 9, stroke)
                setPadding(dp(11), dp(8), dp(11), dp(8))
                setLineSpacing(dp(1).toFloat(), 1f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }

        // Debounced search box (180ms) to avoid rebuilding the whole list on every keystroke
        fun buildSearchBox(hintText: String, initial: String, onChanged: (String) -> Unit): LinearLayout {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(BG_INPUT, 9, STROKE)
                setPadding(dp(11), 0, dp(6), 0)
                layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f)
            }
            val et = EditText(activity).apply {
                hint = hintText
                setHintTextColor(Color.parseColor("#5C6A80"))
                setTextColor(Color.parseColor(TEXT_PRIMARY))
                textSize = 12f
                isSingleLine = true
                background = null
                setText(initial)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            }
            val clearTv = TextView(activity).apply {
                text = "✕"
                contentDescription = "Clear search"
                textSize = 12f
                setTextColor(Color.parseColor(TEXT_MUTED))
                gravity = Gravity.CENTER
                visibility = if (initial.isNotEmpty()) View.VISIBLE else View.GONE
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
                setOnClickListener { et.setText("") }
            }
            et.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    val v = s?.toString().orEmpty()
                    clearTv.visibility = if (v.isNotEmpty()) View.VISIBLE else View.GONE
                    activeSearchRunnable?.let { mainHandler.removeCallbacks(it) }
                    val r = Runnable { onChanged(v) }
                    activeSearchRunnable = r
                    mainHandler.postDelayed(r, 180L)
                }
                override fun afterTextChanged(s: Editable?) {}
            })
            row.addView(et)
            row.addView(clearTv)
            return row
        }

        fun analysisCard(a: AiAnalysis, headerTitle: String? = null, onDelete: (() -> Unit)? = null): View {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(BG_CARD, 12, STROKE)
                setPadding(dp(13), dp(11), dp(13), dp(11))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
            if (!headerTitle.isNullOrBlank()) {
                card.addView(TextView(activity).apply {
                    text = headerTitle
                    textSize = 12.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(ACCENT))
                    setPadding(0, 0, 0, dp(6))
                })
            }
            val metaRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(7))
            }
            val sentColor = when (a.sentiment) {
                NewsSentiment.BULLISH -> BULL_GREEN
                NewsSentiment.BEARISH -> BEAR_RED
                NewsSentiment.MIXED -> AMBER_MED
                NewsSentiment.UNCLEAR -> NEUTRAL_UNK
                NewsSentiment.NEUTRAL -> TEXT_MUTED
            }
            val sentBg = when (a.sentiment) {
                NewsSentiment.BULLISH -> OK_BG
                NewsSentiment.BEARISH -> ERR_BG
                NewsSentiment.MIXED -> WARN_BG
                else -> BG_SUBCARD
            }
            metaRow.addView(pill("Sentiment: ${a.sentiment.label}", sentColor, sentBg, sentColor).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = dp(6)
                }
            })
            metaRow.addView(TextView(activity).apply {
                text = a.evidenceLabel
                textSize = 10.5f
                setTextColor(Color.parseColor(TEXT_MUTED))
            })
            card.addView(metaRow)
            card.addView(TextView(activity).apply {
                text = formatAiText(a.summary)
                textSize = 12.5f
                setTextColor(Color.parseColor(TEXT_PRIMARY))
                setLineSpacing(dp(2).toFloat(), 1f)
                setTextIsSelectable(true)
            })
            if (!a.detailedSummary.isNullOrBlank() && a.detailedSummary != a.summary) {
                card.addView(TextView(activity).apply {
                    text = formatAiText(a.detailedSummary)
                    textSize = 12f
                    setTextColor(Color.parseColor(TEXT_SECONDARY))
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setPadding(0, dp(7), 0, 0)
                    setTextIsSelectable(true)
                })
            }
            if (!a.sentimentBasis.isNullOrBlank()) {
                card.addView(TextView(activity).apply {
                    text = "Note: ${a.sentimentBasis}"
                    textSize = 10.5f
                    setTextColor(Color.parseColor(TEXT_MUTED))
                    setPadding(0, dp(6), 0, 0)
                })
            }
            fun addSection(label: String, items: List<String>, color: String = TEXT_SECONDARY) {
                if (items.isEmpty()) return
                card.addView(TextView(activity).apply {
                    text = label
                    textSize = 11f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(ACCENT))
                    setPadding(0, dp(8), 0, dp(2))
                })
                card.addView(TextView(activity).apply {
                    text = items.joinToString("\n") { "• $it" }
                    textSize = 11.5f
                    setTextColor(Color.parseColor(color))
                    setLineSpacing(dp(1).toFloat(), 1f)
                })
            }
            addSection("Key facts", a.facts)
            if (a.relevantInstruments.isNotEmpty()) addSection("Relevant instruments", listOf(a.relevantInstruments.joinToString(", ")))
            addSection("Possible market implications", a.marketImplications)
            addSection("Conflicting information", a.conflicts, AMBER_MED)
            addSection("Uncertainties / missing info", a.uncertainties, TEXT_MUTED)
            if (a.sourceIds.isNotEmpty()) {
                card.addView(TextView(activity).apply {
                    text = "Sources: ${a.sourceIds.joinToString(", ")}"
                    textSize = 10f
                    setTextColor(Color.parseColor(TEXT_MUTED))
                    setPadding(0, dp(7), 0, 0)
                })
            }
            card.addView(View(activity).apply {
                setBackgroundColor(Color.parseColor(DIVIDER))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                    topMargin = dp(8); bottomMargin = dp(6)
                }
            })
            val footRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            footRow.addView(TextView(activity).apply {
                text = "${a.displayModel()} · ${MarketTextUtils.formatIstDateTime(a.createdAtMs)}"
                textSize = 10f
                setTextColor(Color.parseColor("#7D8A9E"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) }
            })
            if (onDelete != null) {
                footRow.addView(makeBtn("Delete", BEAR_RED, "#241920", "#4A2A31", heightDp = 28).apply {
                    textSize = 10.5f
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(5) }
                    setOnClickListener { onDelete() }
                })
            }
            footRow.addView(makeBtn("Copy", TEXT_SECONDARY, BG_SUBCARD, STROKE, heightDp = 28).apply {
                textSize = 10.5f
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
            })
            card.addView(footRow)
            return card
        }

        fun showAnalysisDialog(title: String, a: AiAnalysis) {
            val sv = ScrollView(activity).apply {
                setBackgroundColor(Color.parseColor(BG_SHEET))
                setPadding(dp(12), dp(10), dp(12), dp(6))
                addView(analysisCard(a))
            }
            showSafeAlert(AlertDialog.Builder(activity).setTitle(title).setView(sv).setPositiveButton("Close", null))
        }

        fun showStoryDetailDialog(story: NewsStory) {
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor(BG_SHEET))
                setPadding(dp(16), dp(12), dp(16), dp(10))
            }
            val metaParts = buildList {
                story.currency?.let { add(it) }
                story.source?.let { add(it) }
                story.author?.takeIf { it != story.source }?.let { add("By $it") }
                story.publishedAtMs?.let { add(MarketTextUtils.formatIstDateTime(it)) }
                story.commentCount?.let { add("$it comments") }
            }
            if (metaParts.isNotEmpty()) {
                box.addView(TextView(activity).apply {
                    text = metaParts.joinToString(" · ")
                    textSize = 10.5f
                    setTextColor(Color.parseColor(TEXT_MUTED))
                    setPadding(0, 0, 0, dp(8))
                })
            }
            val contentText = AiContextBuilder.fullStoryText(story).ifBlank { "No additional article text returned." }
            box.addView(TextView(activity).apply {
                text = contentText
                textSize = 12.5f
                setTextColor(Color.parseColor(TEXT_PRIMARY))
                setLineSpacing(dp(2).toFloat(), 1f)
                setTextIsSelectable(true)
            })
            val sv = ScrollView(activity).apply {
                setBackgroundColor(Color.parseColor(BG_SHEET))
                addView(box)
            }
            val builder = AlertDialog.Builder(activity)
                .setTitle(story.headline)
                .setView(sv)
                .setPositiveButton("Close", null)
            if (story.articleUrl != null) {
                builder.setNeutralButton("Open Source ↗") { _, _ -> openSafeUrl(story.articleUrl) }
            }
            showSafeAlert(builder)
        }

        fun showIdeaDetailDialog(idea: TradingViewIdea) {
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor(BG_SHEET))
                setPadding(dp(16), dp(12), dp(16), dp(10))
            }
            val meta = buildList {
                add(idea.tvSymbol)
                idea.timeframe?.let { add(it) }
                idea.direction?.let { add(it.uppercase(Locale.US)) }
                idea.author?.let { add("by $it") }
                idea.createdAtMs?.let { add(MarketTextUtils.formatIstDateTime(it)) }
            }.joinToString(" · ")
            box.addView(TextView(activity).apply {
                text = meta
                textSize = 10.5f
                setTextColor(Color.parseColor(TEXT_MUTED))
                setPadding(0, 0, 0, dp(8))
            })
            if (!idea.imageUrl.isNullOrBlank()) {
                val img = ImageView(activity).apply {
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    background = rounded(BG_SUBCARD, 8, STROKE)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(190)
                    ).apply { bottomMargin = dp(8) }
                }
                box.addView(img)
                AiImageLoader.load(scope, img, idea.imageUrl)
            }
            val bodyText = (idea.fullText ?: idea.description).orEmpty().ifBlank { "No text description provided." }
            box.addView(TextView(activity).apply {
                text = bodyText
                textSize = 12.5f
                setTextColor(Color.parseColor(TEXT_PRIMARY))
                setLineSpacing(dp(2).toFloat(), 1f)
                setTextIsSelectable(true)
            })
            val sv = ScrollView(activity).apply {
                setBackgroundColor(Color.parseColor(BG_SHEET))
                addView(box)
            }
            val builder = AlertDialog.Builder(activity)
                .setTitle(idea.title)
                .setView(sv)
                .setPositiveButton("Close", null)
            if (idea.url != null) {
                builder.setNeutralButton("TradingView ↗") { _, _ -> openSafeUrl(idea.url) }
            }
            showSafeAlert(builder)
        }

        fun showEventDetailHistoryDialog(event: CalendarEvent) {
            val indId = InvestingParser.extractNumericEventId(event.indicatorId)
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor(BG_SHEET))
                setPadding(dp(14), dp(10), dp(14), dp(10))
            }
            val statusTv = statusBanner("Loading cached event details & history…")
            box.addView(statusTv)
            val detailCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val histCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            box.addView(detailCol)
            box.addView(TextView(activity).apply {
                text = "Release History"
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(ACCENT))
                setPadding(0, dp(10), 0, dp(5))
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
                val meta = listOfNotNull(
                    d.currency,
                    d.category,
                    d.cycle?.let { "Cycle: $it" },
                    d.source?.let { "Source: $it" }
                ).joinToString(" · ")
                if (meta.isNotEmpty()) {
                    detailCol.addView(TextView(activity).apply {
                        text = meta
                        textSize = 10.5f
                        setTextColor(Color.parseColor(TEXT_MUTED))
                        setPadding(0, 0, 0, dp(5))
                    })
                }
                if (!d.description.isNullOrBlank()) {
                    detailCol.addView(TextView(activity).apply {
                        text = d.description
                        textSize = 12f
                        setTextColor(Color.parseColor(TEXT_SECONDARY))
                        setLineSpacing(dp(2).toFloat(), 1f)
                        setTextIsSelectable(true)
                    })
                }
                val link = d.sourceUrl ?: d.url
                if (link != null) {
                    detailCol.addView(makeBtn("Open Source ↗", BLUE_LOW, BG_SUBCARD, "#2B405E", heightDp = 30).apply {
                        textSize = 10.5f
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply { topMargin = dp(6) }
                        setOnClickListener { openSafeUrl(link) }
                    })
                }
            }

            fun renderHistory(page: CalendarEventHistoryPage?) {
                histCol.removeAllViews()
                if (page == null || page.occurrences.isEmpty()) {
                    histCol.addView(TextView(activity).apply {
                        text = "No historical releases loaded yet."
                        textSize = 11f
                        setTextColor(Color.parseColor(TEXT_MUTED))
                    })
                    loadMoreBtn.visibility = View.GONE
                    return
                }
                for (o in page.occurrences) {
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = rounded(BG_CARD, 8, DIVIDER)
                        setPadding(dp(9), dp(7), dp(9), dp(7))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(5) }
                    }
                    val dt = if (o.epochMs != null) MarketTextUtils.formatIstDateTime(o.epochMs) else o.timeIso.orEmpty()
                    row.addView(TextView(activity).apply {
                        text = listOfNotNull(dt.takeIf { it.isNotBlank() }, o.referencePeriod).joinToString(" · ")
                        textSize = 10f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor(TEXT_SECONDARY))
                    })
                    row.addView(TextView(activity).apply {
                        val parts = buildList {
                            add("A: ${o.actual ?: "Pending"}")
                            add("F: ${o.forecast ?: "—"}")
                            add("P: ${o.previous ?: "—"}")
                            o.revisedPrevious?.let { add("Rev: $it") }
                        }
                        text = parts.joinToString("  |  ")
                        textSize = 11f
                        setTextColor(Color.parseColor(TEXT_PRIMARY))
                        setPadding(0, dp(2), 0, 0)
                    })
                    histCol.addView(row)
                }
                loadMoreBtn.visibility = if (!page.nextCursor.isNullOrBlank()) View.VISIBLE else View.GONE
            }

            loadMoreBtn.setOnClickListener {
                val cur = currentHistory?.nextCursor ?: return@setOnClickListener
                if (indId == null) return@setOnClickListener
                loadMoreBtn.isEnabled = false
                loadMoreBtn.text = "Loading…"
                scope.launch {
                    val res = repo.fetchEventHistory(indId, cursor = cur, force = true)
                    loadMoreBtn.isEnabled = true
                    loadMoreBtn.text = "Load More History"
                    updateHeaderChips()
                    when (res) {
                        is AiNewsResult.Success -> {
                            currentHistory = res.data
                            renderHistory(res.data)
                        }
                        is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                    }
                }
            }

            val sv = ScrollView(activity).apply {
                setBackgroundColor(Color.parseColor(BG_SHEET))
                addView(box)
            }
            val dlg = showSafeAlert(
                AlertDialog.Builder(activity)
                    .setTitle(event.title)
                    .setView(sv)
                    .setPositiveButton("Close", null)
            )
            if (dlg == null) return
            if (indId == null) {
                statusTv.text = "Investing.com indicator ID unavailable for this event."
                return
            }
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
                if (err != null) {
                    statusTv.text = err
                    statusTv.setTextColor(Color.parseColor(BEAR_RED))
                    statusTv.background = rounded(ERR_BG, 9, "#5E2A30")
                } else {
                    statusTv.text = "Loaded from Investing.com (${if (dRes is AiNewsResult.Success && dRes.fromCache && hRes is AiNewsResult.Success && hRes.fromCache) "cached" else "live"})."
                    statusTv.setTextColor(Color.parseColor(BULL_GREEN))
                    statusTv.background = rounded(OK_BG, 9, "#1D4A3C")
                }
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

        // ---------- TAB 1: NEWS (Option A: 4 segmented pills) ----------
        fun buildNewsTab(): View {
            val wrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }

            // Segmented pills: Investing | Analysis | TV News | Ideas
            val segRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                background = rounded(BG_SUBCARD, 10, STROKE)
                setPadding(dp(3), dp(3), dp(3), dp(3))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(36)
                ).apply { bottomMargin = dp(8) }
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
                    text = sec.label
                    textSize = 10.5f
                    gravity = Gravity.CENTER
                    maxLines = 1
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                    setOnClickListener {
                        if (activeNewsSection == sec) return@setOnClickListener
                        activeNewsSection = sec
                        updateSegStyles()
                        syncFilterChips()
                        renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                        maybeAutoFetchTv()
                    }
                }
                segBtns[sec] = tv
                segRow.addView(tv)
            }
            updateSegStyles()
            wrap.addView(segRow)

            val topControls = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            val searchBox = buildSearchBox("Search headlines, symbols, author…", newsSearchQuery) { q ->
                newsSearchQuery = q
                renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE)
            }
            (searchBox.layoutParams as LinearLayout.LayoutParams).rightMargin = dp(6)
            val refreshBtn = makeBtn("Refresh", ACCENT_DARK, ACCENT, ACCENT, bold = true, heightDp = 38)
            topControls.addView(searchBox)
            topControls.addView(refreshBtn)
            wrap.addView(topControls)

            val filterRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 0, 0, dp(8))
            }
            val filterScroll = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                addView(filterRow)
            }
            val bmBtn = makeBtn(
                if (newsBookmarksOnly) "★ Saved" else "☆ Saved",
                if (newsBookmarksOnly) ACCENT_DARK else TEXT_SECONDARY,
                if (newsBookmarksOnly) ACCENT else BG_CARD,
                if (newsBookmarksOnly) ACCENT else STROKE,
                bold = newsBookmarksOnly,
                heightDp = 30
            ).apply {
                textSize = 10.5f
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply { rightMargin = dp(6) }
            }
            filterRow.addView(bmBtn)
            val newsCcyButtons = LinkedHashMap<String, Button>()
            fun styleFilterBtn(btn: Button, selected: Boolean) {
                btn.setTextColor(Color.parseColor(if (selected) ACCENT_DARK else TEXT_MUTED))
                btn.background = rippleRounded(if (selected) ACCENT else BG_CARD, 8, if (selected) ACCENT else STROKE)
                btn.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            }
            syncFilterChips = {
                val isIdeasOrTv = activeNewsSection == NewsSection.IDEAS || activeNewsSection == NewsSection.TV_NEWS
                filterScroll.visibility = if (isIdeasOrTv) View.GONE else View.VISIBLE
                if (!isIdeasOrTv) {
                    bmBtn.text = if (newsBookmarksOnly) "★ Saved" else "☆ Saved"
                    styleFilterBtn(bmBtn, newsBookmarksOnly)
                    val srcList = if (activeNewsSection == NewsSection.ANALYSIS) cachedInvAnalysis else cachedInvNews
                    val avail = srcList.mapNotNull { it.currency }.distinct().sorted()
                    if (newsCurrencyFilter != "ALL" && avail.isNotEmpty() && avail.none { it.equals(newsCurrencyFilter, ignoreCase = true) }) {
                        newsCurrencyFilter = "ALL"
                    }
                    val desired = orderedCurrencyChips(avail, newsCurrencyFilter)
                    if (newsCcyButtons.keys.toList() != desired) {
                        newsCcyButtons.values.forEach { filterRow.removeView(it) }
                        newsCcyButtons.clear()
                        for (ccy in desired) {
                            val b = makeBtn(ccy, TEXT_MUTED, BG_CARD, STROKE, heightDp = 30).apply {
                                textSize = 10.5f
                                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply { rightMargin = dp(4) }
                                setOnClickListener {
                                    newsCurrencyFilter = ccy
                                    syncFilterChips()
                                    renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                                }
                            }
                            newsCcyButtons[ccy] = b
                            filterRow.addView(b)
                        }
                    }
                    for ((ccy, b) in newsCcyButtons) styleFilterBtn(b, newsCurrencyFilter.equals(ccy, ignoreCase = true))
                }
            }
            syncFilterChips()
            wrap.addView(filterScroll)

            val statusTv = statusBanner("Loading local cache…")
            wrap.addView(statusTv)
            val listContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            wrap.addView(NestedScrollView(activity).apply {
                isNestedScrollingEnabled = true
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                addView(listContainer)
            })

            fun setStatus(msg: String, fg: String, bg: String, stroke: String) {
                statusTv.text = msg
                statusTv.setTextColor(Color.parseColor(fg))
                statusTv.background = rounded(bg, 9, stroke)
            }

            fun renderStoryCard(s: NewsStory, isTv: Boolean) {
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(BG_CARD, 12, STROKE)
                    setPadding(dp(13), dp(11), dp(13), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(9) }
                }
                val badgeRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, 0, 0, dp(5))
                }
                s.currency?.let {
                    badgeRow.addView(pill(it, ACCENT, "#221F17", "#52462A").apply {
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(5) }
                    })
                }
                if (s.isAnalysis) {
                    badgeRow.addView(pill("ANALYSIS", BLUE_LOW, BG_SUBCARD, "#2B405E").apply {
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(5) }
                    })
                }
                val timeText = if (s.publishedAtMs != null) MarketTextUtils.formatIstDateTime(s.publishedAtMs) else s.publishedAtIso.orEmpty()
                badgeRow.addView(TextView(activity).apply {
                    text = listOfNotNull(s.source, timeText.takeIf { it.isNotEmpty() }).joinToString(" · ")
                    textSize = 10f
                    setTextColor(Color.parseColor(TEXT_MUTED))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                card.addView(badgeRow)
                card.addView(TextView(activity).apply {
                    text = s.headline
                    textSize = 13.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(TEXT_PRIMARY))
                    setLineSpacing(dp(1).toFloat(), 1f)
                })
                val snippet = s.summary ?: s.body?.take(260)
                if (!snippet.isNullOrBlank()) {
                    card.addView(TextView(activity).apply {
                        text = snippet
                        textSize = 11.5f
                        setTextColor(Color.parseColor(TEXT_SECONDARY))
                        setLineSpacing(dp(1).toFloat(), 1f)
                        setPadding(0, dp(4), 0, dp(3))
                    })
                }
                val metaFoot = buildList {
                    when {
                        MarketTextUtils.hasStoryDetail(s) -> add("Full article")
                        !s.summary.isNullOrBlank() -> add("Preview")
                        else -> add("Headline only")
                    }
                    s.author?.takeIf { it != s.source }?.let { add("By $it") }
                    s.commentCount?.let { if (it > 0) add("$it comments") }
                }.joinToString(" · ")
                card.addView(TextView(activity).apply {
                    text = metaFoot
                    textSize = 9.5f
                    setTextColor(Color.parseColor(if (MarketTextUtils.hasStoryDetail(s)) BULL_GREEN else TEXT_MUTED))
                    setPadding(0, dp(1), 0, dp(7))
                })
                val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                if (!isTv) {
                    actions.addView(makeBtn(
                        if (s.isBookmarked) "★ Saved" else "☆ Save",
                        if (s.isBookmarked) ACCENT else TEXT_MUTED,
                        BG_SUBCARD,
                        if (s.isBookmarked) "#52462A" else STROKE,
                        heightDp = 30
                    ).apply {
                        textSize = 10.5f
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply { rightMargin = dp(5) }
                        setOnClickListener {
                            scope.launch {
                                repo.toggleBookmark(s.storyId, !s.isBookmarked)
                                cachedInvNews = repo.getCachedInvestingNews()
                                cachedInvAnalysis = repo.getCachedInvestingAnalysis()
                                renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                            }
                        }
                    })
                    val detailKey = s.storyId
                    val isDetailLoading = inFlightDetailIds.contains(detailKey)
                    actions.addView(makeBtn(if (isDetailLoading) "…" else "Full Text", TEXT_PRIMARY, BG_SUBCARD, STROKE, heightDp = 30).apply {
                        textSize = 10.5f
                        isEnabled = !isDetailLoading
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply { rightMargin = dp(5) }
                        setOnClickListener {
                            if (MarketTextUtils.hasStoryDetail(s)) {
                                showStoryDetailDialog(s)
                            } else if (InvestingParser.extractRemoteId(s.storyId) == null) {
                                showStoryDetailDialog(s)
                            } else if (inFlightDetailIds.add(detailKey)) {
                                isEnabled = false; text = "…"
                                activeNewsRender?.invoke("Loading full article from Investing.com…", ACCENT, "#221F17", "#52462A")
                                scope.launch {
                                    val res = try { repo.fetchStoryDetail(s) } finally { inFlightDetailIds.remove(detailKey) }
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
                        }
                    })
                }
                val sumKey = "sum:${s.storyId}"
                actions.addView(makeBtn(if (inFlightStoryAiKeys.contains(sumKey)) "…" else "Summary", ACCENT, "#1F2A3C", "#3D4C63", heightDp = 30).apply {
                    textSize = 10.5f
                    isEnabled = !inFlightStoryAiKeys.contains(sumKey)
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply { rightMargin = dp(5) }
                    setOnClickListener {
                        if (!inFlightStoryAiKeys.add(sumKey)) return@setOnClickListener
                        isEnabled = false; text = "…"
                        scope.launch {
                            val res = try { repo.analyzeStory(s, currentChartContext(), detailed = false) } finally { inFlightStoryAiKeys.remove(sumKey) }
                            updateHeaderChips()
                            activeNewsRender?.invoke(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                            when (res) {
                                is AiNewsResult.Success -> { cachedAnalyses = repo.getRecentAnalyses(); showAnalysisDialog("Quick TL;DR", res.data) }
                                is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                })
                if (s.articleUrl != null) {
                    actions.addView(makeBtn("Source ↗", BLUE_LOW, BG_SUBCARD, "#2B405E", heightDp = 30).apply {
                        textSize = 10.5f
                        setOnClickListener { openSafeUrl(s.articleUrl) }
                    })
                }
                card.addView(HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false; addView(actions) })
                listContainer.addView(card)
            }

            fun renderIdeaCard(idea: TradingViewIdea) {
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(BG_CARD, 12, STROKE)
                    setPadding(dp(12), dp(11), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(9) }
                }
                val topRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, 0, 0, dp(5))
                }
                topRow.addView(pill("COMMUNITY", AMBER_MED, WARN_BG, "#59451F").apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(5) }
                })
                idea.direction?.let { dir ->
                    val isLong = dir == "long"
                    topRow.addView(pill(if (isLong) "▲ LONG" else "▼ SHORT", if (isLong) BULL_GREEN else BEAR_RED, if (isLong) OK_BG else ERR_BG, if (isLong) BULL_GREEN else BEAR_RED).apply {
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(5) }
                    })
                }
                idea.timeframe?.let { tf ->
                    topRow.addView(pill(tf, TEXT_SECONDARY, BG_SUBCARD, STROKE).apply {
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(5) }
                    })
                }
                topRow.addView(TextView(activity).apply {
                    text = listOfNotNull(idea.author, idea.createdAtMs?.let { MarketTextUtils.formatIstDateTime(it) }).joinToString(" · ")
                    textSize = 9.5f
                    setTextColor(Color.parseColor(TEXT_MUTED))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                card.addView(topRow)

                card.addView(TextView(activity).apply {
                    text = idea.title
                    textSize = 13.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(TEXT_PRIMARY))
                    setPadding(0, 0, 0, dp(5))
                })
                if (!idea.imageUrl.isNullOrBlank()) {
                    val img = ImageView(activity).apply {
                        adjustViewBounds = true
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        background = rounded(BG_SUBCARD, 8, DIVIDER)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, dp(160)
                        ).apply { bottomMargin = dp(6) }
                    }
                    card.addView(img)
                    AiImageLoader.load(scope, img, idea.imageUrl)
                }
                if (!idea.description.isNullOrBlank()) {
                    card.addView(TextView(activity).apply {
                        text = idea.description.take(260)
                        textSize = 11.5f
                        setTextColor(Color.parseColor(TEXT_SECONDARY))
                        setLineSpacing(dp(1).toFloat(), 1f)
                        setPadding(0, 0, 0, dp(6))
                    })
                }
                val stats = buildList {
                    idea.likes?.let { add("♥ $it") }
                    idea.comments?.let { add("💬 $it") }
                    if (idea.isVideo) add("Video")
                    if (idea.isEducation) add("Edu")
                }.joinToString(" · ")
                if (stats.isNotEmpty()) {
                    card.addView(TextView(activity).apply {
                        text = stats
                        textSize = 10f
                        setTextColor(Color.parseColor(TEXT_MUTED))
                        setPadding(0, 0, 0, dp(6))
                    })
                }
                val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                val detKey = "idea:${idea.ideaId}"
                actions.addView(makeBtn(if (inFlightDetailIds.contains(detKey)) "…" else "Full Idea", TEXT_PRIMARY, BG_SUBCARD, STROKE, heightDp = 30).apply {
                    textSize = 10.5f
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply { rightMargin = dp(5) }
                    setOnClickListener {
                        if (!idea.fullText.isNullOrBlank()) {
                            showIdeaDetailDialog(idea)
                        } else if (inFlightDetailIds.add(detKey)) {
                            isEnabled = false; text = "…"
                            scope.launch {
                                val res = try { repo.fetchTradingViewIdeaDetail(idea) } finally { inFlightDetailIds.remove(detKey) }
                                updateHeaderChips()
                                isEnabled = true; text = "Full Idea"
                                when (res) {
                                    is AiNewsResult.Success -> {
                                        currentTvSymbol()?.let { sym -> cachedTvIdeas = repo.getCachedTradingViewIdeas(sym) }
                                        showIdeaDetailDialog(res.data)
                                    }
                                    is AiNewsResult.Failure -> {
                                        Toast.makeText(activity, res.message, Toast.LENGTH_SHORT).show()
                                        showIdeaDetailDialog(idea)
                                    }
                                }
                            }
                        }
                    }
                })
                if (idea.url != null) {
                    actions.addView(makeBtn("TradingView ↗", BLUE_LOW, BG_SUBCARD, "#2B405E", heightDp = 30).apply {
                        textSize = 10.5f
                        setOnClickListener { openSafeUrl(idea.url) }
                    })
                }
                card.addView(actions)
                listContainer.addView(card)
            }

            renderNewsSection = { customStatus, fg, bg, stroke ->
                listContainer.removeAllViews()
                val q = newsSearchQuery.trim().lowercase(Locale.US)
                when (activeNewsSection) {
                    NewsSection.INVESTING, NewsSection.ANALYSIS -> {
                        val isAn = activeNewsSection == NewsSection.ANALYSIS
                        val src = if (isAn) cachedInvAnalysis else cachedInvNews
                        val lastMs = if (isAn) lastInvAnalysisMs else lastInvNewsMs
                        val filtered = src.filter { s ->
                            val okBm = !newsBookmarksOnly || s.isBookmarked
                            val okCcy = MarketTextUtils.storyMatchesCurrency(s, newsCurrencyFilter)
                            val okQ = q.isEmpty() || s.headline.lowercase(Locale.US).contains(q) ||
                                s.summary.orEmpty().lowercase(Locale.US).contains(q) ||
                                s.source.orEmpty().lowercase(Locale.US).contains(q) ||
                                s.author.orEmpty().lowercase(Locale.US).contains(q)
                            okBm && okCcy && okQ
                        }
                        val hasKey = repo.keyStore.hasKey(ProviderKeyType.APIHUB_INVESTING)
                        when {
                            customStatus != null -> setStatus(customStatus, fg, bg, stroke)
                            !initialLoadDone -> setStatus("Loading cached ${if (isAn) "analysis" else "news"}…", TEXT_MUTED, BG_SUBCARD, STROKE)
                            !hasKey && src.isEmpty() -> {
                                setStatus("Investing.com key not configured. Add it in AI Settings.", AMBER_MED, WARN_BG, "#59451F")
                                listContainer.addView(makeBtn("Configure Keys", ACCENT_DARK, ACCENT, ACCENT, bold = true, heightDp = 36).apply {
                                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply { bottomMargin = dp(8) }
                                    setOnClickListener { openKeysSettings() }
                                })
                            }
                            src.isEmpty() -> setStatus("No cached Investing.com ${if (isAn) "analysis" else "news"} yet. Tap Refresh.", TEXT_MUTED, BG_SUBCARD, STROKE)
                            else -> {
                                val age = formatRelativeAge(lastMs)?.let { " · Updated $it" }.orEmpty()
                                setStatus("Showing ${filtered.size} of ${src.size} cached items$age", TEXT_MUTED, BG_SUBCARD, STROKE)
                            }
                        }
                        for (s in filtered) renderStoryCard(s, isTv = false)
                    }

                    NewsSection.TV_NEWS -> {
                        val tvSym = currentTvSymbol()
                        val hasKey = repo.keyStore.hasKey(ProviderKeyType.APIHUB_TRADINGVIEW)
                        val filtered = cachedTvNews.filter { s ->
                            q.isEmpty() || s.headline.lowercase(Locale.US).contains(q) || s.source.orEmpty().lowercase(Locale.US).contains(q)
                        }
                        when {
                            customStatus != null -> setStatus(customStatus, fg, bg, stroke)
                            tvSym == null -> setStatus("Unsupported symbol for TradingView (${currentActiveDccSymbol() ?: "none"}). No credits used.", AMBER_MED, WARN_BG, "#59451F")
                            !hasKey && cachedTvNews.isEmpty() -> {
                                setStatus("TradingView key not configured. Add it in AI Settings.", AMBER_MED, WARN_BG, "#59451F")
                                listContainer.addView(makeBtn("Configure Keys", ACCENT_DARK, ACCENT, ACCENT, bold = true, heightDp = 36).apply {
                                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply { bottomMargin = dp(8) }
                                    setOnClickListener { openKeysSettings() }
                                })
                            }
                            cachedTvNews.isEmpty() -> setStatus("No cached TradingView news for $tvSym yet.", TEXT_MUTED, BG_SUBCARD, STROKE)
                            else -> {
                                val age = formatRelativeAge(lastTvNewsMs)?.let { " · Updated $it" }.orEmpty()
                                setStatus("$tvSym · ${filtered.size} news items$age", TEXT_MUTED, BG_SUBCARD, STROKE)
                            }
                        }
                        for (s in filtered) renderStoryCard(s, isTv = true)
                    }

                    NewsSection.IDEAS -> {
                        val tvSym = currentTvSymbol()
                        val hasKey = repo.keyStore.hasKey(ProviderKeyType.APIHUB_TRADINGVIEW)
                        val filtered = cachedTvIdeas.filter { idea ->
                            q.isEmpty() || idea.title.lowercase(Locale.US).contains(q) ||
                                idea.description.orEmpty().lowercase(Locale.US).contains(q) ||
                                idea.author.orEmpty().lowercase(Locale.US).contains(q)
                        }
                        when {
                            customStatus != null -> setStatus(customStatus, fg, bg, stroke)
                            tvSym == null -> setStatus("Unsupported symbol for TradingView (${currentActiveDccSymbol() ?: "none"}). No credits used.", AMBER_MED, WARN_BG, "#59451F")
                            !hasKey && cachedTvIdeas.isEmpty() -> {
                                setStatus("TradingView key not configured. Add it in AI Settings.", AMBER_MED, WARN_BG, "#59451F")
                                listContainer.addView(makeBtn("Configure Keys", ACCENT_DARK, ACCENT, ACCENT, bold = true, heightDp = 36).apply {
                                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply { bottomMargin = dp(8) }
                                    setOnClickListener { openKeysSettings() }
                                })
                            }
                            cachedTvIdeas.isEmpty() -> setStatus("No cached TradingView ideas for $tvSym yet.", TEXT_MUTED, BG_SUBCARD, STROKE)
                            else -> {
                                val age = formatRelativeAge(lastTvIdeasMs)?.let { " · Updated $it" }.orEmpty()
                                setStatus("$tvSym · ${filtered.size} community ideas$age", TEXT_MUTED, BG_SUBCARD, STROKE)
                            }
                        }
                        for (idea in filtered) renderIdeaCard(idea)
                    }
                }
            }

            // Hybrid auto-fetch for TradingView sections: ONLY when user opens TV News or Ideas
            // AND cache is missing or stale AND not already failed this session.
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
                                val last = repo.getLastTvNewsFetchMs(tvSym)
                                val cached = repo.getCachedTradingViewNews(tvSym)
                                cachedTvNews = cached; lastTvNewsMs = last
                                if (cached.isNotEmpty() && (System.currentTimeMillis() - last) < 30L * 60_000L) {
                                    if (activeNewsSection == sec) renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                                    return@launch
                                }
                                if (activeNewsSection == sec) renderNewsSection("Loading TradingView news for $tvSym…", ACCENT, "#221F17", "#52462A")
                                val res = repo.loadOrFetchTradingViewNews(dccSym, force = false)
                                updateHeaderChips()
                                if (activeNewsSection != sec) return@launch
                                when (res) {
                                    is AiNewsResult.Success -> {
                                        cachedTvNews = res.data; lastTvNewsMs = repo.getLastTvNewsFetchMs(tvSym)
                                        renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                                    }
                                    is AiNewsResult.Failure -> {
                                        failedTvAutoKeys.add(failKey)
                                        renderNewsSection(res.message, BEAR_RED, ERR_BG, "#5E2A30")
                                    }
                                }
                            } else {
                                val last = repo.getLastTvIdeasFetchMs(tvSym)
                                val cached = repo.getCachedTradingViewIdeas(tvSym)
                                cachedTvIdeas = cached; lastTvIdeasMs = last
                                if (cached.isNotEmpty() && (System.currentTimeMillis() - last) < 60L * 60_000L) {
                                    if (activeNewsSection == sec) renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                                    return@launch
                                }
                                if (activeNewsSection == sec) renderNewsSection("Loading TradingView ideas for $tvSym…", ACCENT, "#221F17", "#52462A")
                                val res = repo.loadOrFetchTradingViewIdeas(dccSym, force = false)
                                updateHeaderChips()
                                if (activeNewsSection != sec) return@launch
                                when (res) {
                                    is AiNewsResult.Success -> {
                                        cachedTvIdeas = res.data; lastTvIdeasMs = repo.getLastTvIdeasFetchMs(tvSym)
                                        renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                                    }
                                    is AiNewsResult.Failure -> {
                                        failedTvAutoKeys.add(failKey)
                                        renderNewsSection(res.message, BEAR_RED, ERR_BG, "#5E2A30")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            bmBtn.setOnClickListener {
                newsBookmarksOnly = !newsBookmarksOnly
                syncFilterChips()
                renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE)
            }
            refreshBtn.setOnClickListener {
                val sec = activeNewsSection
                refreshBtn.isEnabled = false; refreshBtn.text = "…"
                scope.launch {
                    val msgAndRes = when (sec) {
                        NewsSection.INVESTING -> {
                            setStatus("Refreshing news from Investing.com…", ACCENT, "#221F17", "#52462A")
                            val r = repo.refreshInvestingNews(force = true)
                            if (r is AiNewsResult.Success) { cachedInvNews = r.data; lastInvNewsMs = repo.getLastInvestingNewsFetchMs() }
                            r
                        }
                        NewsSection.ANALYSIS -> {
                            setStatus("Refreshing analysis from Investing.com…", ACCENT, "#221F17", "#52462A")
                            val r = repo.refreshInvestingAnalysis(force = true)
                            if (r is AiNewsResult.Success) { cachedInvAnalysis = r.data; lastInvAnalysisMs = repo.getLastInvestingAnalysisFetchMs() }
                            r
                        }
                        NewsSection.TV_NEWS -> {
                            val tvSym = currentTvSymbol()
                            if (tvSym != null) failedTvAutoKeys.remove("TV_NEWS:$tvSym")
                            setStatus("Refreshing TradingView news…", ACCENT, "#221F17", "#52462A")
                            val r = repo.loadOrFetchTradingViewNews(currentActiveDccSymbol(), force = true)
                            if (r is AiNewsResult.Success && tvSym != null) { cachedTvNews = r.data; lastTvNewsMs = repo.getLastTvNewsFetchMs(tvSym) }
                            r
                        }
                        NewsSection.IDEAS -> {
                            val tvSym = currentTvSymbol()
                            if (tvSym != null) failedTvAutoKeys.remove("IDEAS:$tvSym")
                            setStatus("Refreshing TradingView ideas…", ACCENT, "#221F17", "#52462A")
                            val r = repo.loadOrFetchTradingViewIdeas(currentActiveDccSymbol(), force = true)
                            if (r is AiNewsResult.Success && tvSym != null) { cachedTvIdeas = r.data; lastTvIdeasMs = repo.getLastTvIdeasFetchMs(tvSym) }
                            r
                        }
                    }
                    refreshBtn.isEnabled = true; refreshBtn.text = "Refresh"
                    updateHeaderChips()
                    syncFilterChips()
                    when (msgAndRes) {
                        is AiNewsResult.Success -> renderNewsSection("Updated from ${if (sec == NewsSection.TV_NEWS || sec == NewsSection.IDEAS) "TradingView" else "Investing.com"}.", BULL_GREEN, OK_BG, "#1D4A3C")
                        is AiNewsResult.Failure -> renderNewsSection(msgAndRes.message, BEAR_RED, ERR_BG, "#5E2A30")
                    }
                }
            }
            activeNewsRender = renderNewsSection
            activeNewsSyncChips = syncFilterChips
            renderNewsSection(null, TEXT_MUTED, BG_SUBCARD, STROKE)
            if (activeNewsSection == NewsSection.TV_NEWS || activeNewsSection == NewsSection.IDEAS) {
                maybeAutoFetchTv()
            }
            return wrap
        }

        // ---------- TAB 2: ECONOMIC CALENDAR (Investing.com, Low/Medium/High only) ----------
        fun buildCalendarTab(): View {
            val wrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            val today = MarketTextUtils.todayIstDateString()
            lateinit var renderCalendar: (String?, String, String, String) -> Unit
            lateinit var syncCalCcyChips: () -> Unit
            var calAutoFetchWeekKey: String? = null

            val topRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            val jumpTodayBtn = makeBtn("↩ Today", ACCENT, "#221F17", "#52462A", bold = true, heightDp = 30).apply {
                textSize = 10f
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply { rightMargin = dp(6) }
                visibility = if (calDateStr == today) View.GONE else View.VISIBLE
            }
            val dateLabelTv = TextView(activity).apply {
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(TEXT_PRIMARY))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val refreshBtn = makeBtn("Refresh", ACCENT_DARK, ACCENT, ACCENT, bold = true, heightDp = 32)
            val weekStripRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }

            lateinit var navigateToDate: (String) -> Unit
            val dayFmt = java.time.format.DateTimeFormatter.ofPattern("EEE, dd MMM", Locale.US)
            val shortDayFmt = java.time.format.DateTimeFormatter.ofPattern("EEE", Locale.US)

            fun syncDateHeader() {
                val selectedLd = try { LocalDate.parse(calDateStr) } catch (_: Exception) { LocalDate.parse(today) }
                val isToday = calDateStr == today
                dateLabelTv.text = if (isToday) {
                    "${selectedLd.format(dayFmt)} (Today)\nAsia/Kolkata (IST)"
                } else {
                    "${selectedLd.format(dayFmt)}\nAsia/Kolkata (IST)"
                }
                jumpTodayBtn.visibility = if (isToday) View.GONE else View.VISIBLE

                // Option B: 7-day horizontal Monday..Sunday IST strip
                weekStripRow.removeAllViews()
                val (weekStartStr, _) = MarketTextUtils.weekRangeIst(calDateStr)
                val monday = try { LocalDate.parse(weekStartStr) } catch (_: Exception) { selectedLd }
                for (offset in 0L..6L) {
                    val d = monday.plusDays(offset)
                    val dStr = d.toString()
                    val isSel = dStr == calDateStr
                    val isDtoday = dStr == today
                    val cell = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER
                        background = rippleRounded(
                            if (isSel) ACCENT else BG_CARD,
                            9,
                            when {
                                isSel -> ACCENT
                                isDtoday -> "#8C7644"
                                else -> STROKE
                            }
                        )
                        setPadding(dp(2), dp(6), dp(2), dp(5))
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (offset < 6L) rightMargin = dp(4)
                        }
                        setOnClickListener { navigateToDate(dStr) }
                    }
                    cell.addView(TextView(activity).apply {
                        text = d.format(shortDayFmt)
                        textSize = 9.5f
                        setTypeface(null, if (isSel || isDtoday) Typeface.BOLD else Typeface.NORMAL)
                        setTextColor(Color.parseColor(when {
                            isSel -> ACCENT_DARK
                            isDtoday -> ACCENT
                            else -> TEXT_MUTED
                        }))
                        gravity = Gravity.CENTER
                    })
                    cell.addView(TextView(activity).apply {
                        text = d.dayOfMonth.toString() + if (isDtoday && !isSel) " •" else ""
                        textSize = 11.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor(when {
                            isSel -> ACCENT_DARK
                            isDtoday -> ACCENT
                            else -> TEXT_PRIMARY
                        }))
                        gravity = Gravity.CENTER
                    })
                    weekStripRow.addView(cell)
                }
            }

            navigateToDate = { targetDate ->
                calDateStr = targetDate
                syncDateHeader()
                scope.launch {
                    val events = repo.getCachedCalendarForDate(targetDate)
                    val fetchMs = repo.getCachedCalendarFetchMs(targetDate)
                    if (calDateStr != targetDate) return@launch
                    cachedCalendar = events; lastCalFetchMs = fetchMs
                    syncCalCcyChips()
                    val (weekStart, weekEnd) = MarketTextUtils.weekRangeIst(targetDate)
                    val hasKey = repo.keyStore.hasKey(ProviderKeyType.APIHUB_INVESTING)
                    if (fetchMs == 0L && hasKey && calAutoFetchWeekKey != weekStart && !failedAutoFetchWeeks.contains(weekStart)) {
                        calAutoFetchWeekKey = weekStart
                        renderCalendar("Fetching week ($weekStart to $weekEnd) from Investing.com…", ACCENT, "#221F17", "#52462A")
                        val res = repo.refreshCalendarForDate(targetDate, force = false)
                        if (calAutoFetchWeekKey == weekStart) calAutoFetchWeekKey = null
                        updateHeaderChips()
                        if (calDateStr != targetDate) return@launch
                        when (res) {
                            is AiNewsResult.Success -> {
                                failedAutoFetchWeeks.remove(weekStart)
                                cachedCalendar = res.data; lastCalFetchMs = repo.getCachedCalendarFetchMs(targetDate)
                                syncCalCcyChips()
                                renderCalendar(if (res.fromCache) null else "Loaded week ($weekStart to $weekEnd) · ${res.data.size} events.", BULL_GREEN, OK_BG, "#1D4A3C")
                            }
                            is AiNewsResult.Failure -> {
                                failedAutoFetchWeeks.add(weekStart)
                                renderCalendar(res.message, BEAR_RED, ERR_BG, "#5E2A30")
                            }
                        }
                    } else {
                        renderCalendar(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                    }
                }
            }

            fun shiftDate(deltaDays: Long) {
                val base = try { LocalDate.parse(calDateStr) } catch (_: Exception) { LocalDate.parse(today) }
                navigateToDate(base.plusDays(deltaDays).toString())
            }

            topRow.addView(makeBtn("◀", TEXT_PRIMARY, BG_CARD, STROKE, heightDp = 32).apply {
                contentDescription = "Previous week"
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply { rightMargin = dp(6) }
                setOnClickListener { shiftDate(-7) }
            })
            topRow.addView(dateLabelTv)
            jumpTodayBtn.setOnClickListener { navigateToDate(today) }
            topRow.addView(jumpTodayBtn)
            topRow.addView(makeBtn("▶", TEXT_PRIMARY, BG_CARD, STROKE, heightDp = 32).apply {
                contentDescription = "Next week"
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply { rightMargin = dp(6) }
                setOnClickListener { shiftDate(7) }
            })
            topRow.addView(refreshBtn)
            wrap.addView(topRow)
            wrap.addView(weekStripRow)
            syncDateHeader()

            val searchRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(7) }
            }
            searchRow.addView(buildSearchBox("Search event name, country, currency…", calSearchQuery) { q ->
                calSearchQuery = q
                renderCalendar(null, TEXT_MUTED, BG_SUBCARD, STROKE)
            })
            wrap.addView(searchRow)

            // Impact chips: Low, Medium, High ONLY
            val impactRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val impactBtns = LinkedHashMap<CalendarImpact, Button>()
            val primaryImpacts = listOf(CalendarImpact.HIGH, CalendarImpact.MEDIUM, CalendarImpact.LOW)
            fun syncCalImpactChips() {
                for ((imp, b) in impactBtns) {
                    val enabled = calEnabledImpacts.contains(imp)
                    val col = impactColor(imp)
                    b.setTextColor(Color.parseColor(if (enabled) ACCENT_DARK else TEXT_MUTED))
                    b.background = rippleRounded(if (enabled) col else BG_CARD, 8, col)
                    b.setTypeface(null, if (enabled) Typeface.BOLD else Typeface.NORMAL)
                }
            }
            for (imp in primaryImpacts) {
                val col = impactColor(imp)
                val b = makeBtn("${impactSymbol(imp)} ${imp.displayLabel}", TEXT_MUTED, BG_CARD, col, heightDp = 29).apply {
                    textSize = 10f
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(29)).apply { rightMargin = dp(5) }
                    setOnClickListener {
                        if (calEnabledImpacts.contains(imp)) calEnabledImpacts.remove(imp) else calEnabledImpacts.add(imp)
                        syncCalImpactChips()
                        renderCalendar(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                    }
                }
                impactBtns[imp] = b
                impactRow.addView(b)
            }
            syncCalImpactChips()
            wrap.addView(HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                setPadding(0, 0, 0, dp(6))
                addView(impactRow)
            })

            val ccyRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val calCcyBtns = LinkedHashMap<String, Button>()
            syncCalCcyChips = {
                val avail = cachedCalendar.map { it.currency }.distinct().sorted()
                if (calCurrencyFilter != "ALL" && avail.isNotEmpty() && avail.none { it.equals(calCurrencyFilter, ignoreCase = true) }) {
                    calCurrencyFilter = "ALL"
                }
                val desired = orderedCurrencyChips(avail, calCurrencyFilter)
                if (calCcyBtns.keys.toList() != desired) {
                    calCcyBtns.values.forEach { ccyRow.removeView(it) }
                    calCcyBtns.clear()
                    for (ccy in desired) {
                        val b = makeBtn(ccy, TEXT_MUTED, BG_CARD, STROKE, heightDp = 27).apply {
                            textSize = 10f
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(27)).apply { rightMargin = dp(4) }
                            setOnClickListener {
                                calCurrencyFilter = ccy
                                syncCalCcyChips()
                                renderCalendar(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                            }
                        }
                        calCcyBtns[ccy] = b
                        ccyRow.addView(b)
                    }
                }
                for ((ccy, b) in calCcyBtns) {
                    val sel = calCurrencyFilter.equals(ccy, ignoreCase = true)
                    b.setTextColor(Color.parseColor(if (sel) ACCENT_DARK else TEXT_MUTED))
                    b.background = rippleRounded(if (sel) ACCENT else BG_CARD, 8, if (sel) ACCENT else STROKE)
                    b.setTypeface(null, if (sel) Typeface.BOLD else Typeface.NORMAL)
                }
            }
            syncCalCcyChips()
            wrap.addView(HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                setPadding(0, 0, 0, dp(8))
                addView(ccyRow)
            })

            val statusTv = statusBanner("Loading cached calendar…")
            wrap.addView(statusTv)
            val listContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            wrap.addView(NestedScrollView(activity).apply {
                isNestedScrollingEnabled = true
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                addView(listContainer)
            })

            fun metricCell(label: String, value: String, valueColor: String): LinearLayout =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    background = rounded(BG_SUBCARD, 7, DIVIDER)
                    setPadding(dp(6), dp(6), dp(6), dp(6))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(2); rightMargin = dp(2) }
                    addView(TextView(activity).apply { text = label; textSize = 9.5f; setTextColor(Color.parseColor(TEXT_MUTED)) })
                    addView(TextView(activity).apply { text = value; textSize = 11.5f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor(valueColor)) })
                }

            fun addEventCard(e: CalendarEvent) {
                val col = impactColor(e.impact)
                val expanded = calExpandedIds.contains(e.eventId)
                val outer = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    background = rounded(BG_CARD, 10, if (expanded) col else STROKE)
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(7) }
                    setOnClickListener {
                        if (expanded) calExpandedIds.remove(e.eventId) else calExpandedIds.add(e.eventId)
                        renderCalendar(null, TEXT_MUTED, BG_SUBCARD, STROKE)
                    }
                }
                outer.addView(View(activity).apply {
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor(col))
                        cornerRadii = floatArrayOf(dp(10).toFloat(), dp(10).toFloat(), 0f, 0f, 0f, 0f, dp(10).toFloat(), dp(10).toFloat())
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(4), LinearLayout.LayoutParams.MATCH_PARENT)
                })
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(11), dp(9), dp(12), dp(9))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val row1 = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                row1.addView(pill(e.currency, ACCENT, "#221F17", "#52462A").apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(5) }
                })
                row1.addView(pill("${impactSymbol(e.impact)} ${e.impact.displayLabel}", col, BG_SUBCARD, col))
                row1.addView(TextView(activity).apply {
                    text = "${e.timeLabel} ${if (expanded) "▴" else "▾"}"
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
                    setPadding(0, dp(5), 0, 0)
                })
                if (expanded) {
                    val grid = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8); bottomMargin = dp(6) }
                    }
                    grid.addView(metricCell("ACTUAL", e.displayActual(), if (e.actual != null) BULL_GREEN else TEXT_MUTED))
                    grid.addView(metricCell("FORECAST", e.displayForecast(), TEXT_PRIMARY))
                    grid.addView(metricCell("PREVIOUS", e.displayPrevious(), TEXT_SECONDARY))
                    card.addView(grid)

                    val extras = buildList {
                        e.referencePeriod?.let { add("Period: $it") }
                        e.revisedPrevious?.let { add("Revised previous: $it") }
                        e.actualVsForecast?.let { add("Beat/Miss: $it") }
                        e.country?.let { add("Country: $it") }
                        e.category?.let { add("Category: $it") }
                        e.source?.let { add("Source: $it") }
                    }
                    if (extras.isNotEmpty()) {
                        card.addView(TextView(activity).apply {
                            text = extras.joinToString("\n")
                            textSize = 11f
                            setTextColor(Color.parseColor(TEXT_SECONDARY))
                            setPadding(0, 0, 0, dp(6))
                        })
                    }
                    val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                    btnRow.addView(makeBtn("Details & History", TEXT_PRIMARY, BG_SUBCARD, STROKE, heightDp = 30).apply {
                        textSize = 10.5f
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply { rightMargin = dp(6) }
                        setOnClickListener { showEventDetailHistoryDialog(e) }
                    })
                    btnRow.addView(makeBtn("Explain with AI", ACCENT, "#1F2A3C", "#3D4C63", heightDp = 30).apply {
                        textSize = 10.5f
                        setOnClickListener {
                            isEnabled = false; text = "Explaining…"
                            scope.launch {
                                val res = repo.explainEvent(e, currentChartContext())
                                isEnabled = true; text = "Explain with AI"
                                updateHeaderChips()
                                when (res) {
                                    is AiNewsResult.Success -> { cachedAnalyses = repo.getRecentAnalyses(); showAnalysisDialog(e.title, res.data) }
                                    is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    })
                    card.addView(btnRow)
                }
                outer.addView(card)
                listContainer.addView(outer)
            }

            renderCalendar = { customStatus, fg, bg, stroke ->
                syncCalImpactChips()
                listContainer.removeAllViews()
                val q = calSearchQuery.trim().lowercase(Locale.US)
                val filtered = cachedCalendar.filter { e ->
                    (calEnabledImpacts.contains(e.impact) || (e.impact == CalendarImpact.UNKNOWN && calEnabledImpacts.size == 3)) &&
                        (calCurrencyFilter == "ALL" || e.currency.equals(calCurrencyFilter, ignoreCase = true)) &&
                        (q.isEmpty() || e.title.lowercase(Locale.US).contains(q) ||
                            e.currency.lowercase(Locale.US).contains(q) ||
                            e.country.orEmpty().lowercase(Locale.US).contains(q))
                }
                val hasKey = repo.keyStore.hasKey(ProviderKeyType.APIHUB_INVESTING)
                when {
                    customStatus != null -> {
                        statusTv.text = customStatus
                        statusTv.setTextColor(Color.parseColor(fg))
                        statusTv.background = rounded(bg, 9, stroke)
                    }
                    !initialLoadDone -> statusTv.text = "Loading cached events…"
                    !hasKey && cachedCalendar.isEmpty() -> {
                        statusTv.text = "Investing.com key not configured. Add it in AI Settings."
                        statusTv.setTextColor(Color.parseColor(AMBER_MED))
                        statusTv.background = rounded(WARN_BG, 9, "#59451F")
                        listContainer.addView(makeBtn("Configure Keys", ACCENT_DARK, ACCENT, ACCENT, bold = true, heightDp = 36).apply {
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply { bottomMargin = dp(8) }
                            setOnClickListener { openKeysSettings() }
                        })
                    }
                    cachedCalendar.isEmpty() -> {
                        val ageStr = formatRelativeAge(lastCalFetchMs)?.let { " (Checked $it)" }.orEmpty()
                        statusTv.text = "No cached events for $calDateStr$ageStr."
                        statusTv.setTextColor(Color.parseColor(TEXT_MUTED))
                        statusTv.background = rounded(BG_SUBCARD, 9, STROKE)
                    }
                    else -> {
                        val ageStr = formatRelativeAge(lastCalFetchMs)?.let { " · Updated $it" }.orEmpty()
                        statusTv.text = "Showing ${filtered.size} of ${cachedCalendar.size} events ($calDateStr · IST)$ageStr"
                        statusTv.setTextColor(Color.parseColor(TEXT_MUTED))
                        statusTv.background = rounded(BG_SUBCARD, 9, STROKE)
                    }
                }
                for (e in filtered) addEventCard(e)
            }

            refreshBtn.setOnClickListener {
                val requestedDate = calDateStr
                val (weekStart, weekEnd) = MarketTextUtils.weekRangeIst(requestedDate)
                refreshBtn.isEnabled = false; refreshBtn.text = "…"
                statusTv.text = "Refreshing week ($weekStart to $weekEnd) from Investing.com…"
                scope.launch {
                    val res = repo.refreshCalendarForDate(requestedDate, force = true)
                    refreshBtn.isEnabled = true; refreshBtn.text = "Refresh"
                    updateHeaderChips()
                    if (calDateStr != requestedDate) return@launch
                    when (res) {
                        is AiNewsResult.Success -> {
                            failedAutoFetchWeeks.remove(weekStart)
                            cachedCalendar = res.data; lastCalFetchMs = repo.getCachedCalendarFetchMs(requestedDate)
                            syncCalCcyChips()
                            renderCalendar("Week cached ($weekStart to $weekEnd) · ${res.data.size} events.", BULL_GREEN, OK_BG, "#1D4A3C")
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
            val wrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            val topBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
            }
            topBar.addView(TextView(activity).apply {
                text = "AI Insights"
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(TEXT_PRIMARY))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            topBar.addView(pill("Snap: ${ChartSnapshotConfig.displayLabel(repo.chartSnapshotTimeframe)}", ACCENT, "#221F17", "#52462A").apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) }
            })
            val clearInsightsBtn = makeBtn("Clear", BEAR_RED, "#241920", "#4A2A31", heightDp = 34).apply {
                textSize = 10.5f
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)).apply { rightMargin = dp(6) }
            }
            val analyzeBtn = makeBtn("Analyze Chart", ACCENT_DARK, ACCENT, ACCENT, bold = true, heightDp = 34)
            topBar.addView(clearInsightsBtn)
            topBar.addView(analyzeBtn)
            wrap.addView(topBar)

            val statusTv = statusBanner("").apply { visibility = View.GONE }
            wrap.addView(statusTv)
            val listContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            wrap.addView(NestedScrollView(activity).apply {
                isNestedScrollingEnabled = true
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                addView(listContainer)
            })

            fun renderInsights() {
                clearInsightsBtn.visibility = if (cachedAnalyses.isNotEmpty()) View.VISIBLE else View.GONE
                listContainer.removeAllViews()
                if (!initialLoadDone) { listContainer.addView(statusBanner("Loading saved analyses…")); return }
                if (cachedAnalyses.isEmpty()) { listContainer.addView(statusBanner("No saved analyses yet.")); return }
                for (a in cachedAnalyses) {
                    val label = when {
                        a.targetType == "event" -> "Calendar Event Explanation"
                        a.targetType == "story" && a.analysisType == "story_summary" -> "News Quick TL;DR"
                        a.targetType == "story" -> "News Detailed Analysis"
                        else -> "Active Chart Insight"
                    }
                    listContainer.addView(analysisCard(a, label, onDelete = {
                        showSafeAlert(
                            AlertDialog.Builder(activity)
                                .setTitle("Delete this insight?")
                                .setMessage("Removes only this saved analysis.")
                                .setPositiveButton("Delete") { _, _ ->
                                    scope.launch {
                                        repo.deleteAnalysis(a.analysisId)
                                        cachedAnalyses = cachedAnalyses.filterNot { it.analysisId == a.analysisId }
                                        renderInsights()
                                    }
                                }
                                .setNegativeButton("Cancel", null)
                        )
                    }))
                }
            }

            fun syncInsightButtons() {
                analyzeBtn.isEnabled = !insightsInFlight
                analyzeBtn.text = if (insightsInFlight) "Analyzing…" else "Analyze Chart"
            }

            clearInsightsBtn.setOnClickListener {
                showSafeAlert(
                    AlertDialog.Builder(activity)
                        .setTitle("Clear saved insights?")
                        .setMessage("Deletes saved analyses. News, calendar, ideas, chat history, and API keys are preserved.")
                        .setPositiveButton("Clear") { _, _ ->
                            insightsJob?.cancel(); insightsJob = null; insightsInFlight = false; syncInsightButtons()
                            scope.launch {
                                repo.clearAllAnalyses(); cachedAnalyses = emptyList()
                                statusTv.visibility = View.VISIBLE; statusTv.text = "Saved insights cleared."
                                renderInsights()
                            }
                        }
                        .setNegativeButton("Cancel", null)
                )
            }
            syncInsightButtons()
            analyzeBtn.setOnClickListener {
                if (insightsInFlight) return@setOnClickListener
                insightsInFlight = true; syncInsightButtons()
                statusTv.visibility = View.VISIBLE
                statusTv.text = "Analyzing active chart via ${repo.getActiveModelIdDisplay()}…"
                statusTv.setTextColor(Color.parseColor(ACCENT)); statusTv.background = rounded("#221F17", 9, "#52462A")
                insightsJob = scope.launch {
                    val res = try { repo.analyzeLatestOverview(currentChartContext(), currentChartSnapshot()) } finally {
                        insightsJob = null; insightsInFlight = false; syncInsightButtons()
                    }
                    updateHeaderChips()
                    when (res) {
                        is AiNewsResult.Success -> {
                            cachedAnalyses = repo.getRecentAnalyses()
                            statusTv.text = if (res.fromCache) "Loaded from cache." else "Chart insight complete via ${res.data.displayModel()}."
                            statusTv.setTextColor(Color.parseColor(BULL_GREEN)); statusTv.background = rounded(OK_BG, 9, "#1D4A3C")
                            if (activeTab == Tab.INSIGHTS) renderInsights()
                        }
                        is AiNewsResult.Failure -> {
                            statusTv.text = res.message
                            statusTv.setTextColor(Color.parseColor(BEAR_RED)); statusTv.background = rounded(ERR_BG, 9, "#5E2A30")
                        }
                    }
                }
            }
            renderInsights()
            return wrap
        }

        // ---------- TAB 4: ASSISTANT ----------
        fun buildAssistantTab(): View {
            val wrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            val topBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
            }
            val newChatBtn = makeBtn("+ New", ACCENT, "#1F2A3C", "#3D4C63", heightDp = 30).apply {
                textSize = 10.5f; layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply { rightMargin = dp(5) }
            }
            val histBtn = makeBtn("History", TEXT_PRIMARY, BG_CARD, STROKE, heightDp = 30).apply {
                textSize = 10.5f; layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply { rightMargin = dp(5) }
            }
            val clearBtn = makeBtn("Clear", BEAR_RED, "#241920", "#4A2A31", heightDp = 30).apply {
                textSize = 10.5f; layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30))
            }
            topBar.addView(newChatBtn); topBar.addView(histBtn); topBar.addView(clearBtn)
            topBar.addView(TextView(activity).apply {
                text = "Snap: ${ChartSnapshotConfig.displayLabel(repo.chartSnapshotTimeframe)} · ${repo.getActiveModelIdDisplay()}"
                textSize = 10f; setTextColor(Color.parseColor(TEXT_MUTED))
                gravity = Gravity.END; maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(6) }
            })
            wrap.addView(topBar)

            val msgList = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val scroll = NestedScrollView(activity).apply {
                isNestedScrollingEnabled = true
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                addView(msgList)
            }
            activeChatScroll = scroll
            wrap.addView(scroll)

            val inputEt = EditText(activity).apply {
                hint = "Ask about your chart, indicators, or news…"
                setHintTextColor(Color.parseColor("#5C6A80")); setTextColor(Color.parseColor(TEXT_PRIMARY))
                textSize = 12.5f
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                setHorizontallyScrolling(false); maxLines = 3
                imeOptions = EditorInfo.IME_ACTION_SEND
                background = rounded(BG_INPUT, 10, STROKE)
                setPadding(dp(12), dp(9), dp(12), dp(9))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) }
            }
            val sendBtn = makeBtn("Send", ACCENT_DARK, ACCENT, ACCENT, bold = true, heightDp = 40)
            wrap.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM
                setPadding(0, dp(8), 0, 0)
                addView(inputEt); addView(sendBtn)
            })

            fun renderMessages(banner: String? = null, fg: String = TEXT_MUTED, bg: String = BG_SUBCARD, stroke: String = STROKE) {
                newChatBtn.visibility = if (activeMessages.isNotEmpty() && !assistantInFlight) View.VISIBLE else View.GONE
                msgList.removeAllViews()
                if (banner != null) msgList.addView(statusBanner(banner, fg, bg, stroke))
                val showPending = assistantInFlight && pendingAssistantQuestion != null &&
                    (inFlightConvId == null || activeConv?.conversationId == inFlightConvId)
                if (activeMessages.isEmpty() && !showPending) {
                    if (!repo.keyStore.hasKey(ProviderKeyType.GEMINI)) {
                        msgList.addView(statusBanner("Google Gemini API key not configured. Add it in AI Settings.", AMBER_MED, WARN_BG, "#59451F"))
                        msgList.addView(makeBtn("Configure Keys", ACCENT_DARK, ACCENT, ACCENT, bold = true, heightDp = 36).apply {
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36))
                            setOnClickListener { openKeysSettings() }
                        })
                    } else {
                        msgList.addView(statusBanner("Grounded in your active 24h chart snapshot plus cached Investing.com & TradingView news and upcoming calendar events."))
                    }
                    return
                }
                for (m in activeMessages) {
                    val isUser = m.role == "user"
                    val bubble = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = rounded(if (isUser) "#22324A" else BG_CARD, 12, if (isUser) "#3A5070" else STROKE)
                        setPadding(dp(12), dp(9), dp(12), dp(9))
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(8)
                            if (isUser) leftMargin = dp(32) else rightMargin = dp(18)
                        }
                    }
                    bubble.addView(TextView(activity).apply {
                        text = if (isUser) "You" else "Gemini" + (m.modelId?.let { " · $it" } ?: "")
                        textSize = 10f; setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor(if (isUser) ACCENT else TEXT_MUTED))
                    })
                    bubble.addView(TextView(activity).apply {
                        text = if (isUser) m.content else formatAiText(m.content)
                        textSize = 12.5f; setTextColor(Color.parseColor(TEXT_PRIMARY))
                        setLineSpacing(dp(2).toFloat(), 1f); setPadding(0, dp(3), 0, 0); setTextIsSelectable(true)
                    })
                    if (!isUser) {
                        bubble.addView(makeBtn("Copy", TEXT_MUTED, BG_SUBCARD, STROKE, heightDp = 26).apply {
                            textSize = 10f
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(26)).apply { topMargin = dp(5); gravity = Gravity.END }
                            setOnClickListener { copyText("Assistant Reply", m.content) }
                        })
                    }
                    msgList.addView(bubble)
                }
                if (showPending) {
                    msgList.addView(statusBanner("You: $pendingAssistantQuestion\n(Waiting for reply…)", ACCENT, "#1E2C42", "#3A5070"))
                }
                scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
            }

            fun syncSend() { sendBtn.isEnabled = !assistantInFlight; sendBtn.text = if (assistantInFlight) "…" else "Send" }
            newChatBtn.setOnClickListener {
                if (assistantInFlight) return@setOnClickListener
                activeConv = null; activeMessages = emptyList(); pendingAssistantQuestion = null; inFlightConvId = null
                renderMessages("Ready for a new conversation.", BULL_GREEN, OK_BG, "#1D4A3C")
            }
            histBtn.setOnClickListener {
                scope.launch {
                    conversations = repo.getConversations()
                    if (conversations.isEmpty()) { Toast.makeText(activity, "No previous conversations yet.", Toast.LENGTH_SHORT).show(); return@launch }
                    val labels = conversations.map { "${it.title} · ${MarketTextUtils.formatIstDateTime(it.updatedAtMs)}" }.toTypedArray()
                    showSafeAlert(AlertDialog.Builder(activity).setTitle("Conversation History").setItems(labels) { _, which ->
                        val picked = conversations[which]
                        scope.launch { activeConv = picked; activeMessages = repo.getMessages(picked.conversationId); renderMessages() }
                    }.setNegativeButton("Close", null))
                }
            }
            clearBtn.setOnClickListener {
                showSafeAlert(AlertDialog.Builder(activity).setTitle("Clear chat history?").setMessage("Deletes local conversations only.").setPositiveButton("Clear") { _, _ ->
                    assistantJob?.cancel(); assistantJob = null; assistantInFlight = false; inFlightConvId = null; pendingAssistantQuestion = null
                    scope.launch {
                        repo.clearAllConversations(); conversations = emptyList(); activeConv = null; activeMessages = emptyList()
                        syncSend(); renderMessages("Chat history cleared.")
                    }
                }.setNegativeButton("Cancel", null))
            }
            sendBtn.setOnClickListener {
                if (assistantInFlight) return@setOnClickListener
                val q = inputEt.text.toString().trim()
                if (q.isEmpty()) return@setOnClickListener
                assistantInFlight = true; pendingAssistantQuestion = q; syncSend(); inputEt.setText("")
                renderMessages("Waiting for Google Gemini (${repo.getActiveModelIdDisplay()})…", ACCENT, "#221F17", "#52462A")
                assistantJob = scope.launch {
                    val existingConv = activeConv
                    val nowTs = System.currentTimeMillis()
                    val ctx = currentChartContext()
                    val conv = existingConv ?: AiChatConversation(UUID.randomUUID().toString(), "New Chat", nowTs, nowTs, ctx?.symbol, ctx?.timeframe).also { activeConv = it }
                    val targetId = conv.conversationId; inFlightConvId = targetId
                    val res = repo.sendAssistantMessage(conv, q, ctx, currentChartSnapshot(), persistConversationIfMissing = existingConv == null)
                    assistantJob = null; assistantInFlight = false; pendingAssistantQuestion = null; inFlightConvId = null; syncSend(); updateHeaderChips()
                    val same = activeConv?.conversationId == targetId
                    if (same) activeMessages = repo.getMessages(targetId)
                    when (res) {
                        is AiNewsResult.Success -> { conversations = repo.getConversations(); if (same && activeTab == Tab.ASSISTANT) renderMessages() }
                        is AiNewsResult.Failure -> {
                            if (existingConv == null && same && activeMessages.isEmpty()) activeConv = null
                            if (same && activeTab == Tab.ASSISTANT) {
                                if (inputEt.text.isNullOrBlank()) { inputEt.setText(q); inputEt.setSelection(q.length) }
                                renderMessages(res.message, BEAR_RED, ERR_BG, "#5E2A30")
                            }
                        }
                    }
                }
            }
            inputEt.setOnEditorActionListener { _, actionId, _ -> if (actionId == EditorInfo.IME_ACTION_SEND) { sendBtn.performClick(); true } else false }
            syncSend(); renderMessages()
            return wrap
        }

        renderActiveTab = {
            if (activeTab != Tab.ASSISTANT) hideKeyboard()
            updateTabStyles(); updateHeaderChips()
            activeChatScroll = null; activeNewsRender = null; activeNewsSyncChips = null
            contentHost.removeAllViews()
            val view = when (activeTab) {
                Tab.NEWS -> buildNewsTab()
                Tab.CALENDAR -> buildCalendarTab()
                Tab.INSIGHTS -> buildInsightsTab()
                Tab.ASSISTANT -> buildAssistantTab()
            }
            contentHost.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }

        for (tab in Tab.values()) {
            val tv = TextView(activity).apply {
                text = tab.label; textSize = 11.5f; gravity = Gravity.CENTER
                setPadding(dp(13), dp(6), dp(13), dp(6))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(31)).apply { rightMargin = dp(6) }
                setOnClickListener { activeTab = tab; renderActiveTab() }
            }
            tabButtons[tab] = tv; tabBar.addView(tv)
        }

        openKeysSettings = {
            var ref: Dialog? = null
            val sd = AiProviderSettingsDialog.show(
                activity = activity,
                repo = repo,
                activeSymbolProvider = { currentActiveDccSymbol() },
                onDismissed = { ref?.let { childDialogs.remove(it) } },
                onChanged = {
                    failedAutoFetchWeeks.clear(); failedTvAutoKeys.clear(); updateHeaderChips()
                    scope.launch {
                        cachedInvNews = repo.getCachedInvestingNews()
                        lastInvNewsMs = repo.getLastInvestingNewsFetchMs()
                        cachedInvAnalysis = repo.getCachedInvestingAnalysis()
                        lastInvAnalysisMs = repo.getLastInvestingAnalysisFetchMs()
                        currentTvSymbol()?.let { sym ->
                            cachedTvNews = repo.getCachedTradingViewNews(sym)
                            lastTvNewsMs = repo.getLastTvNewsFetchMs(sym)
                            cachedTvIdeas = repo.getCachedTradingViewIdeas(sym)
                            lastTvIdeasMs = repo.getLastTvIdeasFetchMs(sym)
                        }
                        cachedCalendar = repo.getCachedCalendarForDate(calDateStr)
                        lastCalFetchMs = repo.getCachedCalendarFetchMs(calDateStr)
                        cachedAnalyses = repo.getRecentAnalyses()
                        renderActiveTab()
                    }
                }
            )
            if (sd != null) { ref = sd; childDialogs.add(sd) }
        }
        settingsBtn.setOnClickListener { openKeysSettings() }

        dialog.setContentView(root)
        dialog.window?.let { win ->
            WindowCompat.setDecorFitsSystemWindows(win, false)
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            WindowCompat.getInsetsController(win, win.decorView).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        }
        dialog.setOnShowListener {
            val container = dialog.findViewById<View>(com.google.android.material.R.id.container)
            val coordinator = dialog.findViewById<View>(com.google.android.material.R.id.coordinator)
            val sheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            container?.apply { fitsSystemWindows = false; setPadding(0, 0, 0, 0) }
            coordinator?.apply { fitsSystemWindows = false; setPadding(0, 0, 0, 0) }
            if (sheet != null) {
                sheet.fitsSystemWindows = false
                sheet.setBackgroundColor(Color.parseColor(BG_SHEET))
                val behavior = BottomSheetBehavior.from(sheet).apply {
                    state = BottomSheetBehavior.STATE_EXPANDED; skipCollapsed = true; isDraggable = false
                }
                sheet.translationY = 0f
                val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop
                fun attachHeaderDrag(target: View) {
                    var downX = 0f; var downY = 0f; var startY = 0f; var dragging = false; var vt: VelocityTracker? = null
                    target.setOnTouchListener { view, event ->
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                (sheet.tag as? ValueAnimator)?.cancel(); sheet.tag = null
                                downX = event.rawX; downY = event.rawY; startY = sheet.translationY; dragging = false
                                vt?.recycle(); vt = VelocityTracker.obtain().also { it.addMovement(event) }; true
                            }
                            MotionEvent.ACTION_MOVE -> {
                                vt?.addMovement(event)
                                val dx = event.rawX - downX; val dy = event.rawY - downY
                                if (!dragging && dy > touchSlop && dy > kotlin.math.abs(dx) * 1.15f) {
                                    dragging = true; view.parent?.requestDisallowInterceptTouchEvent(true)
                                }
                                if (dragging) sheet.translationY = (startY + dy).coerceAtLeast(0f); true
                            }
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                vt?.addMovement(event); vt?.computeCurrentVelocity(1000)
                                val vy = vt?.yVelocity ?: 0f; vt?.recycle(); vt = null
                                if (dragging) {
                                    val dismiss = event.actionMasked == MotionEvent.ACTION_UP && (sheet.translationY >= dp(96) || vy >= dp(900))
                                    val endY = if (dismiss) sheet.height.toFloat() else 0f
                                    (sheet.tag as? ValueAnimator)?.cancel()
                                    sheet.tag = ValueAnimator.ofFloat(sheet.translationY, endY).apply {
                                        duration = if (dismiss) 190L else 230L; interpolator = DecelerateInterpolator(1.8f)
                                        addUpdateListener { sheet.translationY = it.animatedValue as Float }
                                        if (dismiss) addListener(object : AnimatorListenerAdapter() {
                                            override fun onAnimationEnd(animation: Animator) {
                                                if (dialog.isShowing && !activity.isFinishing && !activity.isDestroyed) dialog.dismiss()
                                            }
                                        })
                                        start()
                                    }
                                } else if (event.actionMasked == MotionEvent.ACTION_UP && view.isClickable) view.performClick()
                                dragging = false; view.parent?.requestDisallowInterceptTouchEvent(false); true
                            }
                            else -> true
                        }
                    }
                }
                attachHeaderDrag(handleWrap); attachHeaderDrag(header); attachHeaderDrag(titleCol)
                var lastImeBottom = 0
                val insetTarget = container ?: sheet
                ViewCompat.setOnApplyWindowInsetsListener(insetTarget) { _, insets ->
                    val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                    val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
                    val sysTop = maxOf(insets.getInsets(WindowInsetsCompat.Type.statusBars()).top, insets.getInsets(WindowInsetsCompat.Type.displayCutout()).top)
                    val screenH = activity.resources.displayMetrics.heightPixels
                    val containerH = container?.height ?: 0
                    val hostH = if (containerH > 0) minOf(containerH, screenH) else screenH
                    val padBottom = if (imeBottom > 0) imeBottom else navBottom
                    val availH = (hostH - sysTop - padBottom).coerceAtLeast(dp(220))
                    val targetH = if (imeBottom > 0) availH else ((hostH - sysTop) * 0.92f).toInt().coerceAtLeast(dp(320))
                    behavior.maxHeight = hostH
                    val lp = root.layoutParams
                    if (lp != null && lp.height != targetH) { lp.height = targetH; root.layoutParams = lp }
                    if (sheet.paddingBottom != padBottom) sheet.setPadding(sheet.paddingLeft, sheet.paddingTop, sheet.paddingRight, padBottom)
                    if (imeBottom > 0 && imeBottom != lastImeBottom) activeChatScroll?.post { activeChatScroll?.fullScroll(View.FOCUS_DOWN) }
                    lastImeBottom = imeBottom
                    WindowInsetsCompat.CONSUMED
                }
                ViewCompat.requestApplyInsets(insetTarget)
            }
        }
        dialog.setOnDismissListener {
            activeSearchRunnable?.let { mainHandler.removeCallbacks(it) }
            scope.cancel()
            childDialogs.toList().forEach { d -> try { if (d.isShowing) d.dismiss() } catch (_: Exception) {} }
            childDialogs.clear()
            onDismissed?.invoke()
        }

        updateHeaderChips()
        renderActiveTab()
        scope.launch {
            cachedInvNews = repo.getCachedInvestingNews()
            lastInvNewsMs = repo.getLastInvestingNewsFetchMs()
            cachedInvAnalysis = repo.getCachedInvestingAnalysis()
            lastInvAnalysisMs = repo.getLastInvestingAnalysisFetchMs()
            currentTvSymbol()?.let { sym ->
                cachedTvNews = repo.getCachedTradingViewNews(sym)
                lastTvNewsMs = repo.getLastTvNewsFetchMs(sym)
                cachedTvIdeas = repo.getCachedTradingViewIdeas(sym)
                lastTvIdeasMs = repo.getLastTvIdeasFetchMs(sym)
            }
            cachedCalendar = repo.getCachedCalendarForDate(calDateStr)
            lastCalFetchMs = repo.getCachedCalendarFetchMs(calDateStr)
            cachedAnalyses = repo.getRecentAnalyses()
            conversations = repo.getConversations()
            activeConv = conversations.firstOrNull()
            activeMessages = activeConv?.let { repo.getMessages(it.conversationId) } ?: emptyList()
            initialLoadDone = true
            renderActiveTab()
        }

        dialog.show()
        return dialog
    }
}
