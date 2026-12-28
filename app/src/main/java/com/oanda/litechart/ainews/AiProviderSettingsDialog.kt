package com.oanda.litechart.ainews

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Main Settings → AI & Data Providers dialog.
 * Strictly manages EXACTLY TWO providers:
 *   1. APIHub Forex Factory (80/month local hard cap)
 *   2. Google Gemini API — Free Tier ONLY (40/day IST hard max)
 *
 * Polished DCC Lite Chart obsidian + champagne-gold UI with:
 * - Status badge pills, styled quota progress bars, inline Show/Hide inside key inputs
 * - Unsaved-key detection before tapping Test
 * - Clean 3-button single-line action row (Save | Test | Remove) with 38dp touch targets
 * - Segmented model mode selector (Auto Free | Individual AI) & searchable Free-Tier picker
 */
object AiProviderSettingsDialog {

    private const val BG_SHEET = "#101620"
    private const val BG_CARD = "#171F2D"
    private const val BG_SUBCARD = "#111824"
    private const val BG_INPUT = "#0D131D"
    private const val STROKE = "#2B384C"
    private const val ACCENT = "#E6D4AC"
    private const val ACCENT_DARK = "#141A24"
    private const val TEXT_PRIMARY = "#F3F4F6"
    private const val TEXT_SECONDARY = "#C8D1DF"
    private const val TEXT_MUTED = "#8E9BB0"
    private const val OK_GREEN = "#34D399"
    private const val OK_BG = "#112922"
    private const val WARN_AMBER = "#FBBF24"
    private const val WARN_BG = "#2A2213"
    private const val ERR_RED = "#F87171"
    private const val ERR_BG = "#2C1619"

    fun show(
        activity: Activity,
        repo: AiNewsRepository,
        onDismissed: (() -> Unit)? = null,
        onChanged: (() -> Unit)? = null
    ): AlertDialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val nestedDialogs = ArrayList<AlertDialog>()
        fun showNested(builder: AlertDialog.Builder): AlertDialog? {
            if (activity.isFinishing || activity.isDestroyed) return null
            val d = builder.create()
            nestedDialogs.add(d)
            d.setOnDismissListener { nestedDialogs.remove(d) }
            d.show()
            return d
        }

        fun dp(v: Int): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics
        ).toInt()

        fun rounded(fill: String, radiusDp: Int, strokeColor: String? = null, strokeDp: Int = 1): GradientDrawable =
            GradientDrawable().apply {
                setColor(Color.parseColor(fill))
                cornerRadius = dp(radiusDp).toFloat()
                if (strokeColor != null) setStroke(dp(strokeDp), Color.parseColor(strokeColor))
            }

        fun ripple(fill: String, radiusDp: Int, strokeColor: String? = STROKE): RippleDrawable {
            val base = rounded(fill, radiusDp, strokeColor)
            return RippleDrawable(ColorStateList.valueOf(Color.parseColor("#33E6D4AC")), base, base)
        }

        fun badgePill(label: String, fgHex: String, bgHex: String, strokeHex: String = fgHex): TextView =
            TextView(activity).apply {
                text = label
                textSize = 9.5f
                setTypeface(null, Typeface.BOLD)
                letterSpacing = 0.04f
                setTextColor(Color.parseColor(fgHex))
                background = rounded(bgHex, 20, strokeHex)
                setPadding(dp(8), dp(3), dp(8), dp(3))
                maxLines = 1
            }

        fun applyBadge(tv: TextView, label: String, fgHex: String, bgHex: String, strokeHex: String = fgHex) {
            tv.text = label
            tv.setTextColor(Color.parseColor(fgHex))
            tv.background = rounded(bgHex, 20, strokeHex)
        }

        fun styledProgress(maxVal: Int): ProgressBar =
            ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = maxVal.coerceAtLeast(1)
                val bg = rounded("#0D131D", 6, "#233043")
                val fill = ClipDrawable(rounded(ACCENT, 6), Gravity.START, ClipDrawable.HORIZONTAL)
                progressDrawable = LayerDrawable(arrayOf(bg, fill)).apply {
                    setId(0, android.R.id.background)
                    setId(1, android.R.id.progress)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(7)
                ).apply {
                    topMargin = dp(5)
                    bottomMargin = dp(6)
                }
            }

        fun tintProgress(pb: ProgressBar, used: Int, limit: Int) {
            val ratio = if (limit > 0) used.toFloat() / limit.toFloat() else 1f
            val color = when {
                ratio >= 1f -> ERR_RED
                ratio >= 0.8f -> WARN_AMBER
                else -> ACCENT
            }
            val bg = rounded("#0D131D", 6, "#233043")
            val fill = ClipDrawable(rounded(color, 6), Gravity.START, ClipDrawable.HORIZONTAL)
            pb.progressDrawable = LayerDrawable(arrayOf(bg, fill)).apply {
                setId(0, android.R.id.background)
                setId(1, android.R.id.progress)
            }
            pb.max = limit.coerceAtLeast(1)
            pb.progress = used.coerceIn(0, limit.coerceAtLeast(1))
        }

        fun actionBtn(
            label: String,
            textColor: String = TEXT_PRIMARY,
            fill: String = "#222E40",
            stroke: String = STROKE,
            bold: Boolean = false
        ): Button = Button(activity).apply {
            text = label
            isAllCaps = false
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            if (bold) setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(textColor))
            background = ripple(fill, 8, stroke)
            minimumHeight = dp(38)
            minHeight = dp(38)
            minimumWidth = 0
            minWidth = 0
            setPadding(dp(10), 0, dp(10), 0)
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                leftMargin = dp(3)
                rightMargin = dp(3)
            }
        }

        fun makeCard(): LinearLayout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(BG_CARD, 12, STROKE)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        fun buildKeyField(hintText: String, initialValue: String): Triple<LinearLayout, EditText, TextView> {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(BG_INPUT, 9, STROKE)
                setPadding(dp(10), dp(2), dp(6), dp(2))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(42)
                ).apply { topMargin = dp(6) }
            }
            val et = EditText(activity).apply {
                hint = hintText
                setHintTextColor(Color.parseColor("#5C6A80"))
                setTextColor(Color.parseColor(TEXT_PRIMARY))
                textSize = 12.5f
                isSingleLine = true
                background = null
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setText(initialValue)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            }
            var visible = false
            val toggleTv = TextView(activity).apply {
                text = "SHOW"
                contentDescription = "Show or hide API key"
                textSize = 10f
                setTypeface(null, Typeface.BOLD)
                letterSpacing = 0.05f
                setTextColor(Color.parseColor(ACCENT))
                gravity = Gravity.CENTER
                background = ripple("#1A2436", 6, "#2E3B4E")
                setPadding(dp(10), dp(6), dp(10), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)
                )
                setOnClickListener {
                    visible = !visible
                    et.inputType = if (visible) {
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    } else {
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    }
                    et.setSelection(et.text.length)
                    text = if (visible) "HIDE" else "SHOW"
                }
            }
            row.addView(et)
            row.addView(toggleTv)
            return Triple(row, et, toggleTv)
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(BG_SHEET))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        // ---------- Header Summary Banner ----------
        val banner = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded("#141C29", 10, "#2B384C")
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val bannerTop = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bannerTop.addView(TextView(activity).apply {
            text = "Strictly Zero-Cost Architecture"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(ACCENT))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        bannerTop.addView(badgePill("2 PROVIDERS", OK_GREEN, OK_BG, "#1D4A3C"))
        banner.addView(bannerTop)
        banner.addView(TextView(activity).apply {
            text = "Keys are encrypted with Android Keystore AES-256-GCM and excluded from Android cloud backups. Replacing a key keeps cached data, history, and quota counters."
            textSize = 11f
            setTextColor(Color.parseColor(TEXT_MUTED))
            setLineSpacing(dp(1).toFloat(), 1f)
            setPadding(0, dp(4), 0, 0)
        })
        root.addView(banner)

        // ============================================================
        // CARD 1: APIHub Forex Factory
        // ============================================================
        val ahCard = makeCard()
        val ahHead = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val ahTitleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        }
        ahTitleCol.addView(TextView(activity).apply {
            text = "1. APIHub Forex Factory"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(TEXT_PRIMARY))
        })
        ahTitleCol.addView(TextView(activity).apply {
            text = "Economic calendar & market news · Shared monthly cap"
            textSize = 10.5f
            setTextColor(Color.parseColor(TEXT_MUTED))
        })
        val ahBadge = badgePill("NOT SET", WARN_AMBER, WARN_BG, "#59451F")
        ahHead.addView(ahTitleCol)
        ahHead.addView(ahBadge)
        ahCard.addView(ahHead)

        val ahMetaTv = TextView(activity).apply {
            textSize = 11f
            setTextColor(Color.parseColor(TEXT_SECONDARY))
            setPadding(0, dp(8), 0, 0)
        }
        val ahProgress = styledProgress(QuotaManager.APIHUB_MONTHLY_LIMIT)
        val ahErrorTv = TextView(activity).apply {
            textSize = 11f
            setTextColor(Color.parseColor(ERR_RED))
            background = rounded(ERR_BG, 7, "#5E2A30")
            setPadding(dp(9), dp(6), dp(9), dp(6))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        }
        val (ahInputRow, ahInput, _) = buildKeyField(
            "Paste APIHub Bearer key",
            repo.keyStore.getKey(ProviderKeyType.APIHUB_FOREX_FACTORY).orEmpty()
        )
        val ahUnsavedTv = TextView(activity).apply {
            text = "Unsaved changes — tap Save before testing."
            textSize = 10.5f
            setTextColor(Color.parseColor(WARN_AMBER))
            visibility = View.GONE
            setPadding(dp(2), dp(4), 0, 0)
        }

        val ahBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val ahSaveBtn = actionBtn("Save", ACCENT_DARK, ACCENT, ACCENT, bold = true)
        val ahTestBtn = actionBtn("Test")
        val ahRemoveBtn = actionBtn("Remove", ERR_RED, "#241920", "#4A2A31")
        ahBtnRow.addView(ahSaveBtn)
        ahBtnRow.addView(ahTestBtn)
        ahBtnRow.addView(ahRemoveBtn)

        val ahAck402Btn = Button(activity).apply {
            text = "Clear HTTP 402 block (after reviewing account)"
            isAllCaps = false
            textSize = 11f
            setTextColor(Color.parseColor(WARN_AMBER))
            background = ripple(WARN_BG, 8, "#5C4726")
            visibility = View.GONE
            minimumHeight = dp(36)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        fun syncAhUnsaved() {
            val saved = repo.keyStore.getKey(ProviderKeyType.APIHUB_FOREX_FACTORY).orEmpty()
            val typed = ahInput.text.toString().trim()
            ahUnsavedTv.visibility = if (typed != saved) View.VISIBLE else View.GONE
        }

        fun refreshAhUi() {
            val savedKey = repo.keyStore.getKey(ProviderKeyType.APIHUB_FOREX_FACTORY)
            val ahHasKey = !savedKey.isNullOrBlank()
            val ahState = repo.quotaManager.getApiHubState()
            when {
                ahState.paymentBlocked402 -> applyBadge(ahBadge, "402 BLOCKED", ERR_RED, ERR_BG, "#612B32")
                ahState.stateCorrupted -> applyBadge(ahBadge, "PAUSED", ERR_RED, ERR_BG, "#612B32")
                !ahHasKey -> applyBadge(ahBadge, "NOT SET", TEXT_MUTED, "#1C2432", STROKE)
                ahState.limitReached -> applyBadge(ahBadge, "CAP REACHED", WARN_AMBER, WARN_BG, "#59451F")
                ahState.lastSuccessMs > 0L -> applyBadge(ahBadge, "CONNECTED", OK_GREEN, OK_BG, "#1D4A3C")
                else -> applyBadge(ahBadge, "KEY SAVED", ACCENT, "#242118", "#5B4D2B")
            }
            val lastOk = if (ahState.lastSuccessMs > 0L) ForexFactoryParser.formatIstDateTime(ahState.lastSuccessMs) else "Never"
            val masked = repo.keyStore.maskKey(savedKey)
            ahMetaTv.text = "Monthly (${ahState.monthKey} IST): ${ahState.usedCount} / ${ahState.hardLimit} used · ${ahState.remaining} left (20 buffer)\nKey: $masked · Last OK: $lastOk"
            tintProgress(ahProgress, ahState.usedCount, ahState.hardLimit)
            val ahErr = ahState.lastQuotaError ?: ahState.lastError
            if (!ahErr.isNullOrBlank()) {
                ahErrorTv.text = ahErr
                ahErrorTv.visibility = View.VISIBLE
            } else {
                ahErrorTv.visibility = View.GONE
            }
            ahAck402Btn.visibility = if (ahState.paymentBlocked402) View.VISIBLE else View.GONE
            syncAhUnsaved()
        }

        ahInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { syncAhUnsaved() }
            override fun afterTextChanged(s: Editable?) {}
        })
        ahSaveBtn.setOnClickListener {
            val raw = ahInput.text.toString().trim()
            if (raw.isEmpty()) {
                Toast.makeText(activity, "Paste an APIHub key first, or tap Remove.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val ok = repo.saveApiKey(ProviderKeyType.APIHUB_FOREX_FACTORY, raw)
            Toast.makeText(
                activity,
                if (ok) "APIHub key encrypted & saved (no auto-fetch)." else "Failed to encrypt APIHub key.",
                Toast.LENGTH_SHORT
            ).show()
            refreshAhUi()
            onChanged?.invoke()
        }
        ahTestBtn.setOnClickListener {
            val saved = repo.keyStore.getKey(ProviderKeyType.APIHUB_FOREX_FACTORY).orEmpty()
            if (ahInput.text.toString().trim() != saved) {
                Toast.makeText(activity, "Tap Save first so Test uses your updated key.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ahTestBtn.isEnabled = false
            ahTestBtn.text = "Testing…"
            scope.launch {
                val res = repo.testApiHubConnection()
                ahTestBtn.isEnabled = true
                ahTestBtn.text = "Test"
                when (res) {
                    is AiNewsResult.Success -> Toast.makeText(
                        activity,
                        "APIHub OK · ${res.data} calendar events today (1 of 80/mo used).",
                        Toast.LENGTH_LONG
                    ).show()
                    is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                }
                refreshAhUi()
                onChanged?.invoke()
            }
        }
        ahRemoveBtn.setOnClickListener {
            showNested(AlertDialog.Builder(activity)
                .setTitle("Remove APIHub key?")
                .setMessage("Cached news, calendar events, bookmarks, and monthly quota count will be preserved.")
                .setPositiveButton("Remove") { _, _ ->
                    repo.removeApiKey(ProviderKeyType.APIHUB_FOREX_FACTORY)
                    ahInput.setText("")
                    refreshAhUi()
                    onChanged?.invoke()
                }
                .setNegativeButton("Cancel", null))
        }
        ahAck402Btn.setOnClickListener {
            showNested(AlertDialog.Builder(activity)
                .setTitle("Clear HTTP 402 block?")
                .setMessage("Only clear after confirming your APIHub account is on a free quota with no charges. The monthly counter will NOT reset.")
                .setPositiveButton("Clear Block") { _, _ ->
                    repo.quotaManager.acknowledgeApiHub402Block()
                    refreshAhUi()
                }
                .setNegativeButton("Cancel", null))
        }

        ahCard.addView(ahMetaTv)
        ahCard.addView(ahProgress)
        ahCard.addView(ahErrorTv)
        ahCard.addView(ahInputRow)
        ahCard.addView(ahUnsavedTv)
        ahCard.addView(ahBtnRow)
        ahCard.addView(ahAck402Btn)
        root.addView(ahCard)

        // ============================================================
        // CARD 2: Google Gemini API (Free Tier ONLY)
        // ============================================================
        val gmCard = makeCard()
        val gmHead = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val gmTitleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        }
        gmTitleCol.addView(TextView(activity).apply {
            text = "2. Google Gemini API"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(TEXT_PRIMARY))
        })
        gmTitleCol.addView(TextView(activity).apply {
            text = "Free Tier Flash / Flash-Lite only · No billing"
            textSize = 10.5f
            setTextColor(Color.parseColor(TEXT_MUTED))
        })
        val gmBadge = badgePill("NOT SET", TEXT_MUTED, "#1C2432", STROKE)
        gmHead.addView(gmTitleCol)
        gmHead.addView(gmBadge)
        gmCard.addView(gmHead)

        val gmMetaTv = TextView(activity).apply {
            textSize = 11f
            setTextColor(Color.parseColor(TEXT_SECONDARY))
            setPadding(0, dp(8), 0, 0)
        }
        val gmProgress = styledProgress(QuotaManager.GEMINI_DAILY_HARD_MAX)

        // Segmented model mode selector
        val modeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(BG_SUBCARD, 9, STROKE)
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(38)
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(8)
            }
        }
        val autoModeTv = TextView(activity).apply {
            text = "Auto Recommended Free"
            textSize = 11f
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        val indivModeTv = TextView(activity).apply {
            text = "Individual Free Model"
            textSize = 11f
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        modeRow.addView(autoModeTv)
        modeRow.addView(indivModeTv)

        // Active model detail card
        val modelBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(BG_SUBCARD, 9, STROKE)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        val modelBoxTop = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val modelNameTv = TextView(activity).apply {
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(TEXT_PRIMARY))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(6)
            }
        }
        val modelTierBadge = badgePill("FREE TIER", OK_GREEN, OK_BG, "#1D4A3C")
        modelBoxTop.addView(modelNameTv)
        modelBoxTop.addView(modelTierBadge)
        val modelDetailTv = TextView(activity).apply {
            textSize = 10.5f
            setTextColor(Color.parseColor(TEXT_MUTED))
            setPadding(0, dp(3), 0, 0)
            setLineSpacing(dp(1).toFloat(), 1f)
        }
        modelBox.addView(modelBoxTop)
        modelBox.addView(modelDetailTv)

        val modelActionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val pickModelBtn = actionBtn("Pick Free AI", ACCENT, "#1F2A3C", "#3D4C63")
        val refreshModelsBtn = actionBtn("Refresh (0 quota)")
        modelActionsRow.addView(pickModelBtn)
        modelActionsRow.addView(refreshModelsBtn)

        // Daily cap slider
        val limitLabelTv = TextView(activity).apply {
            textSize = 11f
            setTextColor(Color.parseColor(TEXT_MUTED))
        }
        val limitSeek = SeekBar(activity).apply {
            max = QuotaManager.GEMINI_DAILY_HARD_MAX - 1
            progress = (repo.getGeminiDailyLimit() - 1).coerceIn(0, QuotaManager.GEMINI_DAILY_HARD_MAX - 1)
            progressTintList = ColorStateList.valueOf(Color.parseColor(ACCENT))
            thumbTintList = ColorStateList.valueOf(Color.parseColor(ACCENT))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        }

        val gmErrorTv = TextView(activity).apply {
            textSize = 11f
            setTextColor(Color.parseColor(ERR_RED))
            background = rounded(ERR_BG, 7, "#5E2A30")
            setPadding(dp(9), dp(6), dp(9), dp(6))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(2)
            }
        }

        val (gmInputRow, gmInput, _) = buildKeyField(
            "Paste Google AI Studio API key",
            repo.keyStore.getKey(ProviderKeyType.GEMINI).orEmpty()
        )
        val gmUnsavedTv = TextView(activity).apply {
            text = "Unsaved changes — tap Save before testing or refreshing models."
            textSize = 10.5f
            setTextColor(Color.parseColor(WARN_AMBER))
            visibility = View.GONE
            setPadding(dp(2), dp(4), 0, 0)
        }

        val gmBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val gmSaveBtn = actionBtn("Save", ACCENT_DARK, ACCENT, ACCENT, bold = true)
        val gmTestBtn = actionBtn("Test")
        val gmRemoveBtn = actionBtn("Remove", ERR_RED, "#241920", "#4A2A31")
        gmBtnRow.addView(gmSaveBtn)
        gmBtnRow.addView(gmTestBtn)
        gmBtnRow.addView(gmRemoveBtn)

        fun syncGmUnsaved() {
            val saved = repo.keyStore.getKey(ProviderKeyType.GEMINI).orEmpty()
            val typed = gmInput.text.toString().trim()
            gmUnsavedTv.visibility = if (typed != saved) View.VISIBLE else View.GONE
        }

        fun refreshGmUi() {
            val savedKey = repo.keyStore.getKey(ProviderKeyType.GEMINI)
            val gmHasKey = !savedKey.isNullOrBlank()
            val gmState = repo.quotaManager.getGeminiState()
            when {
                gmState.stateCorrupted -> applyBadge(gmBadge, "PAUSED", ERR_RED, ERR_BG, "#612B32")
                !gmHasKey -> applyBadge(gmBadge, "NOT SET", TEXT_MUTED, "#1C2432", STROKE)
                gmState.usedCount >= gmState.configuredLimit -> applyBadge(gmBadge, "CAP REACHED", WARN_AMBER, WARN_BG, "#59451F")
                gmState.lastSuccessMs > 0L -> applyBadge(gmBadge, "CONNECTED", OK_GREEN, OK_BG, "#1D4A3C")
                else -> applyBadge(gmBadge, "KEY SAVED", ACCENT, "#242118", "#5B4D2B")
            }
            val lastOk = if (gmState.lastSuccessMs > 0L) ForexFactoryParser.formatIstDateTime(gmState.lastSuccessMs) else "Never"
            val masked = repo.keyStore.maskKey(savedKey)
            gmMetaTv.text = "Daily (${gmState.dayKey} IST): ${gmState.usedCount} / ${gmState.configuredLimit} used · ${gmState.remaining} left\nKey: $masked · Last OK: $lastOk"
            tintProgress(gmProgress, gmState.usedCount, gmState.configuredLimit)

            // Segmented control style
            val isAuto = repo.modelSelectionMode == GeminiModelMode.AUTOMATIC
            autoModeTv.background = if (isAuto) rounded(ACCENT, 7) else null
            autoModeTv.setTextColor(Color.parseColor(if (isAuto) ACCENT_DARK else TEXT_MUTED))
            autoModeTv.setTypeface(null, if (isAuto) Typeface.BOLD else Typeface.NORMAL)

            indivModeTv.background = if (!isAuto) rounded(ACCENT, 7) else null
            indivModeTv.setTextColor(Color.parseColor(if (!isAuto) ACCENT_DARK else TEXT_MUTED))
            indivModeTv.setTypeface(null, if (!isAuto) Typeface.BOLD else Typeface.NORMAL)

            // Active model box
            val cat = repo.getCachedModelCatalogue()
            val refText = if (cat.lastRefreshedMs > 0L) {
                ForexFactoryParser.formatIstDateTime(cat.lastRefreshedMs)
            } else {
                "Not refreshed yet"
            }
            if (isAuto) {
                val activeId = repo.getActiveModelIdDisplay()
                val spec = GeminiModelEligibility.specFor(activeId)
                modelNameTv.text = spec?.displayName ?: activeId
                applyBadge(modelTierBadge, "FREE TIER", OK_GREEN, OK_BG, "#1D4A3C")
                modelDetailTv.text = buildString {
                    append("ID: $activeId")
                    spec?.tierNote?.let { append("\n$it") }
                    append("\nCatalogue: $refText")
                    gmState.lastModelId?.let { append(" · Last reply: $it") }
                }
            } else {
                val sel = repo.getSelectedModelInfo()
                if (sel != null) {
                    modelNameTv.text = sel.displayName
                    applyBadge(modelTierBadge, "VERIFIED", OK_GREEN, OK_BG, "#1D4A3C")
                    val limits = listOfNotNull(
                        sel.inputTokenLimit?.let { "In ${it} tok" },
                        sel.outputTokenLimit?.let { "Out ${it} tok" }
                    ).joinToString(" · ")
                    modelDetailTv.text = buildString {
                        append("ID: ${sel.id}")
                        if (limits.isNotEmpty()) append(" · $limits")
                        append("\n${sel.tierNote}")
                        append("\nCatalogue: $refText")
                    }
                } else {
                    val rawSel = repo.selectedIndividualModelId
                    modelNameTv.text = rawSel ?: "No model selected"
                    applyBadge(modelTierBadge, "UNAVAILABLE", ERR_RED, ERR_BG, "#612B32")
                    modelDetailTv.text = if (rawSel != null) {
                        "Not available on your project or catalogue needs refresh. No silent fallback will be used."
                    } else {
                        "Tap 'Pick Free AI' to select a verified Free-Tier Flash/Flash-Lite model."
                    }
                }
            }

            limitLabelTv.text = "Daily local safety cap (1–40, resets midnight IST): ${gmState.configuredLimit}"
            if (!gmState.lastError.isNullOrBlank()) {
                gmErrorTv.text = gmState.lastError
                gmErrorTv.visibility = View.VISIBLE
            } else {
                gmErrorTv.visibility = View.GONE
            }
            syncGmUnsaved()
        }

        fun showFreeModelPicker() {
            val cat = repo.getCachedModelCatalogue()
            if (cat.models.isEmpty()) {
                Toast.makeText(
                    activity,
                    "Save your Google AI Studio key and tap 'Refresh (0 quota)' first.",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            val pickerWrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor(BG_SHEET))
                setPadding(dp(14), dp(12), dp(14), dp(8))
            }
            val searchEt = EditText(activity).apply {
                hint = "Search verified Free-Tier Gemini models…"
                setHintTextColor(Color.parseColor("#5C6A80"))
                setTextColor(Color.parseColor(TEXT_PRIMARY))
                textSize = 12.5f
                isSingleLine = true
                background = rounded(BG_INPUT, 9, STROKE)
                setPadding(dp(12), dp(9), dp(12), dp(9))
            }
            val listCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val pickerScroll = ScrollView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (activity.resources.displayMetrics.heightPixels * 0.48f).toInt()
                ).apply { topMargin = dp(10) }
                addView(listCol)
            }
            pickerWrap.addView(searchEt)
            pickerWrap.addView(pickerScroll)

            val pickerDialog = AlertDialog.Builder(activity)
                .setTitle("Free-Tier Gemini Models (${cat.models.size})")
                .setView(pickerWrap)
                .setNegativeButton("Close", null)
                .create()
            nestedDialogs.add(pickerDialog)
            pickerDialog.setOnDismissListener { nestedDialogs.remove(pickerDialog) }

            fun populate(query: String) {
                listCol.removeAllViews()
                val q = query.trim().lowercase(Locale.US)
                val matches = cat.models.filter {
                    q.isEmpty() ||
                        it.displayName.lowercase(Locale.US).contains(q) ||
                        it.id.lowercase(Locale.US).contains(q)
                }
                if (matches.isEmpty()) {
                    listCol.addView(TextView(activity).apply {
                        text = "No verified Free-Tier Gemini models match your search."
                        textSize = 12f
                        setTextColor(Color.parseColor(TEXT_MUTED))
                        gravity = Gravity.CENTER
                        setPadding(dp(8), dp(20), dp(8), dp(20))
                    })
                    return
                }
                for (m in matches) {
                    val isSelected = repo.modelSelectionMode == GeminiModelMode.INDIVIDUAL &&
                        repo.selectedIndividualModelId == m.id
                    val card = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = ripple(if (isSelected) "#223047" else BG_CARD, 10, if (isSelected) ACCENT else STROKE)
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(8) }
                        setOnClickListener {
                            repo.selectedIndividualModelId = m.id
                            repo.modelSelectionMode = GeminiModelMode.INDIVIDUAL
                            refreshGmUi()
                            onChanged?.invoke()
                            Toast.makeText(activity, "Selected ${m.displayName}", Toast.LENGTH_SHORT).show()
                            pickerDialog.dismiss()
                        }
                    }
                    val topLine = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    topLine.addView(TextView(activity).apply {
                        text = (if (isSelected) "✓ " else "") + m.displayName
                        textSize = 12.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor(if (isSelected) ACCENT else TEXT_PRIMARY))
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    topLine.addView(badgePill("FREE TIER", OK_GREEN, OK_BG, "#1D4A3C"))
                    card.addView(topLine)
                    val limits = listOfNotNull(
                        m.inputTokenLimit?.let { "In: $it tok" },
                        m.outputTokenLimit?.let { "Out: $it tok" }
                    ).joinToString(" · ")
                    card.addView(TextView(activity).apply {
                        text = "${m.id}\n${m.tierNote}" + (if (limits.isNotEmpty()) "\n$limits · generateContent" else "\ngenerateContent")
                        textSize = 10.5f
                        setTextColor(Color.parseColor(TEXT_MUTED))
                        setPadding(0, dp(3), 0, 0)
                    })
                    listCol.addView(card)
                }
            }

            searchEt.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    populate(s?.toString().orEmpty())
                }
                override fun afterTextChanged(s: Editable?) {}
            })
            populate("")
            if (!activity.isFinishing && !activity.isDestroyed) pickerDialog.show()
        }

        autoModeTv.setOnClickListener {
            repo.modelSelectionMode = GeminiModelMode.AUTOMATIC
            refreshGmUi()
            onChanged?.invoke()
        }
        indivModeTv.setOnClickListener {
            repo.modelSelectionMode = GeminiModelMode.INDIVIDUAL
            refreshGmUi()
            if (repo.selectedIndividualModelId == null) showFreeModelPicker()
            onChanged?.invoke()
        }
        pickModelBtn.setOnClickListener { showFreeModelPicker() }
        refreshModelsBtn.setOnClickListener {
            val saved = repo.keyStore.getKey(ProviderKeyType.GEMINI).orEmpty()
            if (gmInput.text.toString().trim() != saved) {
                Toast.makeText(activity, "Tap Save first so Refresh uses your updated key.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            refreshModelsBtn.isEnabled = false
            refreshModelsBtn.text = "Loading…"
            scope.launch {
                val res = repo.refreshModelCatalogue()
                refreshModelsBtn.isEnabled = true
                refreshModelsBtn.text = "Refresh (0 quota)"
                when (res) {
                    is AiNewsResult.Success -> Toast.makeText(
                        activity,
                        "Found ${res.data.models.size} verified Free-Tier model(s) on your project (0 AI quota used).",
                        Toast.LENGTH_LONG
                    ).show()
                    is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                }
                refreshGmUi()
                onChanged?.invoke()
            }
        }
        limitSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val saved = repo.setGeminiDailyLimit(progress + 1)
                    limitLabelTv.text = "Daily local safety cap (1–40, resets midnight IST): $saved"
                    refreshGmUi()
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        gmInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { syncGmUnsaved() }
            override fun afterTextChanged(s: Editable?) {}
        })
        gmSaveBtn.setOnClickListener {
            val raw = gmInput.text.toString().trim()
            if (raw.isEmpty()) {
                Toast.makeText(activity, "Paste a Google AI Studio key first, or tap Remove.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val ok = repo.saveApiKey(ProviderKeyType.GEMINI, raw)
            Toast.makeText(
                activity,
                if (ok) "Gemini key encrypted & saved (cache & quota preserved)." else "Failed to encrypt Gemini key.",
                Toast.LENGTH_SHORT
            ).show()
            refreshGmUi()
            onChanged?.invoke()
        }
        gmTestBtn.setOnClickListener {
            val saved = repo.keyStore.getKey(ProviderKeyType.GEMINI).orEmpty()
            if (gmInput.text.toString().trim() != saved) {
                Toast.makeText(activity, "Tap Save first so Test uses your updated key.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            gmTestBtn.isEnabled = false
            gmTestBtn.text = "Testing…"
            scope.launch {
                val res = repo.testGeminiConnection()
                gmTestBtn.isEnabled = true
                gmTestBtn.text = "Test"
                when (res) {
                    is AiNewsResult.Success -> {
                        val secs = String.format(Locale.US, "%.1fs", res.data.elapsedMs / 1000.0)
                        Toast.makeText(
                            activity,
                            "Gemini OK via ${res.data.modelId} in $secs (1 request counted).",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                }
                refreshGmUi()
                onChanged?.invoke()
            }
        }
        gmRemoveBtn.setOnClickListener {
            showNested(AlertDialog.Builder(activity)
                .setTitle("Remove Google Gemini key?")
                .setMessage("Cached analyses, chat history, and daily usage count will be preserved. Gemini requests will stop until a key is added.")
                .setPositiveButton("Remove") { _, _ ->
                    repo.removeApiKey(ProviderKeyType.GEMINI)
                    gmInput.setText("")
                    refreshGmUi()
                    onChanged?.invoke()
                }
                .setNegativeButton("Cancel", null))
        }

        gmCard.addView(gmMetaTv)
        gmCard.addView(gmProgress)
        gmCard.addView(modeRow)
        gmCard.addView(modelBox)
        gmCard.addView(modelActionsRow)
        gmCard.addView(limitLabelTv)
        gmCard.addView(limitSeek)
        gmCard.addView(gmErrorTv)
        gmCard.addView(gmInputRow)
        gmCard.addView(gmUnsavedTv)
        gmCard.addView(gmBtnRow)
        root.addView(gmCard)

        // ============================================================
        // CARD 3: Context & Local Cache
        // ============================================================
        val prefCard = makeCard()
        prefCard.addView(TextView(activity).apply {
            text = "Context & Local Storage"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(TEXT_PRIMARY))
            setPadding(0, 0, 0, dp(6))
        })
        val ctxCheck = CheckBox(activity).apply {
            text = "Automatic chart context (use active symbol & timeframe as relevance hint)"
            textSize = 11.5f
            setTextColor(Color.parseColor(TEXT_SECONDARY))
            buttonTintList = ColorStateList.valueOf(Color.parseColor(ACCENT))
            isChecked = repo.autoChartContextEnabled
            setOnCheckedChangeListener { _, checked ->
                repo.autoChartContextEnabled = checked
                onChanged?.invoke()
            }
        }
        prefCard.addView(ctxCheck)

        val clearCacheBtn = Button(activity).apply {
            text = "Clear Cached News, Calendar & AI Analyses"
            isAllCaps = false
            textSize = 11.5f
            setTextColor(Color.parseColor(TEXT_SECONDARY))
            background = ripple(BG_SUBCARD, 8, STROKE)
            minimumHeight = dp(38)
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(38)
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                showNested(AlertDialog.Builder(activity)
                    .setTitle("Clear cached AI News data?")
                    .setMessage("Removes cached news stories, calendar events, and AI analyses. Your API keys, bookmarks, chat history, and quota counters are NOT affected.")
                    .setPositiveButton("Clear Cache") { _, _ ->
                        scope.launch {
                            repo.clearCachedContent(includeBookmarks = false)
                            Toast.makeText(activity, "Cache cleared. Keys, bookmarks & quotas preserved.", Toast.LENGTH_SHORT).show()
                            onChanged?.invoke()
                        }
                    }
                    .setNegativeButton("Cancel", null))
            }
        }
        prefCard.addView(clearCacheBtn)
        prefCard.addView(TextView(activity).apply {
            text = "Keys, bookmarks, chat history, and quota counters are preserved."
            textSize = 10f
            setTextColor(Color.parseColor(TEXT_MUTED))
            setPadding(dp(2), dp(4), 0, 0)
        })
        root.addView(prefCard)

        refreshAhUi()
        refreshGmUi()

        val scroll = ScrollView(activity).apply {
            setBackgroundColor(Color.parseColor(BG_SHEET))
            addView(root)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("AI & Data Providers")
            .setView(scroll)
            .setPositiveButton("Done", null)
            .create()
        dialog.setOnDismissListener {
            scope.cancel()
            nestedDialogs.toList().forEach { d ->
                try { if (d.isShowing) d.dismiss() } catch (_: Exception) {}
            }
            nestedDialogs.clear()
            onDismissed?.invoke()
        }
        dialog.show()
        return dialog
    }
}
