package com.oanda.litechart.ainews

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.ClipboardManager
import android.content.Context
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
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Redesigned AI & Data Providers BottomSheetDialog matching DCC Lite Chart's obsidian + gold UI.
 *
 * Manages strictly TWO zero-cost providers:
 *   1. APIHub Forex Factory (80/month local cap)
 *   2. Google Gemini API — Free Tier ONLY (40/day IST cap)
 *
 * Features:
 * - Full Android 16 edge-to-edge WindowInsetsCompat (ime, navigationBars, displayCutout)
 * - Header-only drag-to-dismiss + NestedScrollView (no accidental sheet dismissal)
 * - Inline selectable model cards showing ONLY available & working verified Free-Tier models
 * - Live cooldown countdowns, Paste + Show/Hide key controls, and request diagnostics strip
 * - Accurate chart-context toggle description & live cached storage counts
 */
object AiProviderSettingsDialog {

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
    ): Dialog? {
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
                textSize = 9f
                setTypeface(null, Typeface.BOLD)
                letterSpacing = 0.04f
                setTextColor(Color.parseColor(fgHex))
                background = rounded(bgHex, 20, strokeHex)
                setPadding(dp(7), dp(2), dp(7), dp(2))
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
            bold: Boolean = false,
            heightDp: Int = 36
        ): Button = Button(activity).apply {
            text = label
            isAllCaps = false
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            if (bold) setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(textColor))
            background = ripple(fill, 8, stroke)
            minimumHeight = dp(heightDp)
            minHeight = dp(heightDp)
            minimumWidth = 0
            minWidth = 0
            setPadding(dp(10), 0, dp(10), 0)
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(0, dp(heightDp), 1f).apply {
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

        fun buildKeyField(hintText: String, initialValue: String): Pair<LinearLayout, EditText> {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(BG_INPUT, 9, STROKE)
                setPadding(dp(10), dp(2), dp(5), dp(2))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(42)
                ).apply { topMargin = dp(6) }
            }
            val et = EditText(activity).apply {
                hint = hintText
                setHintTextColor(Color.parseColor("#5C6A80"))
                setTextColor(Color.parseColor(TEXT_PRIMARY))
                textSize = 12f
                isSingleLine = true
                background = null
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setText(initialValue)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            }
            val pasteTv = TextView(activity).apply {
                text = "PASTE"
                contentDescription = "Paste API key from clipboard"
                textSize = 9.5f
                setTypeface(null, Typeface.BOLD)
                letterSpacing = 0.04f
                setTextColor(Color.parseColor(TEXT_SECONDARY))
                gravity = Gravity.CENTER
                background = ripple("#1A2436", 6, "#2E3B4E")
                setPadding(dp(8), dp(6), dp(8), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)
                ).apply { rightMargin = dp(4) }
                setOnClickListener {
                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    val clipText = cm?.primaryClip?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)?.coerceToText(activity)?.toString()?.trim().orEmpty()
                    if (clipText.isEmpty()) {
                        Toast.makeText(activity, "Clipboard is empty.", Toast.LENGTH_SHORT).show()
                    } else {
                        et.setText(clipText)
                        et.setSelection(clipText.length)
                    }
                }
            }
            var visible = false
            val toggleTv = TextView(activity).apply {
                text = "SHOW"
                contentDescription = "Show or hide API key"
                textSize = 9.5f
                setTypeface(null, Typeface.BOLD)
                letterSpacing = 0.04f
                setTextColor(Color.parseColor(ACCENT))
                gravity = Gravity.CENTER
                background = ripple("#1A2436", 6, "#2E3B4E")
                setPadding(dp(8), dp(6), dp(8), dp(6))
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
            row.addView(pasteTv)
            row.addView(toggleTv)
            return row to et
        }

        fun roleBadgeLabel(modelId: String): Pair<String, String> = when (modelId) {
            "gemini-3.5-flash-lite" -> "RECOMMENDED" to OK_GREEN
            "gemini-3.8-flash" -> "REASONING" to "#60A5FA"
            "gemini-3.1-flash-lite" -> "ULTRA-FAST" to ACCENT
            "gemini-2.5-flash-lite" -> "LEGACY" to TEXT_MUTED
            else -> "FREE TIER" to OK_GREEN
        }

        fun cooldownText(untilMs: Long): String? {
            val remainMs = untilMs - System.currentTimeMillis()
            if (remainMs <= 0L) return null
            val secs = (remainMs + 999L) / 1000L
            return if (secs >= 60L) {
                "Cooldown active: ~${(secs + 59L) / 60L} min remaining (HTTP 429)."
            } else {
                "Cooldown active: ~${secs}s remaining (HTTP 429)."
            }
        }

        val dialog = BottomSheetDialog(activity)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(BG_SHEET))
            val initH = (activity.resources.displayMetrics.heightPixels * 0.90f).toInt()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, initH)
        }

        // ---------- Drag Handle + Sheet Header ----------
        val handleWrap = FrameLayout(activity).apply {
            setBackgroundColor(Color.parseColor(BG_SURFACE))
            setPadding(0, dp(7), 0, dp(2))
        }
        handleWrap.addView(View(activity).apply {
            background = rounded("#36455D", 3)
            layoutParams = FrameLayout.LayoutParams(dp(38), dp(4), Gravity.CENTER)
        })
        root.addView(handleWrap)

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(6), dp(12), dp(10))
            setBackgroundColor(Color.parseColor(BG_SURFACE))
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        }
        val titleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(activity).apply {
            text = "AI & Data Providers"
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(ACCENT))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(7)
            }
        })
        titleRow.addView(badgePill("FREE TIER", OK_GREEN, OK_BG, "#1D4A3C"))
        titleCol.addView(titleRow)
        titleCol.addView(TextView(activity).apply {
            text = "Keys are Keystore-encrypted & excluded from cloud backups"
            textSize = 10f
            setTextColor(Color.parseColor(TEXT_MUTED))
            setPadding(0, dp(2), 0, 0)
        })
        val closeBtn = Button(activity).apply {
            text = "Close"
            isAllCaps = false
            textSize = 11f
            setTextColor(Color.parseColor(TEXT_MUTED))
            background = ripple(BG_SUBCARD, 8, STROKE)
            minimumHeight = dp(32)
            minHeight = dp(32)
            minimumWidth = 0
            minWidth = 0
            stateListAnimator = null
            setPadding(dp(11), 0, dp(11), 0)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32))
            setOnClickListener { dialog.dismiss() }
        }
        header.addView(titleCol)
        header.addView(closeBtn)
        root.addView(header)
        root.addView(View(activity).apply {
            setBackgroundColor(Color.parseColor(DIVIDER))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        })

        // ---------- Scrollable Body ----------
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(16))
        }
        root.addView(NestedScrollView(activity).apply {
            isNestedScrollingEnabled = true
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(body)
        })

        // ============================================================
        // CARD 1: APIHub Forex Factory (News & Calendar)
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
            text = "Economic calendar & market news · Monthly cap"
            textSize = 10.5f
            setTextColor(Color.parseColor(TEXT_MUTED))
        })
        val ahBadge = badgePill("NOT SET", TEXT_MUTED, "#1C2432", STROKE)
        ahHead.addView(ahTitleCol)
        ahHead.addView(ahBadge)
        ahCard.addView(ahHead)

        val ahMetaTv = TextView(activity).apply {
            textSize = 11f
            setTextColor(Color.parseColor(TEXT_SECONDARY))
            setPadding(0, dp(8), 0, 0)
        }
        val ahProgress = styledProgress(QuotaManager.APIHUB_MONTHLY_PROVIDER_MAX)
        val ahCapHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, 0)
        }
        ahCapHeader.addView(TextView(activity).apply {
            text = "Monthly local cap (free plan max: 100)"
            textSize = 11f
            setTextColor(Color.parseColor(TEXT_MUTED))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val ahCapValuePill = badgePill("${repo.getApiHubMonthlyLimit()} / mo", ACCENT, "#221F17", "#52462A")
        ahCapHeader.addView(ahCapValuePill)
        val ahLimitSeek = SeekBar(activity).apply {
            max = QuotaManager.APIHUB_MONTHLY_PROVIDER_MAX - 1
            progress = (repo.getApiHubMonthlyLimit() - 1).coerceIn(0, QuotaManager.APIHUB_MONTHLY_PROVIDER_MAX - 1)
            progressTintList = ColorStateList.valueOf(Color.parseColor(ACCENT))
            thumbTintList = ColorStateList.valueOf(Color.parseColor(ACCENT))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        }
        val ahCooldownTv = TextView(activity).apply {
            textSize = 10.5f
            setTextColor(Color.parseColor(WARN_AMBER))
            background = rounded(WARN_BG, 7, "#59451F")
            setPadding(dp(9), dp(5), dp(9), dp(5))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(5) }
        }
        val ahErrorTv = TextView(activity).apply {
            textSize = 10.5f
            setTextColor(Color.parseColor(ERR_RED))
            background = rounded(ERR_BG, 7, "#5E2A30")
            setPadding(dp(9), dp(6), dp(9), dp(6))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(5) }
        }
        val (ahInputRow, ahInput) = buildKeyField(
            "Paste APIHub Bearer key",
            repo.keyStore.getKey(ProviderKeyType.APIHUB_FOREX_FACTORY).orEmpty()
        )
        val ahUnsavedTv = TextView(activity).apply {
            text = "Unsaved changes — tap Save before testing."
            textSize = 10f
            setTextColor(Color.parseColor(WARN_AMBER))
            visibility = View.GONE
            setPadding(dp(2), dp(4), 0, 0)
        }
        val ahBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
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
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        fun syncAhUnsaved() {
            val saved = repo.keyStore.getKey(ProviderKeyType.APIHUB_FOREX_FACTORY).orEmpty()
            val dirty = ahInput.text.toString().trim() != saved
            ahUnsavedTv.visibility = if (dirty) View.VISIBLE else View.GONE
        }

        fun refreshAhUi() {
            val savedKey = repo.keyStore.getKey(ProviderKeyType.APIHUB_FOREX_FACTORY)
            val hasKey = !savedKey.isNullOrBlank()
            val st = repo.quotaManager.getApiHubState()
            val cd = cooldownText(st.cooldownUntilMs)
            when {
                st.paymentBlocked402 -> applyBadge(ahBadge, "402 BLOCKED", ERR_RED, ERR_BG, "#612B32")
                st.stateCorrupted -> applyBadge(ahBadge, "PAUSED", ERR_RED, ERR_BG, "#612B32")
                !hasKey -> applyBadge(ahBadge, "NOT SET", TEXT_MUTED, "#1C2432", STROKE)
                cd != null -> applyBadge(ahBadge, "COOLDOWN", WARN_AMBER, WARN_BG, "#59451F")
                st.limitReached -> applyBadge(ahBadge, "CAP REACHED", WARN_AMBER, WARN_BG, "#59451F")
                st.lastSuccessMs > 0L -> applyBadge(ahBadge, "CONNECTED", OK_GREEN, OK_BG, "#1D4A3C")
                else -> applyBadge(ahBadge, "KEY SAVED", ACCENT, "#242118", "#5B4D2B")
            }
            val lastOk = if (st.lastSuccessMs > 0L) ForexFactoryParser.formatIstDateTime(st.lastSuccessMs) else "Never"
            val masked = repo.keyStore.maskKey(savedKey)
            ahMetaTv.text = "Monthly (${st.monthKey} IST): ${st.usedCount} / ${st.hardLimit} used · ${st.remaining} left\nKey: $masked · Last OK: $lastOk"
            tintProgress(ahProgress, st.usedCount, st.hardLimit)
            ahCapValuePill.text = "${st.hardLimit} / mo"
            if (cd != null) {
                ahCooldownTv.text = cd
                ahCooldownTv.visibility = View.VISIBLE
            } else {
                ahCooldownTv.visibility = View.GONE
            }
            val ahErr = st.lastQuotaError ?: st.lastError
            if (!ahErr.isNullOrBlank()) {
                ahErrorTv.text = ahErr
                ahErrorTv.visibility = View.VISIBLE
            } else {
                ahErrorTv.visibility = View.GONE
            }
            ahAck402Btn.visibility = if (st.paymentBlocked402) View.VISIBLE else View.GONE
            syncAhUnsaved()
        }

        ahLimitSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val saved = repo.setApiHubMonthlyLimit(progress + 1)
                    ahCapValuePill.text = "$saved / mo"
                    refreshAhUi()
                    onChanged?.invoke()
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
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
            Toast.makeText(activity, if (ok) "APIHub key saved (no auto-fetch)." else "Failed to encrypt APIHub key.", Toast.LENGTH_SHORT).show()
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
                    is AiNewsResult.Success -> Toast.makeText(activity, "APIHub OK · ${res.data} calendar events today (1 of 80/mo used).", Toast.LENGTH_LONG).show()
                    is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                }
                refreshAhUi()
                onChanged?.invoke()
            }
        }
        ahRemoveBtn.setOnClickListener {
            showNested(
                AlertDialog.Builder(activity)
                    .setTitle("Remove APIHub key?")
                    .setMessage("Cached news, calendar events, bookmarks, and monthly quota count will be preserved.")
                    .setPositiveButton("Remove") { _, _ ->
                        repo.removeApiKey(ProviderKeyType.APIHUB_FOREX_FACTORY)
                        ahInput.setText("")
                        refreshAhUi()
                        onChanged?.invoke()
                    }
                    .setNegativeButton("Cancel", null)
            )
        }
        ahAck402Btn.setOnClickListener {
            showNested(
                AlertDialog.Builder(activity)
                    .setTitle("Clear HTTP 402 block?")
                    .setMessage("Only clear after confirming your APIHub account is on a free quota with no charges. The monthly counter will NOT reset.")
                    .setPositiveButton("Clear Block") { _, _ ->
                        repo.quotaManager.acknowledgeApiHub402Block()
                        refreshAhUi()
                    }
                    .setNegativeButton("Cancel", null)
            )
        }

        ahCard.addView(ahMetaTv)
        ahCard.addView(ahProgress)
        ahCard.addView(ahCapHeader)
        ahCard.addView(ahLimitSeek)
        ahCard.addView(ahCooldownTv)
        ahCard.addView(ahErrorTv)
        ahCard.addView(ahInputRow)
        ahCard.addView(ahUnsavedTv)
        ahCard.addView(ahBtnRow)
        ahCard.addView(ahAck402Btn)
        body.addView(ahCard)

        // ============================================================
        // CARD 2: Google Gemini API (Free Tier Only)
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
            text = "Verified Free-Tier Flash & Flash-Lite models only"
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
        val gmCooldownTv = TextView(activity).apply {
            textSize = 10.5f
            setTextColor(Color.parseColor(WARN_AMBER))
            background = rounded(WARN_BG, 7, "#59451F")
            setPadding(dp(9), dp(5), dp(9), dp(5))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }

        // Segmented model mode selector
        val modeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(BG_SUBCARD, 9, STROKE)
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(36)
            ).apply {
                topMargin = dp(2)
                bottomMargin = dp(8)
            }
        }
        val autoModeTv = TextView(activity).apply {
            text = "Auto Free"
            textSize = 11f
            gravity = Gravity.CENTER
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        val indivModeTv = TextView(activity).apply {
            text = "Manual Model"
            textSize = 11f
            gravity = Gravity.CENTER
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        modeRow.addView(autoModeTv)
        modeRow.addView(indivModeTv)

        // Inline Model Picker Header
        val modelsHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        val modelsHeaderTv = TextView(activity).apply {
            text = "Available Working Models"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(TEXT_SECONDARY))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val refreshModelsBtn = Button(activity).apply {
            text = "Refresh (0 quota)"
            isAllCaps = false
            textSize = 10f
            setTextColor(Color.parseColor(ACCENT))
            background = ripple("#1F2A3C", 7, "#3D4C63")
            minimumHeight = dp(29)
            minHeight = dp(29)
            minimumWidth = 0
            minWidth = 0
            stateListAnimator = null
            setPadding(dp(9), 0, dp(9), 0)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(29))
        }
        modelsHeader.addView(modelsHeaderTv)
        modelsHeader.addView(refreshModelsBtn)

        // Inline working-model cards container (replaces buried popup picker!)
        val modelsListCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }

        // Last request diagnostics strip
        val diagBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(BG_SUBCARD, 8, DIVIDER)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val diagTitleTv = TextView(activity).apply {
            textSize = 9.5f
            setTypeface(null, Typeface.BOLD)
            letterSpacing = 0.04f
            setTextColor(Color.parseColor(TEXT_MUTED))
        }
        val diagBodyTv = TextView(activity).apply {
            textSize = 10.5f
            setTextColor(Color.parseColor(TEXT_SECONDARY))
            setPadding(0, dp(2), 0, 0)
            setLineSpacing(dp(1).toFloat(), 1f)
        }
        diagBox.addView(diagTitleTv)
        diagBox.addView(diagBodyTv)

        // Auto (provider-enforced) toggle row
        val autoCapRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(BG_SUBCARD, 9, DIVIDER)
            setPadding(dp(10), dp(7), dp(8), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(2)
                bottomMargin = dp(6)
            }
        }
        val autoCapTextCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        }
        autoCapTextCol.addView(TextView(activity).apply {
            text = "Auto — let Google enforce limits"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(TEXT_PRIMARY))
        })
        autoCapTextCol.addView(TextView(activity).apply {
            text = "Bypasses local 40/day cap; relies on per-model HTTP 429 cooldowns."
            textSize = 9.5f
            setTextColor(Color.parseColor(TEXT_MUTED))
        })
        val autoCapSwitch = SwitchCompat(activity).apply {
            isChecked = repo.isGeminiProviderEnforced()
            thumbTintList = ColorStateList.valueOf(Color.parseColor(ACCENT))
            trackTintList = ColorStateList.valueOf(Color.parseColor("#3B4B63"))
            contentDescription = "Auto let Google enforce Gemini Free-Tier limits"
        }
        autoCapRow.addView(autoCapTextCol)
        autoCapRow.addView(autoCapSwitch)

        // Daily safety cap row
        val capHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, 0)
        }
        capHeader.addView(TextView(activity).apply {
            text = "Daily safety cap (resets midnight IST)"
            textSize = 11f
            setTextColor(Color.parseColor(TEXT_MUTED))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val capValuePill = badgePill("40 / day", ACCENT, "#221F17", "#52462A")
        capHeader.addView(capValuePill)
        val limitSeek = SeekBar(activity).apply {
            max = QuotaManager.GEMINI_DAILY_HARD_MAX - 1
            progress = (repo.getGeminiDailyLimit() - 1).coerceIn(0, QuotaManager.GEMINI_DAILY_HARD_MAX - 1)
            progressTintList = ColorStateList.valueOf(Color.parseColor(ACCENT))
            thumbTintList = ColorStateList.valueOf(Color.parseColor(ACCENT))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        }

        val gmErrorTv = TextView(activity).apply {
            textSize = 10.5f
            setTextColor(Color.parseColor(ERR_RED))
            background = rounded(ERR_BG, 7, "#5E2A30")
            setPadding(dp(9), dp(6), dp(9), dp(6))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(2)
            }
        }

        val (gmInputRow, gmInput) = buildKeyField(
            "Paste Google AI Studio API key",
            repo.keyStore.getKey(ProviderKeyType.GEMINI).orEmpty()
        )
        val gmUnsavedTv = TextView(activity).apply {
            text = "Unsaved changes — tap Save before testing or refreshing models."
            textSize = 10f
            setTextColor(Color.parseColor(WARN_AMBER))
            visibility = View.GONE
            setPadding(dp(2), dp(4), 0, 0)
        }
        val gmBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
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
            gmUnsavedTv.visibility = if (gmInput.text.toString().trim() != saved) View.VISIBLE else View.GONE
        }

        fun refreshGmUi() {
            val savedKey = repo.keyStore.getKey(ProviderKeyType.GEMINI)
            val hasKey = !savedKey.isNullOrBlank()
            val st = repo.quotaManager.getGeminiState()
            val activeId = repo.getActiveModelIdDisplay()
            val cd = cooldownText(repo.quotaManager.getGeminiModelCooldownUntilMs(activeId))
            when {
                st.stateCorrupted -> applyBadge(gmBadge, "PAUSED", ERR_RED, ERR_BG, "#612B32")
                !hasKey -> applyBadge(gmBadge, "NOT SET", TEXT_MUTED, "#1C2432", STROKE)
                cd != null -> applyBadge(gmBadge, "COOLDOWN", WARN_AMBER, WARN_BG, "#59451F")
                !st.providerEnforced && st.usedCount >= st.configuredLimit -> applyBadge(gmBadge, "CAP REACHED", WARN_AMBER, WARN_BG, "#59451F")
                st.lastSuccessMs > 0L -> applyBadge(gmBadge, "CONNECTED", OK_GREEN, OK_BG, "#1D4A3C")
                else -> applyBadge(gmBadge, "KEY SAVED", ACCENT, "#242118", "#5B4D2B")
            }
            val lastOk = if (st.lastSuccessMs > 0L) ForexFactoryParser.formatIstDateTime(st.lastSuccessMs) else "Never"
            val masked = repo.keyStore.maskKey(savedKey)
            gmMetaTv.text = if (st.providerEnforced) {
                "Daily (${st.dayKey} IST): ${st.usedCount} used · Google-enforced\nKey: $masked · Last OK: $lastOk"
            } else {
                "Daily (${st.dayKey} IST): ${st.usedCount} / ${st.configuredLimit} used · ${st.remaining} left\nKey: $masked · Last OK: $lastOk"
            }
            if (st.providerEnforced) {
                tintProgress(gmProgress, 0, 1)
                gmProgress.visibility = View.GONE
            } else {
                gmProgress.visibility = View.VISIBLE
                tintProgress(gmProgress, st.usedCount, st.configuredLimit)
            }
            capHeader.visibility = if (st.providerEnforced) View.GONE else View.VISIBLE
            limitSeek.visibility = if (st.providerEnforced) View.GONE else View.VISIBLE
            autoCapSwitch.isChecked = st.providerEnforced
            if (cd != null) {
                gmCooldownTv.text = "$activeId · $cd"
                gmCooldownTv.visibility = View.VISIBLE
            } else {
                gmCooldownTv.visibility = View.GONE
            }

            // Segmented mode toggle
            val isAuto = repo.modelSelectionMode == GeminiModelMode.AUTOMATIC
            autoModeTv.background = if (isAuto) rounded(ACCENT, 7) else null
            autoModeTv.setTextColor(Color.parseColor(if (isAuto) ACCENT_DARK else TEXT_MUTED))
            autoModeTv.setTypeface(null, if (isAuto) Typeface.BOLD else Typeface.NORMAL)

            indivModeTv.background = if (!isAuto) rounded(ACCENT, 7) else null
            indivModeTv.setTextColor(Color.parseColor(if (!isAuto) ACCENT_DARK else TEXT_MUTED))
            indivModeTv.setTypeface(null, if (!isAuto) Typeface.BOLD else Typeface.NORMAL)

            // Inline working-models list (strictly available & working verified Free-Tier models ONLY)
            modelsListCol.removeAllViews()
            val cat = repo.getCachedModelCatalogue()
            val workingModels = repo.getWorkingProjectModels()
            val hiddenCount = (cat.models.size - workingModels.size).coerceAtLeast(0)
            val activeId = repo.getActiveModelIdDisplay()
            val refLabel = if (cat.lastRefreshedMs > 0L) {
                "Updated ${ForexFactoryParser.formatIstDateTime(cat.lastRefreshedMs)}"
            } else {
                "Not refreshed yet"
            }
            modelsHeaderTv.text = "Available Working Models (${workingModels.size})"

            if (workingModels.isEmpty()) {
                modelsListCol.addView(TextView(activity).apply {
                    text = if (!hasKey) {
                        "Save your Google AI Studio key, then tap 'Refresh (0 quota)' to load available working models."
                    } else if (cat.lastRefreshedMs <= 0L) {
                        "Tap 'Refresh (0 quota)' to verify which Free-Tier models are active on your project."
                    } else {
                        "No working verified Free-Tier models found ($refLabel). Deprecated (e.g. gemini-2.5-flash) and paid models are excluded."
                    }
                    textSize = 10.5f
                    setTextColor(Color.parseColor(TEXT_MUTED))
                    background = rounded(BG_SUBCARD, 9, STROKE)
                    setPadding(dp(10), dp(9), dp(10), dp(9))
                })
            } else {
                for (m in workingModels) {
                    val isSelected = if (isAuto) m.id == activeId else repo.selectedIndividualModelId == m.id
                    val (roleLabel, roleColor) = roleBadgeLabel(m.id)
                    val card = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = ripple(
                            if (isSelected) "#1F2D42" else BG_SUBCARD,
                            9,
                            if (isSelected) ACCENT else STROKE
                        )
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(6) }
                        setOnClickListener {
                            repo.selectedIndividualModelId = m.id
                            repo.modelSelectionMode = GeminiModelMode.INDIVIDUAL
                            refreshGmUi()
                            onChanged?.invoke()
                        }
                    }
                    val topLine = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val modelCd = cooldownText(repo.quotaManager.getGeminiModelCooldownUntilMs(m.id))
                    topLine.addView(TextView(activity).apply {
                        text = (if (isSelected) "● " else "○ ") + m.displayName
                        textSize = 12f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor(if (isSelected) ACCENT else TEXT_PRIMARY))
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            rightMargin = dp(6)
                        }
                    })
                    if (modelCd != null) {
                        topLine.addView(badgePill("429 WAIT", WARN_AMBER, WARN_BG, "#59451F"))
                    } else {
                        topLine.addView(badgePill(roleLabel, roleColor, "#151D2B", roleColor))
                    }
                    card.addView(topLine)
                    val limits = listOfNotNull(
                        m.inputTokenLimit?.let { "In ${it / 1024}k" },
                        m.outputTokenLimit?.let { "Out ${it / 1024}k" }
                    ).joinToString(" · ")
                    card.addView(TextView(activity).apply {
                        text = "${m.id}" + (if (limits.isNotEmpty()) " · $limits" else "") + "\n${m.tierNote}"
                        textSize = 10f
                        setTextColor(Color.parseColor(TEXT_MUTED))
                        setPadding(dp(13), dp(2), 0, 0)
                    })
                    modelsListCol.addView(card)
                }
                val footNote = buildString {
                    append(refLabel)
                    if (hiddenCount > 0) append(" · $hiddenCount unavailable hidden")
                    append(" · Deprecated/paid models excluded")
                }
                modelsListCol.addView(TextView(activity).apply {
                    text = footNote
                    textSize = 9.5f
                    setTextColor(Color.parseColor("#7D8A9E"))
                    setPadding(dp(2), 0, dp(2), dp(2))
                })
            }

            // Diagnostics strip
            val diag = repo.lastGeminiDiagnostic
            if (diag != null) {
                diagBox.visibility = View.VISIBLE
                diagTitleTv.text = if (diag.ok) "LAST REQUEST · OK" else "LAST REQUEST · FAILED"
                diagTitleTv.setTextColor(Color.parseColor(if (diag.ok) OK_GREEN else ERR_RED))
                val parts = ArrayList<String>()
                parts.add(diag.modelId)
                if (diag.elapsedMs > 0L) parts.add(String.format(Locale.US, "%.1fs", diag.elapsedMs / 1000.0))
                if (diag.httpCode != null) parts.add("HTTP ${diag.httpCode}")
                if (diag.candidateTokens != null || diag.thoughtTokens != null) {
                    val c = diag.candidateTokens ?: 0
                    val t = diag.thoughtTokens ?: 0
                    parts.add("tok out:$c think:$t")
                }
                diag.finishReason?.takeIf { it.isNotBlank() && it != "STOP" }?.let { parts.add("finish:$it") }
                val summary = parts.joinToString(" · ")
                diagBodyTv.text = if (diag.ok) summary else "$summary\n${diag.message}"
            } else {
                diagBox.visibility = View.GONE
            }

            capValuePill.text = "${st.configuredLimit} / day"
            if (!st.lastError.isNullOrBlank()) {
                gmErrorTv.text = st.lastError
                gmErrorTv.visibility = View.VISIBLE
            } else {
                gmErrorTv.visibility = View.GONE
            }
            syncGmUnsaved()
        }

        autoModeTv.setOnClickListener {
            repo.modelSelectionMode = GeminiModelMode.AUTOMATIC
            refreshGmUi()
            onChanged?.invoke()
        }
        indivModeTv.setOnClickListener {
            repo.modelSelectionMode = GeminiModelMode.INDIVIDUAL
            val working = repo.getWorkingProjectModels()
            if (repo.selectedIndividualModelId == null && working.isNotEmpty()) {
                repo.selectedIndividualModelId = working.first().id
            }
            refreshGmUi()
            onChanged?.invoke()
        }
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
                        "Found ${res.data.models.size} working verified Free-Tier model(s) (0 quota used).",
                        Toast.LENGTH_LONG
                    ).show()
                    is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                }
                refreshGmUi()
                onChanged?.invoke()
            }
        }
        autoCapSwitch.setOnCheckedChangeListener { _, checked ->
            repo.setGeminiProviderEnforced(checked)
            refreshGmUi()
            onChanged?.invoke()
        }
        limitSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val saved = repo.setGeminiDailyLimit(progress + 1)
                    capValuePill.text = "$saved / day"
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
            Toast.makeText(activity, if (ok) "Gemini key saved (cache & quota preserved)." else "Failed to encrypt Gemini key.", Toast.LENGTH_SHORT).show()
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
                        Toast.makeText(activity, "Gemini OK via ${res.data.modelId} in $secs (1 request counted).", Toast.LENGTH_LONG).show()
                    }
                    is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                }
                refreshGmUi()
                onChanged?.invoke()
            }
        }
        gmRemoveBtn.setOnClickListener {
            showNested(
                AlertDialog.Builder(activity)
                    .setTitle("Remove Google Gemini key?")
                    .setMessage("Cached analyses, chat history, and daily usage count will be preserved. Gemini requests will stop until a key is added.")
                    .setPositiveButton("Remove") { _, _ ->
                        repo.removeApiKey(ProviderKeyType.GEMINI)
                        gmInput.setText("")
                        refreshGmUi()
                        onChanged?.invoke()
                    }
                    .setNegativeButton("Cancel", null)
            )
        }

        gmCard.addView(gmMetaTv)
        gmCard.addView(gmProgress)
        gmCard.addView(gmCooldownTv)
        gmCard.addView(modeRow)
        gmCard.addView(modelsHeader)
        gmCard.addView(modelsListCol)
        gmCard.addView(diagBox)
        gmCard.addView(autoCapRow)
        gmCard.addView(capHeader)
        gmCard.addView(limitSeek)
        gmCard.addView(gmErrorTv)
        gmCard.addView(gmInputRow)
        gmCard.addView(gmUnsavedTv)
        gmCard.addView(gmBtnRow)
        body.addView(gmCard)

        // ============================================================
        // CARD 3: Context & Local Storage
        // ============================================================
        val prefCard = makeCard()
        prefCard.addView(TextView(activity).apply {
            text = "Context & Local Storage"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(TEXT_PRIMARY))
            setPadding(0, 0, 0, dp(8))
        })

        val switchRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(BG_SUBCARD, 9, STROKE)
            setPadding(dp(11), dp(9), dp(10), dp(9))
        }
        val switchTextCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        }
        switchTextCol.addView(TextView(activity).apply {
            text = "Attach active chart data"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(TEXT_PRIMARY))
        })
        switchTextCol.addView(TextView(activity).apply {
            text = "Includes 24h Smart Hybrid candles, indicators, VP & DWM levels in AI Insights & Assistant."
            textSize = 10.5f
            setTextColor(Color.parseColor(TEXT_MUTED))
            setPadding(0, dp(2), 0, 0)
        })
        val ctxSwitch = SwitchCompat(activity).apply {
            isChecked = repo.autoChartContextEnabled
            thumbTintList = ColorStateList.valueOf(Color.parseColor(ACCENT))
            trackTintList = ColorStateList.valueOf(Color.parseColor("#3B4B63"))
            contentDescription = "Attach active chart data to AI requests"
            setOnCheckedChangeListener { _, checked ->
                repo.autoChartContextEnabled = checked
                onChanged?.invoke()
            }
        }
        switchRow.addView(switchTextCol)
        switchRow.addView(ctxSwitch)
        prefCard.addView(switchRow)

        val cacheCountsTv = TextView(activity).apply {
            text = "Checking local cache…"
            textSize = 10.5f
            setTextColor(Color.parseColor(TEXT_MUTED))
            setPadding(dp(2), dp(10), 0, dp(5))
        }
        prefCard.addView(cacheCountsTv)

        fun refreshCacheCounts() {
            scope.launch {
                val (stories, events, analyses) = repo.getCacheCounts()
                cacheCountsTv.text = "Cached: $stories news · $events calendar events · $analyses AI analyses"
            }
        }

        val clearCacheBtn = Button(activity).apply {
            text = "Clear Cached News, Calendar & Analyses"
            isAllCaps = false
            textSize = 11.5f
            setTextColor(Color.parseColor(TEXT_SECONDARY))
            background = ripple(BG_SUBCARD, 8, STROKE)
            minimumHeight = dp(38)
            minHeight = dp(38)
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(38)
            )
            setOnClickListener {
                scope.launch {
                    val (stories, events, analyses) = repo.getCacheCounts()
                    showNested(
                        AlertDialog.Builder(activity)
                            .setTitle("Clear cached AI News data?")
                            .setMessage("Removes $stories stories, $events calendar events, and $analyses AI analyses.\n\nAPI keys, bookmarks, chat history, and quota counters are preserved.")
                            .setPositiveButton("Clear Cache") { _, _ ->
                                scope.launch {
                                    repo.clearCachedContent(includeBookmarks = false)
                                    Toast.makeText(activity, "Cache cleared. Keys, bookmarks & quotas preserved.", Toast.LENGTH_SHORT).show()
                                    refreshCacheCounts()
                                    onChanged?.invoke()
                                }
                            }
                            .setNegativeButton("Cancel", null)
                    )
                }
            }
        }
        prefCard.addView(clearCacheBtn)
        body.addView(prefCard)

        refreshAhUi()
        refreshGmUi()
        refreshCacheCounts()

        // ---------- BottomSheetDialog Window, Android 16 Insets & Header Drag ----------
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
                    state = BottomSheetBehavior.STATE_EXPANDED
                    skipCollapsed = true
                    isDraggable = false
                }
                sheet.translationY = 0f

                val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop
                fun attachHeaderDrag(target: View) {
                    var downX = 0f
                    var downY = 0f
                    var startY = 0f
                    var dragging = false
                    var vt: VelocityTracker? = null
                    target.setOnTouchListener { view, event ->
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                (sheet.tag as? ValueAnimator)?.cancel()
                                sheet.tag = null
                                downX = event.rawX; downY = event.rawY
                                startY = sheet.translationY; dragging = false
                                vt?.recycle(); vt = VelocityTracker.obtain().also { it.addMovement(event) }
                                true
                            }
                            MotionEvent.ACTION_MOVE -> {
                                vt?.addMovement(event)
                                val dx = event.rawX - downX
                                val dy = event.rawY - downY
                                if (!dragging && dy > touchSlop && dy > kotlin.math.abs(dx) * 1.15f) {
                                    dragging = true
                                    view.parent?.requestDisallowInterceptTouchEvent(true)
                                }
                                if (dragging) sheet.translationY = (startY + dy).coerceAtLeast(0f)
                                true
                            }
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                vt?.addMovement(event)
                                vt?.computeCurrentVelocity(1000)
                                val vy = vt?.yVelocity ?: 0f
                                vt?.recycle(); vt = null
                                if (dragging) {
                                    val dismiss = event.actionMasked == MotionEvent.ACTION_UP &&
                                        (sheet.translationY >= dp(96) || vy >= dp(900))
                                    val endY = if (dismiss) sheet.height.toFloat() else 0f
                                    (sheet.tag as? ValueAnimator)?.cancel()
                                    sheet.tag = ValueAnimator.ofFloat(sheet.translationY, endY).apply {
                                        duration = if (dismiss) 190L else 230L
                                        interpolator = DecelerateInterpolator(1.8f)
                                        addUpdateListener { sheet.translationY = it.animatedValue as Float }
                                        if (dismiss) {
                                            addListener(object : AnimatorListenerAdapter() {
                                                override fun onAnimationEnd(animation: Animator) {
                                                    if (dialog.isShowing && !activity.isFinishing && !activity.isDestroyed) {
                                                        dialog.dismiss()
                                                    }
                                                }
                                            })
                                        }
                                        start()
                                    }
                                } else if (event.actionMasked == MotionEvent.ACTION_UP && view.isClickable) {
                                    view.performClick()
                                }
                                dragging = false
                                view.parent?.requestDisallowInterceptTouchEvent(false)
                                true
                            }
                            else -> true
                        }
                    }
                }
                attachHeaderDrag(handleWrap)
                attachHeaderDrag(header)
                attachHeaderDrag(titleCol)

                val insetTarget = container ?: sheet
                ViewCompat.setOnApplyWindowInsetsListener(insetTarget) { _, insets ->
                    val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                    val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
                    val sysTop = maxOf(
                        insets.getInsets(WindowInsetsCompat.Type.statusBars()).top,
                        insets.getInsets(WindowInsetsCompat.Type.displayCutout()).top
                    )
                    val screenH = activity.resources.displayMetrics.heightPixels
                    val containerH = container?.height ?: 0
                    val hostH = if (containerH > 0) minOf(containerH, screenH) else screenH
                    val padBottom = if (imeBottom > 0) imeBottom else navBottom
                    val availH = (hostH - sysTop - padBottom).coerceAtLeast(dp(220))
                    val targetH = if (imeBottom > 0) availH else ((hostH - sysTop) * 0.90f).toInt().coerceAtLeast(dp(320))
                    behavior.maxHeight = hostH
                    val lp = root.layoutParams
                    if (lp != null && lp.height != targetH) {
                        lp.height = targetH
                        root.layoutParams = lp
                    }
                    if (sheet.paddingBottom != padBottom) {
                        sheet.setPadding(sheet.paddingLeft, sheet.paddingTop, sheet.paddingRight, padBottom)
                    }
                    WindowInsetsCompat.CONSUMED
                }
                ViewCompat.requestApplyInsets(insetTarget)
            }
        }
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
