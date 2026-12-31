package com.oanda.litechart.ainews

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
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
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
import androidx.core.widget.NestedScrollView
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * AI & Data Providers settings sheet managing THREE independent providers:
 *   1. Investing.com (APIHub) — independent encrypted key & monthly counter
 *   2. TradingView (APIHub)   — independent encrypted key & monthly counter
 *   3. Google Gemini API      — Free Tier Flash & Flash-Lite models
 *
 * Security & performance:
 * - FLAG_SECURE protects revealable API keys from screenshots/recents thumbnails.
 * - SeekBars update labels live and persist onStopTrackingTouch() to avoid lag per tick.
 * - Legacy Forex Factory keys are NEVER auto-copied into Investing.com or TradingView.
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
        activeSymbolProvider: (() -> String?)? = null,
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
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(42)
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

        fun roleBadgeLabel(modelId: String): Pair<String, String> = when (modelId) {
            "gemini-3.5-flash-lite" -> "RECOMMENDED" to OK_GREEN
            "gemini-3.8-flash" -> "REASONING" to "#60A5FA"
            "gemini-3.1-flash-lite" -> "ULTRA-FAST" to ACCENT
            "gemini-2.5-flash-lite" -> "LEGACY" to TEXT_MUTED
            else -> "AVAILABLE" to OK_GREEN
        }

        val dialog = BottomSheetDialog(activity)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(BG_SHEET))
            val initH = (activity.resources.displayMetrics.heightPixels * 0.90f).toInt()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, initH)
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
        titleCol.addView(TextView(activity).apply {
            text = "AI & Data Providers"
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(ACCENT))
        })
        titleCol.addView(TextView(activity).apply {
            text = "Independent keys & quotas · Keystore-encrypted · No cloud backup"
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
        // CARD 0: Smart AI Gateway (3-Model Selector, Fallback & Usage)
        // ============================================================
        val gwCard = makeCard()
        val gwHead = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val gwTitleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        }
        gwTitleCol.addView(TextView(activity).apply {
            text = "Smart AI Gateway"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(ACCENT))
        })
        gwTitleCol.addView(TextView(activity).apply {
            text = "Zero-cost free-tier routing · Auto fallback · Per-model usage"
            textSize = 10f
            setTextColor(Color.parseColor(TEXT_MUTED))
        })
        val gwModeBadge = badgePill("AUTO", ACCENT, "#221F17", "#52462A")
        gwHead.addView(gwTitleCol)
        gwHead.addView(gwModeBadge)
        gwCard.addView(gwHead)

        // Strictly 4 choices (Option A): Auto, Gemini 3.5 Flash-Lite, GPT-OSS 120B, Qwen 3.8 27B
        val gwSelectorGrid1 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(34)
            ).apply { topMargin = dp(9); bottomMargin = dp(5) }
        }
        val gwSelectorGrid2 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(34)
            ).apply { bottomMargin = dp(8) }
        }
        val gwModeButtons = LinkedHashMap<GatewaySelectionMode, TextView>()
        val modeChoices = listOf(
            GatewaySelectionMode.AUTO to gwSelectorGrid1,
            GatewaySelectionMode.GPT_OSS_120B to gwSelectorGrid1,
            GatewaySelectionMode.QWEN_3_8_27B to gwSelectorGrid2,
            GatewaySelectionMode.GEMINI to gwSelectorGrid2
        )

        val gwFallbackRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(BG_SUBCARD, 9, DIVIDER)
            setPadding(dp(10), dp(7), dp(8), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val gwFbTextCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        }
        gwFbTextCol.addView(TextView(activity).apply {
            text = "Automatic fallback"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(TEXT_PRIMARY))
        })
        gwFbTextCol.addView(TextView(activity).apply {
            text = "Priority: GPT-OSS 120B → Qwen 3.8 27B → Gemini 3.5 Flash-Lite"
            textSize = 9.5f
            setTextColor(Color.parseColor(TEXT_MUTED))
        })
        val gwFallbackSwitch = SwitchCompat(activity).apply {
            isChecked = repo.autoFallbackEnabled
            thumbTintList = ColorStateList.valueOf(Color.parseColor(ACCENT))
            trackTintList = ColorStateList.valueOf(Color.parseColor("#3B4B63"))
        }
        gwFallbackRow.addView(gwFbTextCol)
        gwFallbackRow.addView(gwFallbackSwitch)

        val gwStatusRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        val gwLastUsedTv = TextView(activity).apply {
            textSize = 10.5f
            setTextColor(Color.parseColor(TEXT_SECONDARY))
            setPadding(dp(2), 0, 0, dp(6))
        }
        var usageExpanded = false
        val gwUsageToggleBtn = Button(activity).apply {
            text = "▾ Show Per-Model Usage & Limits"
            isAllCaps = false
            textSize = 10.5f
            setTextColor(Color.parseColor(ACCENT))
            background = ripple(BG_SUBCARD, 8, STROKE)
            minimumHeight = dp(32)
            minHeight = dp(32)
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(32))
        }
        val gwUsageCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }

        fun modelStatusTriple(modelId: String): Triple<String, String, String> {
            val isGroq = AiGatewayModels.isGroqModel(modelId)
            val keyType = if (isGroq) ProviderKeyType.GROQ else ProviderKeyType.GEMINI
            val provider = if (isGroq) GatewayProvider.GROQ else GatewayProvider.GEMINI
            val keys = repo.keyStore.getKeyList(keyType)
            if (keys.isEmpty()) {
                return if (repo.keyStore.hasUnreadableKeyData(keyType)) Triple("KEY ERR", ERR_RED, ERR_BG)
                else Triple("NO KEY", TEXT_MUTED, "#1C2432")
            }
            val nowMs = System.currentTimeMillis()
            val states = keys.map { repo.quotaManager.getGatewayKeyState(provider, it) }
            val eligibleCount = states.count { it.isEligible(nowMs) }
            if (eligibleCount == 0) {
                return when {
                    states.any { it.cooldownUntilMs > nowMs } -> Triple("COOLDOWN", WARN_AMBER, WARN_BG)
                    states.any { it.paymentBlocked402 } -> Triple("402 STOP", ERR_RED, ERR_BG)
                    states.any { it.authInvalid } -> Triple("AUTH ERR", ERR_RED, ERR_BG)
                    else -> Triple("BLOCKED", ERR_RED, ERR_BG)
                }
            }
            val cd = repo.quotaManager.getModelCooldownUntilMs(modelId)
            if (cd > nowMs) return Triple("COOLDOWN", WARN_AMBER, WARN_BG)
            if (isGroq) {
                val u = repo.quotaManager.getModelUsage(modelId)
                val lim = repo.quotaManager.getGroqLimits(modelId)
                if (u.requestsToday >= lim.rpd || u.totalTokensToday >= lim.tpd) {
                    return Triple("CAP HIT", WARN_AMBER, WARN_BG)
                }
            }
            return Triple("READY", OK_GREEN, OK_BG)
        }

        fun refreshGwUi() {
            val mode = repo.gatewaySelectionMode
            applyBadge(
                gwModeBadge,
                when (mode) {
                    GatewaySelectionMode.AUTO -> "AUTO"
                    GatewaySelectionMode.GEMINI -> "GEMINI"
                    GatewaySelectionMode.GPT_OSS_120B -> "GPT-OSS"
                    GatewaySelectionMode.QWEN_3_8_27B -> "QWEN"
                },
                ACCENT, "#221F17", "#52462A"
            )
            for ((m, tv) in gwModeButtons) {
                val active = m == mode
                tv.background = ripple(if (active) ACCENT else BG_SUBCARD, 8, if (active) ACCENT else STROKE)
                tv.setTextColor(Color.parseColor(if (active) ACCENT_DARK else TEXT_SECONDARY))
                tv.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            }
            gwFallbackSwitch.isChecked = repo.autoFallbackEnabled

            gwStatusRow.removeAllViews()
            val trackedModels = listOf(
                AiGatewayModels.GROQ_GPT_OSS_120B_ID to "GPT-OSS",
                AiGatewayModels.GROQ_QWEN_3_8_27B_ID to "Qwen 3.8",
                AiGatewayModels.GEMINI_DEFAULT_ID to "Gemini 3.5"
            )
            for ((id, shortName) in trackedModels) {
                val (lbl, fg, bg) = modelStatusTriple(id)
                val chip = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    background = rounded(bg, 8, fg)
                    setPadding(dp(4), dp(5), dp(4), dp(5))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        leftMargin = dp(2)
                        rightMargin = dp(2)
                    }
                }
                chip.addView(TextView(activity).apply {
                    text = shortName
                    textSize = 9.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(TEXT_PRIMARY))
                    maxLines = 1
                })
                chip.addView(TextView(activity).apply {
                    text = lbl
                    textSize = 8.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(fg))
                    maxLines = 1
                })
                gwStatusRow.addView(chip)
            }

            val lastModel = repo.lastUsedGatewayModelId?.let { AiGatewayModels.displayNameFor(it) } ?: "None yet"
            val fbState = if (repo.autoFallbackEnabled) "Fallback ON" else "Fallback OFF"
            gwLastUsedTv.text = "Last model: $lastModel · $fbState · Free-tier only"

            gwUsageCol.removeAllViews()
            if (usageExpanded) {
                for (id in AiGatewayModels.ALL_PRIMARY_MODEL_IDS) {
                    val u = repo.quotaManager.getModelUsage(id)
                    val lastOk = if (u.lastSuccessMs > 0L) MarketTextUtils.formatIstDateTime(u.lastSuccessMs) else "Never"
                    val isGroq = AiGatewayModels.isGroqModel(id)
                    val box = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = rounded(BG_SUBCARD, 8, DIVIDER)
                        setPadding(dp(9), dp(7), dp(9), dp(7))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(5) }
                    }
                    box.addView(TextView(activity).apply {
                        text = AiGatewayModels.displayNameFor(id)
                        textSize = 11f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor(ACCENT))
                    })
                    box.addView(TextView(activity).apply {
                        text = "Local today (${u.dayKey}): ${u.requestsToday} req (${u.successToday} OK · ${u.failedToday} fail · ${u.rateLimitErrorsToday}×429)\n" +
                            "Tokens today: ${u.totalTokensToday} (in ${u.inputTokensToday} / out ${u.outputTokensToday})\n" +
                            "All-time: ${u.totalRequests} req · ${u.totalTokensAllTime} tok · Last OK: $lastOk"
                        textSize = 9.5f
                        setTextColor(Color.parseColor(TEXT_SECONDARY))
                        setLineSpacing(dp(1).toFloat(), 1f)
                    })
                    if (isGroq) {
                        val lim = repo.quotaManager.getGroqLimits(id)
                        val snap = repo.quotaManager.getGroqHeaderSnapshot(id)
                        val snapText = if (snap != null) {
                            val rq = snap.remainingRequests?.let { "$it/${snap.limitRequests ?: "?"}" } ?: "?"
                            val tk = snap.remainingTokens?.let { "$it/${snap.limitTokens ?: "?"}" } ?: "?"
                            "Groq remaining: $rq req · $tk tok"
                        } else {
                            "Groq remaining: awaiting first response header"
                        }
                        box.addView(TextView(activity).apply {
                            text = "Configured cap: ${lim.rpm} RPM · ${lim.rpd} RPD · ${lim.tpm} TPM · ${lim.tpd} TPD\n$snapText"
                            textSize = 9.5f
                            setTextColor(Color.parseColor(TEXT_MUTED))
                            setPadding(0, dp(2), 0, 0)
                        })
                    }
                    if (!u.lastError.isNullOrBlank()) {
                        box.addView(TextView(activity).apply {
                            text = "Last error: ${u.lastError}"
                            textSize = 9.5f
                            setTextColor(Color.parseColor(WARN_AMBER))
                            setPadding(0, dp(3), 0, 0)
                        })
                    }
                    gwUsageCol.addView(box)
                }
                gwUsageCol.addView(TextView(activity).apply {
                    text = "Local counters are tracked per model ID and never reset when API keys change."
                    textSize = 9f
                    setTextColor(Color.parseColor(TEXT_MUTED))
                    setPadding(dp(2), dp(2), dp(2), 0)
                })
            }
        }

        for ((m, row) in modeChoices) {
            val tv = TextView(activity).apply {
                text = m.shortLabel
                textSize = 11f
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    leftMargin = dp(2)
                    rightMargin = dp(2)
                }
                setOnClickListener {
                    repo.gatewaySelectionMode = m
                    refreshGwUi()
                    onChanged?.invoke()
                }
            }
            gwModeButtons[m] = tv
            row.addView(tv)
        }
        gwFallbackSwitch.setOnCheckedChangeListener { _, checked ->
            repo.autoFallbackEnabled = checked
            refreshGwUi()
            onChanged?.invoke()
        }
        gwUsageToggleBtn.setOnClickListener {
            usageExpanded = !usageExpanded
            gwUsageCol.visibility = if (usageExpanded) View.VISIBLE else View.GONE
            gwUsageToggleBtn.text = if (usageExpanded) "▴ Hide Per-Model Usage & Limits" else "▾ Show Per-Model Usage & Limits"
            refreshGwUi()
        }

        gwCard.addView(gwSelectorGrid1)
        gwCard.addView(gwSelectorGrid2)
        gwCard.addView(gwFallbackRow)
        gwCard.addView(gwStatusRow)
        gwCard.addView(gwLastUsedTv)
        gwCard.addView(gwUsageToggleBtn)
        gwCard.addView(gwUsageCol)
        body.addView(gwCard)

        // Reusable builder for priority-ordered multi-key APIHub provider cards (Option A)
        fun buildApiHubProviderCard(
            heading: String,
            subtitle: String,
            keyType: ProviderKeyType,
            provider: ApiHubProvider,
            hint: String,
            onTestKey: (rawKey: String, isFirstKey: Boolean, onDone: () -> Unit) -> Unit
        ): Pair<View, () -> Unit> {
            val card = makeCard()
            val head = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val headCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = dp(8)
                }
            }
            headCol.addView(TextView(activity).apply {
                text = heading
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(TEXT_PRIMARY))
            })
            headCol.addView(TextView(activity).apply {
                text = subtitle
                textSize = 10.5f
                setTextColor(Color.parseColor(TEXT_MUTED))
            })
            val badge = badgePill("NOT SET", TEXT_MUTED, "#1C2432", STROKE)
            head.addView(headCol)
            head.addView(badge)
            card.addView(head)

            val metaTv = TextView(activity).apply {
                textSize = 11f
                setTextColor(Color.parseColor(TEXT_SECONDARY))
                setPadding(0, dp(8), 0, 0)
            }
            val poolBar = styledProgress(QuotaManager.APIHUB_MONTHLY_PROVIDER_MAX)
            val capHeader = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(2), 0, 0)
            }
            capHeader.addView(TextView(activity).apply {
                text = "Monthly cap per key (free max: 100 · resets IST)"
                textSize = 10.5f
                setTextColor(Color.parseColor(TEXT_MUTED))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            val initialLimit = repo.quotaManager.getPerKeyMonthlyLimit(provider)
            val capPill = badgePill("$initialLimit / key", ACCENT, "#221F17", "#52462A")
            capHeader.addView(capPill)
            val seek = SeekBar(activity).apply {
                max = QuotaManager.APIHUB_MONTHLY_PROVIDER_MAX - 1
                progress = (initialLimit - 1).coerceIn(0, QuotaManager.APIHUB_MONTHLY_PROVIDER_MAX - 1)
                progressTintList = ColorStateList.valueOf(Color.parseColor(ACCENT))
                thumbTintList = ColorStateList.valueOf(Color.parseColor(ACCENT))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }

            // Priority-ordered individual key slots list
            val slotsCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }

            // Single or comma/newline-separated batch paste input
            val (inputRow, input) = buildKeyField(hint, "")
            val addBtnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(7) }
            }
            val addKeysBtn = actionBtn("+ Add Key(s)", ACCENT_DARK, ACCENT, ACCENT, bold = true)
            val clearAllBtn = actionBtn("Clear All", ERR_RED, "#241920", "#4A2A31")
            addBtnRow.addView(addKeysBtn)
            addBtnRow.addView(clearAllBtn)

            val testingFps = HashSet<String>()

            fun refreshUi() {
                val keys = repo.keyStore.getKeyList(keyType)
                val summary = repo.quotaManager.getPoolSummary(provider, keys)
                val nowMs = System.currentTimeMillis()
                when {
                    summary.totalKeys == 0 && repo.keyStore.hasUnreadableKeyData(keyType) ->
                        applyBadge(badge, "KEYSTORE ERR", ERR_RED, ERR_BG, "#612B32")
                    summary.totalKeys == 0 -> applyBadge(badge, "NOT SET", TEXT_MUTED, "#1C2432", STROKE)
                    summary.eligibleKeys == 0 && summary.any402 -> applyBadge(badge, "402 BLOCKED", ERR_RED, ERR_BG, "#612B32")
                    summary.eligibleKeys == 0 && summary.anyCooldown -> applyBadge(badge, "COOLDOWN", WARN_AMBER, WARN_BG, "#59451F")
                    summary.eligibleKeys == 0 -> applyBadge(badge, "CAP REACHED", WARN_AMBER, WARN_BG, "#59451F")
                    else -> applyBadge(badge, "ACTIVE · ${summary.eligibleKeys}/${summary.totalKeys}", OK_GREEN, OK_BG, "#1D4A3C")
                }
                val rem = (summary.totalLimit - summary.totalUsed).coerceAtLeast(0)
                val activeNote = if (summary.activeKeyIndex >= 0) "Active: Key ${summary.activeKeyIndex + 1}" else "No eligible key (tap Test to re-verify INVALID keys)"
                metaTv.text = when {
                    summary.totalKeys == 0 && repo.keyStore.hasUnreadableKeyData(keyType) ->
                        "Encrypted key data could not be read — re-add your key(s) below."
                    summary.totalKeys == 0 -> "No keys added yet · Paste one key or comma-separated keys below"
                    else -> "Pool: ${summary.totalUsed} / ${summary.totalLimit} used · $rem left · $activeNote"
                }
                tintProgress(poolBar, summary.totalUsed, summary.totalLimit.coerceAtLeast(1))
                capPill.text = "${summary.perKeyLimit} / key"
                clearAllBtn.visibility = if (keys.isNotEmpty()) View.VISIBLE else View.GONE

                slotsCol.removeAllViews()
                for (i in keys.indices) {
                    val rawKey = keys[i]
                    val fp = SecureKeyStore.keyFingerprint(rawKey)
                    val st = repo.quotaManager.getKeyState(provider, rawKey, isFirstKey = (i == 0))
                    val tvSt = if (keyType == ProviderKeyType.APIHUB) {
                        repo.quotaManager.getKeyState(ApiHubProvider.TRADINGVIEW, rawKey, isFirstKey = (i == 0))
                    } else null
                    val cd = cooldownText(maxOf(st.cooldownUntilMs, tvSt?.cooldownUntilMs ?: 0L))
                    val isActive = i == summary.activeKeyIndex
                    val slotCard = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = rounded(if (isActive) "#172538" else BG_SUBCARD, 9, if (isActive) ACCENT else DIVIDER)
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(6) }
                    }
                    val top = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    top.addView(TextView(activity).apply {
                        text = "Key ${i + 1} · ${repo.keyStore.maskKey(rawKey)}"
                        textSize = 11.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor(if (isActive) ACCENT else TEXT_PRIMARY))
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            rightMargin = dp(6)
                        }
                    })
                    val any402 = st.paymentBlocked402 || (tvSt?.paymentBlocked402 == true)
                    val anyAuthInvalid = st.authInvalid || (tvSt?.authInvalid == true)
                    val (pillText, pillFg, pillBg) = when {
                        any402 -> Triple("402 BLOCKED", ERR_RED, ERR_BG)
                        anyAuthInvalid -> Triple("INVALID", ERR_RED, ERR_BG)
                        cd != null -> Triple("429 WAIT", WARN_AMBER, WARN_BG)
                        st.limitReached || st.usedCount >= st.hardLimit -> Triple("CAP REACHED", WARN_AMBER, WARN_BG)
                        isActive -> Triple("ACTIVE", OK_GREEN, OK_BG)
                        st.isEligible(nowMs) -> Triple("BACKUP", TEXT_SECONDARY, "#1C2432")
                        else -> Triple("PAUSED", TEXT_MUTED, "#1C2432")
                    }
                    top.addView(badgePill(pillText, pillFg, pillBg, pillFg))
                    slotCard.addView(top)

                    val slotBar = styledProgress(st.hardLimit)
                    tintProgress(slotBar, st.usedCount, st.hardLimit)
                    slotCard.addView(slotBar)

                    val lastOkMs = maxOf(st.lastSuccessMs, tvSt?.lastSuccessMs ?: 0L)
                    val lastOk = if (lastOkMs > 0L) MarketTextUtils.formatIstDateTime(lastOkMs) else "Never"
                    val errText = st.lastError?.takeIf { it.isNotBlank() } ?: tvSt?.lastError?.takeIf { it.isNotBlank() }
                    val usageLine = if (tvSt != null) {
                        "${st.monthKey}: Inv ${st.usedCount}/${st.hardLimit} · TV ${tvSt.usedCount}/${tvSt.hardLimit} · Last OK: $lastOk"
                    } else {
                        "${st.monthKey}: ${st.usedCount}/${st.hardLimit} used · Last OK: $lastOk"
                    }
                    slotCard.addView(TextView(activity).apply {
                        text = usageLine +
                            (if (cd != null) "\n$cd" else "") +
                            (if (!errText.isNullOrBlank()) "\n$errText" else "")
                        textSize = 9.5f
                        setTextColor(Color.parseColor(if (!errText.isNullOrBlank()) WARN_AMBER else TEXT_MUTED))
                        setPadding(0, 0, 0, dp(6))
                    })

                    val rowBtns = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                    val isTesting = testingFps.contains(fp)
                    rowBtns.addView(Button(activity).apply {
                        text = if (isTesting) "…" else "Test"
                        isAllCaps = false; textSize = 10f; isEnabled = !isTesting
                        setTextColor(Color.parseColor(TEXT_PRIMARY))
                        background = ripple("#222E40", 6, STROKE)
                        minimumHeight = dp(28); minHeight = dp(28); minimumWidth = 0; minWidth = 0
                        stateListAnimator = null; setPadding(dp(9), 0, dp(9), 0)
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(4) }
                        setOnClickListener {
                            testingFps.add(fp); refreshUi()
                            onTestKey(rawKey, i == 0) {
                                testingFps.remove(fp)
                                refreshUi()
                                onChanged?.invoke()
                            }
                        }
                    })
                    if (keys.size > 1) {
                        rowBtns.addView(Button(activity).apply {
                            text = "▲"; textSize = 10f; isEnabled = i > 0
                            setTextColor(Color.parseColor(if (i > 0) TEXT_SECONDARY else "#475569"))
                            background = ripple(BG_CARD, 6, STROKE)
                            minimumHeight = dp(28); minHeight = dp(28); minimumWidth = 0; minWidth = 0
                            stateListAnimator = null; setPadding(dp(8), 0, dp(8), 0)
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(4) }
                            setOnClickListener {
                                repo.keyStore.moveKey(keyType, i, i - 1)
                                refreshUi(); onChanged?.invoke()
                            }
                        })
                        rowBtns.addView(Button(activity).apply {
                            text = "▼"; textSize = 10f; isEnabled = i < keys.lastIndex
                            setTextColor(Color.parseColor(if (i < keys.lastIndex) TEXT_SECONDARY else "#475569"))
                            background = ripple(BG_CARD, 6, STROKE)
                            minimumHeight = dp(28); minHeight = dp(28); minimumWidth = 0; minWidth = 0
                            stateListAnimator = null; setPadding(dp(8), 0, dp(8), 0)
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(4) }
                            setOnClickListener {
                                repo.keyStore.moveKey(keyType, i, i + 1)
                                refreshUi(); onChanged?.invoke()
                            }
                        })
                    }
                    if (any402) {
                        rowBtns.addView(Button(activity).apply {
                            text = "Clear 402"; isAllCaps = false; textSize = 10f
                            setTextColor(Color.parseColor(WARN_AMBER))
                            background = ripple(WARN_BG, 6, "#5C4726")
                            minimumHeight = dp(28); minHeight = dp(28); minimumWidth = 0; minWidth = 0
                            stateListAnimator = null; setPadding(dp(8), 0, dp(8), 0)
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(4) }
                            setOnClickListener {
                                showNested(
                                    AlertDialog.Builder(activity)
                                        .setTitle("Clear HTTP 402 block for Key ${i + 1}?")
                                        .setMessage("Monthly usage count will NOT reset.")
                                        .setPositiveButton("Clear") { _, _ ->
                                            repo.quotaManager.acknowledgeKey402Block(provider, fp)
                                            if (keyType == ProviderKeyType.APIHUB) {
                                                repo.quotaManager.acknowledgeKey402Block(ApiHubProvider.TRADINGVIEW, fp)
                                            }
                                            refreshUi(); onChanged?.invoke()
                                        }
                                        .setNegativeButton("Cancel", null)
                                )
                            }
                        })
                    }
                    rowBtns.addView(View(activity).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
                    rowBtns.addView(Button(activity).apply {
                        text = "Remove"; isAllCaps = false; textSize = 10f
                        setTextColor(Color.parseColor(ERR_RED))
                        background = ripple("#241920", 6, "#4A2A31")
                        minimumHeight = dp(28); minHeight = dp(28); minimumWidth = 0; minWidth = 0
                        stateListAnimator = null; setPadding(dp(8), 0, dp(8), 0)
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28))
                        setOnClickListener {
                            showNested(
                                AlertDialog.Builder(activity)
                                    .setTitle("Remove ${if (keyType == ProviderKeyType.APIHUB) "APIHub" else provider.displayName} Key ${i + 1}?")
                                    .setMessage("This removes the saved key (${repo.keyStore.maskKey(rawKey)}). Monthly usage history for this key fingerprint is preserved.")
                                    .setPositiveButton("Remove") { _, _ ->
                                        repo.keyStore.removeKeyAt(keyType, i)
                                        refreshUi(); onChanged?.invoke()
                                    }
                                    .setNegativeButton("Cancel", null)
                            )
                        }
                    })
                    slotCard.addView(rowBtns)
                    slotsCol.addView(slotCard)
                }
            }

            seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) capPill.text = "${progress + 1} / key"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    val v = (seekBar?.progress ?: 0) + 1
                    repo.quotaManager.setProviderMonthlyLimit(provider, v)
                    if (keyType == ProviderKeyType.APIHUB) {
                        repo.quotaManager.setProviderMonthlyLimit(ApiHubProvider.TRADINGVIEW, v)
                    }
                    refreshUi(); onChanged?.invoke()
                }
            })
            addKeysBtn.setOnClickListener {
                val raw = input.text.toString().trim()
                if (raw.isEmpty()) {
                    Toast.makeText(activity, "Paste one key or comma-separated keys first.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val added = repo.keyStore.addKeysBatch(keyType, raw)
                if (added > 0) {
                    input.setText("")
                    Toast.makeText(activity, "Added $added ${if (keyType == ProviderKeyType.APIHUB) "APIHub" else provider.displayName} key(s).", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(activity, "No new unique keys found (duplicates ignored).", Toast.LENGTH_SHORT).show()
                }
                refreshUi(); onChanged?.invoke()
            }
            clearAllBtn.setOnClickListener {
                showNested(
                    AlertDialog.Builder(activity)
                        .setTitle("Remove all ${if (keyType == ProviderKeyType.APIHUB) "APIHub" else provider.displayName} keys?")
                        .setMessage("Cached data and monthly counters are preserved.")
                        .setPositiveButton("Remove All") { _, _ ->
                            repo.keyStore.removeKey(keyType)
                            refreshUi(); onChanged?.invoke()
                        }
                        .setNegativeButton("Cancel", null)
                )
            }

            card.addView(metaTv)
            card.addView(poolBar)
            card.addView(capHeader)
            card.addView(seek)
            card.addView(slotsCol)
            card.addView(inputRow)
            card.addView(addBtnRow)
            refreshUi()
            return card to ::refreshUi
        }

        // Card 1: Shared APIHub Key Pool (Investing.com + TradingView)
        val (apiHubCard, _) = buildApiHubProviderCard(
            heading = "1. APIHub (Investing.com & TradingView)",
            subtitle = "Calendar, news, analysis & TradingView ideas · Shared key pool",
            keyType = ProviderKeyType.APIHUB,
            provider = ApiHubProvider.INVESTING,
            hint = "Paste APIHub key or key1, key2, key3"
        ) { rawKey, isFirst, done ->
            val activeSym = activeSymbolProvider?.invoke()
            scope.launch {
                val (invRes, tvRes) = coroutineScope {
                    val invDeferred = async { repo.testInvestingKey(rawKey, isFirst) }
                    val tvDeferred = async { repo.testTradingViewKey(rawKey, isFirst, activeSym) }
                    invDeferred.await() to tvDeferred.await()
                }
                if (activity.isFinishing || activity.isDestroyed) return@launch
                val invMsg = when (invRes) {
                    is AiNewsResult.Success -> "Inv OK (${invRes.data} events)"
                    is AiNewsResult.Failure -> "Inv Err: ${invRes.message}"
                }
                val tvMsg = when (tvRes) {
                    is AiNewsResult.Success -> "TV OK (${tvRes.data.second} items for ${tvRes.data.first})"
                    is AiNewsResult.Failure -> "TV Err: ${tvRes.message}"
                }
                Toast.makeText(activity, "$invMsg · $tvMsg", Toast.LENGTH_LONG).show()
                done()
            }
        }
        body.addView(apiHubCard)

        // ============================================================
        // CARD 2: Google Gemini API (Multi-Key Pool + Optional Advanced Models)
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
            text = "Gemini 3.5 Flash-Lite · Priority key pool (comma-separated)"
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

        // Priority-ordered multi-key slots for Gemini
        val gmSlotsCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4); bottomMargin = dp(4) }
        }
        val (gmInputRow, gmInput) = buildKeyField("Paste Gemini key or key1, key2, key3", "")
        val gmBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(7); bottomMargin = dp(8) }
        }
        val gmAddKeysBtn = actionBtn("+ Add Key(s)", ACCENT_DARK, ACCENT, ACCENT, bold = true)
        val gmClearAllBtn = actionBtn("Clear All", ERR_RED, "#241920", "#4A2A31")
        gmBtnRow.addView(gmAddKeysBtn)
        gmBtnRow.addView(gmClearAllBtn)

        // Collapsible Advanced Gemini Models section (Option A)
        var advGeminiExpanded = repo.advancedGeminiCatalogueExpanded
        val advGeminiToggleBtn = Button(activity).apply {
            text = if (advGeminiExpanded) "▴ Hide Advanced Gemini Models" else "▾ Advanced Gemini Models (Optional)"
            isAllCaps = false
            textSize = 10.5f
            setTextColor(Color.parseColor(TEXT_SECONDARY))
            background = ripple(BG_SUBCARD, 8, STROKE)
            minimumHeight = dp(32)
            minHeight = dp(32)
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(32)
            ).apply { bottomMargin = dp(6) }
        }
        val advGeminiBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (advGeminiExpanded) View.VISIBLE else View.GONE
            background = rounded(BG_SUBCARD, 9, DIVIDER)
            setPadding(dp(9), dp(8), dp(9), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }

        val modeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(BG_CARD, 9, STROKE)
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(34)
            ).apply { bottomMargin = dp(8) }
        }
        val autoModeTv = TextView(activity).apply {
            text = "Auto"
            textSize = 11f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        val indivModeTv = TextView(activity).apply {
            text = "Manual Model"
            textSize = 11f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        modeRow.addView(autoModeTv)
        modeRow.addView(indivModeTv)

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
            text = "Refresh"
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

        val modelsListCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        }
        advGeminiBox.addView(modeRow)
        advGeminiBox.addView(modelsHeader)
        advGeminiBox.addView(modelsListCol)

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

        val autoCapRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(BG_SUBCARD, 9, DIVIDER)
            setPadding(dp(10), dp(7), dp(8), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2); bottomMargin = dp(6) }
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
        }
        autoCapRow.addView(autoCapTextCol)
        autoCapRow.addView(autoCapSwitch)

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
        val capValuePill = badgePill("${repo.getGeminiDailyLimit()} / day", ACCENT, "#221F17", "#52462A")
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
            ).apply { topMargin = dp(4); bottomMargin = dp(2) }
        }

        val gmTestingFps = HashSet<String>()

        fun refreshGmUi() {
            val keys = repo.keyStore.getKeyList(ProviderKeyType.GEMINI)
            val hasKey = keys.isNotEmpty()
            val st = repo.quotaManager.getGeminiState()
            val activeId = repo.getActiveModelIdDisplay()
            val cd = cooldownText(repo.quotaManager.getGeminiModelCooldownUntilMs(activeId))
            val nowMs = System.currentTimeMillis()
            val keyStates = keys.map { repo.quotaManager.getGatewayKeyState(GatewayProvider.GEMINI, it) }
            val eligibleCount = keyStates.count { it.isEligible(nowMs) }
            when {
                st.stateCorrupted -> applyBadge(gmBadge, "PAUSED", ERR_RED, ERR_BG, "#612B32")
                !hasKey && repo.keyStore.hasUnreadableKeyData(ProviderKeyType.GEMINI) ->
                    applyBadge(gmBadge, "KEYSTORE ERR", ERR_RED, ERR_BG, "#612B32")
                !hasKey -> applyBadge(gmBadge, "NOT SET", TEXT_MUTED, "#1C2432", STROKE)
                eligibleCount == 0 && keyStates.any { it.cooldownUntilMs > nowMs } ->
                    applyBadge(gmBadge, "COOLDOWN", WARN_AMBER, WARN_BG, "#59451F")
                eligibleCount == 0 && keyStates.any { it.paymentBlocked402 } ->
                    applyBadge(gmBadge, "402 BLOCKED", ERR_RED, ERR_BG, "#612B32")
                eligibleCount == 0 && keyStates.any { it.authInvalid } ->
                    applyBadge(gmBadge, "AUTH FAILED", ERR_RED, ERR_BG, "#612B32")
                eligibleCount == 0 -> applyBadge(gmBadge, "BLOCKED", ERR_RED, ERR_BG, "#612B32")
                cd != null -> applyBadge(gmBadge, "COOLDOWN", WARN_AMBER, WARN_BG, "#59451F")
                !st.providerEnforced && st.usedCount >= st.configuredLimit -> applyBadge(gmBadge, "CAP REACHED", WARN_AMBER, WARN_BG, "#59451F")
                st.lastSuccessMs > 0L -> applyBadge(gmBadge, "ACTIVE · $eligibleCount/${keys.size}", OK_GREEN, OK_BG, "#1D4A3C")
                else -> applyBadge(gmBadge, "SAVED · ${keys.size}", ACCENT, "#242118", "#5B4D2B")
            }
            val lastOk = if (st.lastSuccessMs > 0L) MarketTextUtils.formatIstDateTime(st.lastSuccessMs) else "Never"
            gmMetaTv.text = if (st.providerEnforced) {
                "Daily (${st.dayKey} IST): ${st.usedCount} used · Google-enforced · Last OK: $lastOk"
            } else {
                "Daily (${st.dayKey} IST): ${st.usedCount} / ${st.configuredLimit} used · ${st.remaining} left · Last OK: $lastOk"
            }
            gmProgress.visibility = if (st.providerEnforced) View.GONE else View.VISIBLE
            if (!st.providerEnforced) tintProgress(gmProgress, st.usedCount, st.configuredLimit)
            capHeader.visibility = if (st.providerEnforced) View.GONE else View.VISIBLE
            limitSeek.visibility = if (st.providerEnforced) View.GONE else View.VISIBLE
            autoCapSwitch.isChecked = st.providerEnforced
            gmClearAllBtn.visibility = if (keys.isNotEmpty()) View.VISIBLE else View.GONE
            if (cd != null) {
                gmCooldownTv.text = "$activeId · $cd"
                gmCooldownTv.visibility = View.VISIBLE
            } else {
                gmCooldownTv.visibility = View.GONE
            }

            // Render Gemini priority key slots
            gmSlotsCol.removeAllViews()
            val activeIdx = keyStates.indexOfFirst { it.isEligible(nowMs) }
            for (i in keys.indices) {
                val rawKey = keys[i]
                val ks = keyStates[i]
                val isActive = i == activeIdx
                val slotCard = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(if (isActive) "#172538" else BG_SUBCARD, 9, if (isActive) ACCENT else DIVIDER)
                    setPadding(dp(10), dp(7), dp(10), dp(7))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(5) }
                }
                val top = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                top.addView(TextView(activity).apply {
                    text = "Key ${i + 1} · ${repo.keyStore.maskKey(rawKey)}"
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(if (isActive) ACCENT else TEXT_PRIMARY))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                val (pTxt, pFg, pBg) = when {
                    ks.paymentBlocked402 -> Triple("402 STOP", ERR_RED, ERR_BG)
                    ks.authInvalid -> Triple("INVALID", ERR_RED, ERR_BG)
                    ks.cooldownUntilMs > nowMs -> Triple("429 WAIT", WARN_AMBER, WARN_BG)
                    isActive -> Triple("ACTIVE", OK_GREEN, OK_BG)
                    else -> Triple("BACKUP", TEXT_SECONDARY, "#1C2432")
                }
                top.addView(badgePill(pTxt, pFg, pBg, pFg))
                slotCard.addView(top)
                if (!ks.lastError.isNullOrBlank()) {
                    slotCard.addView(TextView(activity).apply {
                        text = ks.lastError
                        textSize = 9.5f
                        setTextColor(Color.parseColor(WARN_AMBER))
                        setPadding(0, dp(3), 0, dp(3))
                    })
                }
                val rowBtns = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(5), 0, 0)
                }
                val testing = gmTestingFps.contains(ks.fingerprint)
                rowBtns.addView(Button(activity).apply {
                    text = if (testing) "…" else "Test"
                    isAllCaps = false; textSize = 10f; isEnabled = !testing
                    setTextColor(Color.parseColor(TEXT_PRIMARY))
                    background = ripple("#222E40", 6, STROKE)
                    minimumHeight = dp(28); minHeight = dp(28); minimumWidth = 0; minWidth = 0
                    stateListAnimator = null; setPadding(dp(9), 0, dp(9), 0)
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(4) }
                    setOnClickListener {
                        gmTestingFps.add(ks.fingerprint); refreshGmUi()
                        scope.launch {
                            val res = repo.testGeminiConnection(explicitApiKey = rawKey)
                            gmTestingFps.remove(ks.fingerprint)
                            when (res) {
                                is AiNewsResult.Success -> {
                                    val secs = String.format(Locale.US, "%.1fs", res.data.elapsedMs / 1000.0)
                                    Toast.makeText(activity, "Gemini Key ${i + 1} OK (${res.data.modelId}, $secs).", Toast.LENGTH_LONG).show()
                                }
                                is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                            }
                            refreshGmUi(); refreshGwUi(); onChanged?.invoke()
                        }
                    }
                })
                if (keys.size > 1) {
                    rowBtns.addView(Button(activity).apply {
                        text = "▲"; textSize = 10f; isEnabled = i > 0
                        setTextColor(Color.parseColor(if (i > 0) TEXT_SECONDARY else "#475569"))
                        background = ripple(BG_CARD, 6, STROKE)
                        minimumHeight = dp(28); minHeight = dp(28); minimumWidth = 0; minWidth = 0
                        stateListAnimator = null; setPadding(dp(8), 0, dp(8), 0)
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(4) }
                        setOnClickListener { repo.moveProviderKey(ProviderKeyType.GEMINI, i, i - 1); refreshGmUi(); onChanged?.invoke() }
                    })
                    rowBtns.addView(Button(activity).apply {
                        text = "▼"; textSize = 10f; isEnabled = i < keys.lastIndex
                        setTextColor(Color.parseColor(if (i < keys.lastIndex) TEXT_SECONDARY else "#475569"))
                        background = ripple(BG_CARD, 6, STROKE)
                        minimumHeight = dp(28); minHeight = dp(28); minimumWidth = 0; minWidth = 0
                        stateListAnimator = null; setPadding(dp(8), 0, dp(8), 0)
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(4) }
                        setOnClickListener { repo.moveProviderKey(ProviderKeyType.GEMINI, i, i + 1); refreshGmUi(); onChanged?.invoke() }
                    })
                }
                if (ks.paymentBlocked402) {
                    rowBtns.addView(Button(activity).apply {
                        text = "Clear 402"; isAllCaps = false; textSize = 10f
                        setTextColor(Color.parseColor(WARN_AMBER))
                        background = ripple(WARN_BG, 6, "#5C4726")
                        minimumHeight = dp(28); minHeight = dp(28); minimumWidth = 0; minWidth = 0
                        stateListAnimator = null; setPadding(dp(8), 0, dp(8), 0)
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(4) }
                        setOnClickListener {
                            repo.quotaManager.acknowledgeGatewayKey402(GatewayProvider.GEMINI, rawKey)
                            refreshGmUi(); refreshGwUi(); onChanged?.invoke()
                        }
                    })
                }
                rowBtns.addView(View(activity).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
                rowBtns.addView(Button(activity).apply {
                    text = "Remove"; isAllCaps = false; textSize = 10f
                    setTextColor(Color.parseColor(ERR_RED))
                    background = ripple("#241920", 6, "#4A2A31")
                    minimumHeight = dp(28); minHeight = dp(28); minimumWidth = 0; minWidth = 0
                    stateListAnimator = null; setPadding(dp(8), 0, dp(8), 0)
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28))
                    setOnClickListener {
                        showNested(
                            AlertDialog.Builder(activity)
                                .setTitle("Remove Gemini Key ${i + 1}?")
                                .setMessage("Usage history and cached analyses are preserved.")
                                .setPositiveButton("Remove") { _, _ ->
                                    repo.removeProviderKeyAt(ProviderKeyType.GEMINI, i)
                                    refreshGmUi(); refreshGwUi(); onChanged?.invoke()
                                }
                                .setNegativeButton("Cancel", null)
                        )
                    }
                })
                slotCard.addView(rowBtns)
                gmSlotsCol.addView(slotCard)
            }

            val isAuto = repo.modelSelectionMode == GeminiModelMode.AUTOMATIC
            autoModeTv.background = if (isAuto) rounded(ACCENT, 7) else null
            autoModeTv.setTextColor(Color.parseColor(if (isAuto) ACCENT_DARK else TEXT_MUTED))
            autoModeTv.setTypeface(null, if (isAuto) Typeface.BOLD else Typeface.NORMAL)
            indivModeTv.background = if (!isAuto) rounded(ACCENT, 7) else null
            indivModeTv.setTextColor(Color.parseColor(if (!isAuto) ACCENT_DARK else TEXT_MUTED))
            indivModeTv.setTypeface(null, if (!isAuto) Typeface.BOLD else Typeface.NORMAL)

            modelsListCol.removeAllViews()
            val cat = repo.getCachedModelCatalogue()
            val workingModels = repo.getWorkingProjectModels()
            modelsHeaderTv.text = "Available Working Models (${workingModels.size})"
            if (workingModels.isEmpty()) {
                modelsListCol.addView(TextView(activity).apply {
                    text = if (!hasKey) "Add a Google AI Studio key, then tap 'Refresh'."
                    else if (cat.lastRefreshedMs <= 0L) "Tap 'Refresh' to verify active Gemini models."
                    else "No active models found."
                    textSize = 10.5f
                    setTextColor(Color.parseColor(TEXT_MUTED))
                    background = rounded(BG_CARD, 9, STROKE)
                    setPadding(dp(10), dp(9), dp(10), dp(9))
                })
            } else {
                for (m in workingModels) {
                    val isSelected = if (isAuto) m.id == activeId else repo.selectedIndividualModelId == m.id
                    val (roleLabel, roleColor) = roleBadgeLabel(m.id)
                    val card = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = ripple(if (isSelected) "#1F2D42" else BG_CARD, 9, if (isSelected) ACCENT else STROKE)
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(6) }
                        setOnClickListener {
                            repo.selectedIndividualModelId = m.id
                            repo.modelSelectionMode = GeminiModelMode.INDIVIDUAL
                            refreshGmUi(); refreshGwUi(); onChanged?.invoke()
                        }
                    }
                    val topLine = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                    val modelCd = cooldownText(repo.quotaManager.getGeminiModelCooldownUntilMs(m.id))
                    topLine.addView(TextView(activity).apply {
                        text = (if (isSelected) "● " else "○ ") + m.displayName
                        textSize = 12f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor(if (isSelected) ACCENT else TEXT_PRIMARY))
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) }
                    })
                    if (modelCd != null) topLine.addView(badgePill("429 WAIT", WARN_AMBER, WARN_BG, "#59451F"))
                    else topLine.addView(badgePill(roleLabel, roleColor, "#151D2B", roleColor))
                    card.addView(topLine)
                    card.addView(TextView(activity).apply {
                        text = "${m.id}\n${m.tierNote}"
                        textSize = 10f
                        setTextColor(Color.parseColor(TEXT_MUTED))
                        setPadding(dp(13), dp(2), 0, 0)
                    })
                    modelsListCol.addView(card)
                }
            }

            val diag = repo.lastGeminiDiagnostic
            if (diag != null) {
                diagBox.visibility = View.VISIBLE
                diagTitleTv.text = if (diag.ok) "LAST GEMINI REQUEST · OK" else "LAST GEMINI REQUEST · FAILED"
                diagTitleTv.setTextColor(Color.parseColor(if (diag.ok) OK_GREEN else ERR_RED))
                val parts = ArrayList<String>()
                parts.add(diag.modelId)
                if (diag.elapsedMs > 0L) parts.add(String.format(Locale.US, "%.1fs", diag.elapsedMs / 1000.0))
                if (diag.httpCode != null) parts.add("HTTP ${diag.httpCode}")
                diagBodyTv.text = if (diag.ok) parts.joinToString(" · ") else "${parts.joinToString(" · ")}\n${diag.message}"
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
        }

        advGeminiToggleBtn.setOnClickListener {
            advGeminiExpanded = !advGeminiExpanded
            repo.advancedGeminiCatalogueExpanded = advGeminiExpanded
            advGeminiBox.visibility = if (advGeminiExpanded) View.VISIBLE else View.GONE
            advGeminiToggleBtn.text = if (advGeminiExpanded) "▴ Hide Advanced Gemini Models" else "▾ Advanced Gemini Models (Optional)"
        }
        autoModeTv.setOnClickListener {
            repo.modelSelectionMode = GeminiModelMode.AUTOMATIC
            refreshGmUi(); refreshGwUi(); onChanged?.invoke()
        }
        indivModeTv.setOnClickListener {
            repo.modelSelectionMode = GeminiModelMode.INDIVIDUAL
            val working = repo.getWorkingProjectModels()
            if (repo.selectedIndividualModelId == null && working.isNotEmpty()) {
                repo.selectedIndividualModelId = working.first().id
            }
            refreshGmUi(); refreshGwUi(); onChanged?.invoke()
        }
        refreshModelsBtn.setOnClickListener {
            if (!repo.keyStore.hasKey(ProviderKeyType.GEMINI)) {
                Toast.makeText(activity, "Add a Gemini API key first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            refreshModelsBtn.isEnabled = false
            refreshModelsBtn.text = "Loading…"
            scope.launch {
                val res = repo.refreshModelCatalogue()
                refreshModelsBtn.isEnabled = true
                refreshModelsBtn.text = "Refresh"
                when (res) {
                    is AiNewsResult.Success -> Toast.makeText(activity, "Found ${res.data.models.size} active Gemini model(s).", Toast.LENGTH_LONG).show()
                    is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                }
                refreshGmUi(); refreshGwUi(); onChanged?.invoke()
            }
        }
        autoCapSwitch.setOnCheckedChangeListener { _, checked ->
            repo.setGeminiProviderEnforced(checked)
            refreshGmUi(); onChanged?.invoke()
        }
        limitSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) capValuePill.text = "${progress + 1} / day"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val v = (seekBar?.progress ?: 0) + 1
                repo.setGeminiDailyLimit(v)
                refreshGmUi(); onChanged?.invoke()
            }
        })
        gmAddKeysBtn.setOnClickListener {
            val raw = gmInput.text.toString().trim()
            if (raw.isEmpty()) {
                Toast.makeText(activity, "Paste one Gemini key or comma-separated keys first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val added = repo.addProviderKeysBatch(ProviderKeyType.GEMINI, raw)
            if (added > 0) {
                gmInput.setText("")
                Toast.makeText(activity, "Added $added Gemini key(s). Usage history preserved.", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(activity, "No new unique keys found (duplicates ignored).", Toast.LENGTH_SHORT).show()
            }
            refreshGmUi(); refreshGwUi(); onChanged?.invoke()
        }
        gmClearAllBtn.setOnClickListener {
            showNested(
                AlertDialog.Builder(activity)
                    .setTitle("Remove all Google Gemini keys?")
                    .setMessage("Cached analyses, chat history, and usage counters are preserved.")
                    .setPositiveButton("Remove All") { _, _ ->
                        repo.removeApiKey(ProviderKeyType.GEMINI)
                        refreshGmUi(); refreshGwUi(); onChanged?.invoke()
                    }
                    .setNegativeButton("Cancel", null)
            )
        }

        gmCard.addView(gmMetaTv)
        gmCard.addView(gmProgress)
        gmCard.addView(gmCooldownTv)
        gmCard.addView(gmSlotsCol)
        gmCard.addView(gmInputRow)
        gmCard.addView(gmBtnRow)
        gmCard.addView(advGeminiToggleBtn)
        gmCard.addView(advGeminiBox)
        gmCard.addView(diagBox)
        gmCard.addView(autoCapRow)
        gmCard.addView(capHeader)
        gmCard.addView(limitSeek)
        gmCard.addView(gmErrorTv)
        body.addView(gmCard)

        // ============================================================
        // CARD 4: Groq API (Shared Key Pool for GPT-OSS 120B & Qwen 3.8 27B)
        // ============================================================
        val groqCard = makeCard()
        val groqHead = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val groqTitleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        }
        groqTitleCol.addView(TextView(activity).apply {
            text = "3. Groq API (Shared Key Pool)"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(TEXT_PRIMARY))
        })
        groqTitleCol.addView(TextView(activity).apply {
            text = "One shared key pool powers GPT-OSS 120B & Qwen 3.8 27B"
            textSize = 10.5f
            setTextColor(Color.parseColor(TEXT_MUTED))
        })
        val groqBadge = badgePill("NOT SET", TEXT_MUTED, "#1C2432", STROKE)
        groqHead.addView(groqTitleCol)
        groqHead.addView(groqBadge)
        groqCard.addView(groqHead)

        val groqModelsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8); bottomMargin = dp(6) }
        }
        val groqSlotsCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        }
        val (groqInputRow, groqInput) = buildKeyField("Paste Groq key or key1, key2, key3", "")
        val groqBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(7); bottomMargin = dp(8) }
        }
        val groqAddKeysBtn = actionBtn("+ Add Key(s)", ACCENT_DARK, ACCENT, ACCENT, bold = true)
        val groqClearAllBtn = actionBtn("Clear All", ERR_RED, "#241920", "#4A2A31")
        groqBtnRow.addView(groqAddKeysBtn)
        groqBtnRow.addView(groqClearAllBtn)

        var groqLimitsExpanded = false
        val groqLimitsToggleBtn = Button(activity).apply {
            text = "▾ Edit Groq Free-Tier Limits (RPM / RPD / TPM / TPD)"
            isAllCaps = false
            textSize = 10.5f
            setTextColor(Color.parseColor(TEXT_SECONDARY))
            background = ripple(BG_SUBCARD, 8, STROKE)
            minimumHeight = dp(32)
            minHeight = dp(32)
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(32))
        }
        val groqLimitsCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }

        val groqTestingFps = HashSet<String>()

        fun buildGroqLimitEditor(modelId: String): View {
            val lim = repo.quotaManager.getGroqLimits(modelId)
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(BG_SUBCARD, 8, DIVIDER)
                setPadding(dp(9), dp(7), dp(9), dp(7))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            box.addView(TextView(activity).apply {
                text = "${AiGatewayModels.displayNameFor(modelId)} ($modelId)"
                textSize = 10.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(ACCENT))
                setPadding(0, 0, 0, dp(4))
            })
            fun numField(label: String, value: String): Pair<LinearLayout, EditText> {
                val col = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        leftMargin = dp(2); rightMargin = dp(2)
                    }
                }
                col.addView(TextView(activity).apply {
                    text = label; textSize = 9f; setTextColor(Color.parseColor(TEXT_MUTED))
                })
                val et = EditText(activity).apply {
                    inputType = InputType.TYPE_CLASS_NUMBER
                    setText(value)
                    setTextColor(Color.parseColor(TEXT_PRIMARY))
                    textSize = 11f
                    background = rounded(BG_INPUT, 6, STROKE)
                    setPadding(dp(7), dp(4), dp(7), dp(4))
                    isSingleLine = true
                }
                col.addView(et)
                return col to et
            }
            val row1 = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val (rpmV, rpmEt) = numField("RPM", lim.rpm.toString())
            val (rpdV, rpdEt) = numField("RPD", lim.rpd.toString())
            val (tpmV, tpmEt) = numField("TPM", lim.tpm.toString())
            val (tpdV, tpdEt) = numField("TPD", lim.tpd.toString())
            row1.addView(rpmV); row1.addView(rpdV); row1.addView(tpmV); row1.addView(tpdV)
            box.addView(row1)
            box.addView(Button(activity).apply {
                text = "Save ${AiGatewayModels.displayNameFor(modelId)} Limits"
                isAllCaps = false; textSize = 10f
                setTextColor(Color.parseColor(ACCENT))
                background = ripple("#1F2A3C", 6, "#3D4C63")
                minimumHeight = dp(28); minHeight = dp(28); stateListAnimator = null
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(28)
                ).apply { topMargin = dp(6) }
                setOnClickListener {
                    val newLim = GroqRateLimits(
                        rpm = rpmEt.text.toString().toIntOrNull() ?: lim.rpm,
                        rpd = rpdEt.text.toString().toIntOrNull() ?: lim.rpd,
                        tpm = tpmEt.text.toString().toLongOrNull() ?: lim.tpm,
                        tpd = tpdEt.text.toString().toLongOrNull() ?: lim.tpd
                    )
                    repo.quotaManager.setGroqLimits(modelId, newLim)
                    Toast.makeText(activity, "Saved limits for ${AiGatewayModels.displayNameFor(modelId)}.", Toast.LENGTH_SHORT).show()
                    refreshGwUi()
                }
            })
            return box
        }

        fun refreshGroqUi() {
            val keys = repo.keyStore.getKeyList(ProviderKeyType.GROQ)
            val nowMs = System.currentTimeMillis()
            val keyStates = keys.map { repo.quotaManager.getGatewayKeyState(GatewayProvider.GROQ, it) }
            val eligibleCount = keyStates.count { it.isEligible(nowMs) }
            when {
                keys.isEmpty() && repo.keyStore.hasUnreadableKeyData(ProviderKeyType.GROQ) ->
                    applyBadge(groqBadge, "KEYSTORE ERR", ERR_RED, ERR_BG, "#612B32")
                keys.isEmpty() -> applyBadge(groqBadge, "NOT SET", TEXT_MUTED, "#1C2432", STROKE)
                eligibleCount == 0 && keyStates.any { it.cooldownUntilMs > nowMs } ->
                    applyBadge(groqBadge, "COOLDOWN", WARN_AMBER, WARN_BG, "#59451F")
                eligibleCount == 0 && keyStates.any { it.paymentBlocked402 } ->
                    applyBadge(groqBadge, "402 BLOCKED", ERR_RED, ERR_BG, "#612B32")
                eligibleCount == 0 && keyStates.any { it.authInvalid } ->
                    applyBadge(groqBadge, "AUTH FAILED", ERR_RED, ERR_BG, "#612B32")
                eligibleCount == 0 -> applyBadge(groqBadge, "BLOCKED", ERR_RED, ERR_BG, "#612B32")
                keyStates.any { it.lastSuccessMs > 0L } -> applyBadge(groqBadge, "ACTIVE · $eligibleCount/${keys.size}", OK_GREEN, OK_BG, "#1D4A3C")
                else -> applyBadge(groqBadge, "SAVED · ${keys.size}", ACCENT, "#242118", "#5B4D2B")
            }
            groqClearAllBtn.visibility = if (keys.isNotEmpty()) View.VISIBLE else View.GONE

            // Availability pills for both shared Groq models
            groqModelsRow.removeAllViews()
            val verified = repo.getGroqVerifiedAvailableModels()
            for (mId in AiGatewayModels.GROQ_MODEL_IDS) {
                val (sLbl, sFg, _) = when {
                    keys.isEmpty() -> Triple("NO KEY", TEXT_MUTED, "#1C2432")
                    verified.contains(mId) -> Triple("AVAILABLE", OK_GREEN, OK_BG)
                    else -> Triple("UNCHECKED", TEXT_SECONDARY, "#1C2432")
                }
                val chip = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(BG_SUBCARD, 8, DIVIDER)
                    setPadding(dp(9), dp(6), dp(9), dp(6))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        leftMargin = dp(2); rightMargin = dp(2)
                    }
                }
                chip.addView(TextView(activity).apply {
                    text = AiGatewayModels.displayNameFor(mId)
                    textSize = 10.5f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor(TEXT_PRIMARY))
                })
                chip.addView(TextView(activity).apply {
                    text = "$mId · $sLbl"
                    textSize = 8.5f; setTextColor(Color.parseColor(sFg))
                })
                groqModelsRow.addView(chip)
            }

            // Priority-ordered shared Groq key slots
            groqSlotsCol.removeAllViews()
            val activeIdx = keyStates.indexOfFirst { it.isEligible(nowMs) }
            for (i in keys.indices) {
                val rawKey = keys[i]
                val ks = keyStates[i]
                val isActive = i == activeIdx
                val slotCard = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(if (isActive) "#172538" else BG_SUBCARD, 9, if (isActive) ACCENT else DIVIDER)
                    setPadding(dp(10), dp(7), dp(10), dp(7))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(5) }
                }
                val top = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                top.addView(TextView(activity).apply {
                    text = "Key ${i + 1} · ${repo.keyStore.maskKey(rawKey)}"
                    textSize = 11.5f; setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(if (isActive) ACCENT else TEXT_PRIMARY))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                val (pTxt, pFg, pBg) = when {
                    ks.paymentBlocked402 -> Triple("402 STOP", ERR_RED, ERR_BG)
                    ks.authInvalid -> Triple("INVALID", ERR_RED, ERR_BG)
                    ks.cooldownUntilMs > nowMs -> Triple("429 WAIT", WARN_AMBER, WARN_BG)
                    isActive -> Triple("ACTIVE", OK_GREEN, OK_BG)
                    else -> Triple("BACKUP", TEXT_SECONDARY, "#1C2432")
                }
                top.addView(badgePill(pTxt, pFg, pBg, pFg))
                slotCard.addView(top)
                if (!ks.lastError.isNullOrBlank()) {
                    slotCard.addView(TextView(activity).apply {
                        text = ks.lastError; textSize = 9.5f
                        setTextColor(Color.parseColor(WARN_AMBER))
                        setPadding(0, dp(3), 0, dp(3))
                    })
                }
                val rowBtns = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(5), 0, 0)
                }
                val rowBtns2 = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(4), 0, 0)
                }
                val testing = groqTestingFps.contains(ks.fingerprint)
                rowBtns.addView(Button(activity).apply {
                    text = if (testing) "…" else "Test Models"
                    isAllCaps = false; textSize = 10f; isEnabled = !testing
                    setTextColor(Color.parseColor(TEXT_PRIMARY))
                    background = ripple("#222E40", 6, STROKE)
                    minimumHeight = dp(28); minHeight = dp(28); minimumWidth = 0; minWidth = 0
                    stateListAnimator = null; setPadding(dp(8), 0, dp(8), 0)
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(4) }
                    setOnClickListener {
                        groqTestingFps.add(ks.fingerprint); refreshGroqUi()
                        scope.launch {
                            val res = repo.testGroqModels(explicitApiKey = rawKey)
                            groqTestingFps.remove(ks.fingerprint)
                            when (res) {
                                is AiNewsResult.Success -> {
                                    val found = res.data.availableTargetModels
                                    val msg = if (found.size == 2) "Groq OK · Both GPT-OSS 120B & Qwen 3.8 27B active (0 tokens)."
                                    else "Groq OK · Active target models: ${found.joinToString { AiGatewayModels.displayNameFor(it) }.ifBlank { "none found" }} (0 tokens)."
                                    Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                                }
                                is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                            }
                            refreshGroqUi(); refreshGwUi(); onChanged?.invoke()
                        }
                    }
                })
                rowBtns.addView(Button(activity).apply {
                    text = "Ping GPT"
                    isAllCaps = false; textSize = 10f; isEnabled = !testing
                    setTextColor(Color.parseColor(ACCENT))
                    background = ripple("#1F2A3C", 6, "#3D4C63")
                    minimumHeight = dp(28); minHeight = dp(28); minimumWidth = 0; minWidth = 0
                    stateListAnimator = null; setPadding(dp(7), 0, dp(7), 0)
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(4) }
                    setOnClickListener {
                        groqTestingFps.add(ks.fingerprint); refreshGroqUi()
                        scope.launch {
                            val res = repo.testGroqCompletion(modelId = AiGatewayModels.GROQ_GPT_OSS_120B_ID, explicitApiKey = rawKey)
                            groqTestingFps.remove(ks.fingerprint)
                            when (res) {
                                is AiNewsResult.Success -> {
                                    val secs = String.format(Locale.US, "%.1fs", res.data.elapsedMs / 1000.0)
                                    Toast.makeText(activity, "Groq Ping OK · GPT-OSS 120B replied in $secs.", Toast.LENGTH_LONG).show()
                                }
                                is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                            }
                            refreshGroqUi(); refreshGwUi(); onChanged?.invoke()
                        }
                    }
                })
                rowBtns.addView(Button(activity).apply {
                    text = "Ping Qwen"
                    isAllCaps = false; textSize = 10f; isEnabled = !testing
                    setTextColor(Color.parseColor(ACCENT))
                    background = ripple("#1F2A3C", 6, "#3D4C63")
                    minimumHeight = dp(28); minHeight = dp(28); minimumWidth = 0; minWidth = 0
                    stateListAnimator = null; setPadding(dp(7), 0, dp(7), 0)
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28))
                    setOnClickListener {
                        groqTestingFps.add(ks.fingerprint); refreshGroqUi()
                        scope.launch {
                            val res = repo.testGroqCompletion(modelId = AiGatewayModels.GROQ_QWEN_3_8_27B_ID, explicitApiKey = rawKey)
                            groqTestingFps.remove(ks.fingerprint)
                            when (res) {
                                is AiNewsResult.Success -> {
                                    val secs = String.format(Locale.US, "%.1fs", res.data.elapsedMs / 1000.0)
                                    Toast.makeText(activity, "Groq Ping OK · Qwen 3.8 27B replied in $secs.", Toast.LENGTH_LONG).show()
                                }
                                is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                            }
                            refreshGroqUi(); refreshGwUi(); onChanged?.invoke()
                        }
                    }
                })
                if (keys.size > 1) {
                    rowBtns2.addView(Button(activity).apply {
                        text = "▲"; textSize = 10f; isEnabled = i > 0
                        setTextColor(Color.parseColor(if (i > 0) TEXT_SECONDARY else "#475569"))
                        background = ripple(BG_CARD, 6, STROKE)
                        minimumHeight = dp(28); minHeight = dp(28); minimumWidth = 0; minWidth = 0
                        stateListAnimator = null; setPadding(dp(7), 0, dp(7), 0)
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(4) }
                        setOnClickListener { repo.moveProviderKey(ProviderKeyType.GROQ, i, i - 1); refreshGroqUi(); onChanged?.invoke() }
                    })
                    rowBtns2.addView(Button(activity).apply {
                        text = "▼"; textSize = 10f; isEnabled = i < keys.lastIndex
                        setTextColor(Color.parseColor(if (i < keys.lastIndex) TEXT_SECONDARY else "#475569"))
                        background = ripple(BG_CARD, 6, STROKE)
                        minimumHeight = dp(28); minHeight = dp(28); minimumWidth = 0; minWidth = 0
                        stateListAnimator = null; setPadding(dp(7), 0, dp(7), 0)
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(4) }
                        setOnClickListener { repo.moveProviderKey(ProviderKeyType.GROQ, i, i + 1); refreshGroqUi(); onChanged?.invoke() }
                    })
                }
                if (ks.paymentBlocked402) {
                    rowBtns2.addView(Button(activity).apply {
                        text = "Clear 402"; isAllCaps = false; textSize = 10f
                        setTextColor(Color.parseColor(WARN_AMBER))
                        background = ripple(WARN_BG, 6, "#5C4726")
                        minimumHeight = dp(28); minHeight = dp(28); minimumWidth = 0; minWidth = 0
                        stateListAnimator = null; setPadding(dp(7), 0, dp(7), 0)
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply { rightMargin = dp(4) }
                        setOnClickListener {
                            repo.quotaManager.acknowledgeGatewayKey402(GatewayProvider.GROQ, rawKey)
                            refreshGroqUi(); refreshGwUi(); onChanged?.invoke()
                        }
                    })
                }
                rowBtns2.addView(View(activity).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
                rowBtns2.addView(Button(activity).apply {
                    text = "Remove"; isAllCaps = false; textSize = 10f
                    setTextColor(Color.parseColor(ERR_RED))
                    background = ripple("#241920", 6, "#4A2A31")
                    minimumHeight = dp(28); minHeight = dp(28); minimumWidth = 0; minWidth = 0
                    stateListAnimator = null; setPadding(dp(8), 0, dp(8), 0)
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28))
                    setOnClickListener {
                        showNested(
                            AlertDialog.Builder(activity)
                                .setTitle("Remove Groq Key ${i + 1}?")
                                .setMessage("Usage history for GPT-OSS 120B and Qwen 3.8 27B is preserved.")
                                .setPositiveButton("Remove") { _, _ ->
                                    repo.removeProviderKeyAt(ProviderKeyType.GROQ, i)
                                    refreshGroqUi(); refreshGwUi(); onChanged?.invoke()
                                }
                                .setNegativeButton("Cancel", null)
                        )
                    }
                })
                slotCard.addView(rowBtns)
                slotCard.addView(rowBtns2)
                groqSlotsCol.addView(slotCard)
            }

            groqLimitsCol.removeAllViews()
            if (groqLimitsExpanded) {
                for (mId in AiGatewayModels.GROQ_MODEL_IDS) {
                    groqLimitsCol.addView(buildGroqLimitEditor(mId))
                }
            }
        }

        groqLimitsToggleBtn.setOnClickListener {
            groqLimitsExpanded = !groqLimitsExpanded
            groqLimitsCol.visibility = if (groqLimitsExpanded) View.VISIBLE else View.GONE
            groqLimitsToggleBtn.text = if (groqLimitsExpanded) "▴ Hide Groq Free-Tier Limits" else "▾ Edit Groq Free-Tier Limits (RPM / RPD / TPM / TPD)"
            refreshGroqUi()
        }
        groqAddKeysBtn.setOnClickListener {
            val raw = groqInput.text.toString().trim()
            if (raw.isEmpty()) {
                Toast.makeText(activity, "Paste one Groq key or comma-separated keys first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val added = repo.addProviderKeysBatch(ProviderKeyType.GROQ, raw)
            if (added > 0) {
                groqInput.setText("")
                Toast.makeText(activity, "Added $added Groq key(s). Shared by GPT-OSS 120B & Qwen 3.8 27B.", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(activity, "No new unique keys found (duplicates ignored).", Toast.LENGTH_SHORT).show()
            }
            refreshGroqUi(); refreshGwUi(); onChanged?.invoke()
        }
        groqClearAllBtn.setOnClickListener {
            showNested(
                AlertDialog.Builder(activity)
                    .setTitle("Remove all Groq API keys?")
                    .setMessage("Per-model usage history is preserved.")
                    .setPositiveButton("Remove All") { _, _ ->
                        repo.removeApiKey(ProviderKeyType.GROQ)
                        refreshGroqUi(); refreshGwUi(); onChanged?.invoke()
                    }
                    .setNegativeButton("Cancel", null)
            )
        }

        groqCard.addView(groqModelsRow)
        groqCard.addView(groqSlotsCol)
        groqCard.addView(groqInputRow)
        groqCard.addView(groqBtnRow)
        groqCard.addView(groqLimitsToggleBtn)
        groqCard.addView(groqLimitsCol)
        body.addView(groqCard)

        // ============================================================
        // CARD 4: Context & Local Storage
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
            setOnCheckedChangeListener { _, checked ->
                repo.autoChartContextEnabled = checked
                onChanged?.invoke()
            }
        }
        switchRow.addView(switchTextCol)
        switchRow.addView(ctxSwitch)
        prefCard.addView(switchRow)

        // Global Chart Snapshot Timeframe selector (applies to GPT-OSS, Qwen & Gemini)
        val snapTfHeader = TextView(activity).apply {
            text = "Chart Snapshot Timeframe (All AI Models)"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(TEXT_SECONDARY))
            setPadding(0, dp(10), 0, dp(4))
        }
        val snapTfRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(3))
        }
        val snapTfDescTv = TextView(activity).apply {
            textSize = 10f
            setTextColor(Color.parseColor(TEXT_MUTED))
            setPadding(dp(2), 0, 0, dp(2))
        }
        val snapTfButtons = LinkedHashMap<String, TextView>()
        fun syncSnapTfUi() {
            val selected = repo.chartSnapshotTimeframe
            for ((opt, tv) in snapTfButtons) {
                val active = opt == selected
                tv.background = rounded(if (active) ACCENT else BG_SUBCARD, 8, if (active) ACCENT else STROKE)
                tv.setTextColor(Color.parseColor(if (active) ACCENT_DARK else TEXT_MUTED))
                tv.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            }
            snapTfDescTv.text = ChartSnapshotConfig.describe(selected)
        }
        for (opt in ChartSnapshotConfig.ALLOWED_OPTIONS) {
            val tv = TextView(activity).apply {
                text = ChartSnapshotConfig.displayLabel(opt)
                textSize = 10.5f
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(5), dp(10), dp(5))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)
                ).apply { rightMargin = dp(5) }
                setOnClickListener {
                    repo.chartSnapshotTimeframe = opt
                    syncSnapTfUi()
                    onChanged?.invoke()
                }
            }
            snapTfButtons[opt] = tv
            snapTfRow.addView(tv)
        }
        val snapTfScroll = android.widget.HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(snapTfRow)
        }
        syncSnapTfUi()
        prefCard.addView(snapTfHeader)
        prefCard.addView(snapTfScroll)
        prefCard.addView(snapTfDescTv)

        val cacheCountsTv = TextView(activity).apply {
            text = "Checking local cache…"
            textSize = 10.5f
            setTextColor(Color.parseColor(TEXT_MUTED))
            setPadding(dp(2), dp(10), 0, dp(5))
        }
        prefCard.addView(cacheCountsTv)

        fun refreshCacheCounts() {
            scope.launch {
                val (stories, events, ideas) = repo.getCacheCounts()
                cacheCountsTv.text = "Cached: $stories news/analysis · $events calendar events · $ideas TV ideas"
            }
        }

        prefCard.addView(Button(activity).apply {
            text = "Clear Cached News, Calendar, Ideas & Analyses"
            isAllCaps = false
            textSize = 11.5f
            setTextColor(Color.parseColor(TEXT_SECONDARY))
            background = ripple(BG_SUBCARD, 8, STROKE)
            minimumHeight = dp(38)
            minHeight = dp(38)
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(38))
            setOnClickListener {
                scope.launch {
                    val (stories, events, ideas) = repo.getCacheCounts()
                    showNested(
                        AlertDialog.Builder(activity)
                            .setTitle("Clear cached Market AI data?")
                            .setMessage("Removes $stories news/analysis items, $events calendar events, $ideas TV ideas, and cached analyses.\n\nAPI keys, bookmarks, chat history, and quota counters are preserved.")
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
        })
        body.addView(prefCard)

        refreshGwUi()
        refreshGmUi()
        refreshGroqUi()
        refreshCacheCounts()

        // ---------- BottomSheetDialog Window, FLAG_SECURE, Insets & Drag ----------
        dialog.setContentView(root)
        BottomSheetChromeHelper.configureWindow(dialog, secure = true)
        dialog.setOnShowListener {
            BottomSheetChromeHelper.attachBehaviorAndInsets(
                activity = activity,
                dialog = dialog,
                root = root,
                bgSheetHex = BG_SHEET,
                heightRatio = 0.90f,
                dragTargets = listOf(handleWrap, header, titleCol)
            )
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
