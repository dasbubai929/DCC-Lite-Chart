package com.oanda.litechart.ainews

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.Editable
import android.text.InputType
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

/**
 * Main Settings → AI & Data Providers dialog.
 * Strictly manages EXACTLY TWO providers:
 *   1. APIHub Forex Factory (80/month local hard cap)
 *   2. Google Gemini API — Free Tier ONLY (40/day IST hard max)
 *
 * Key replacement rules enforced:
 * - Never wipes cached news, calendar, analyses, or chat history.
 * - Never resets local quota counters.
 * - Never auto-fetches after saving/replacing a key.
 * - Masks keys by default, never logs or copies keys to clipboard.
 */
object AiProviderSettingsDialog {

    private const val BG_CARD = "#1D2736"
    private const val STROKE = "#2E3B4E"
    private const val ACCENT = "#E6D4AC"
    private const val TEXT_PRIMARY = "#F3F4F6"
    private const val TEXT_MUTED = "#9AA6B7"
    private const val OK_GREEN = "#6EE7B7"
    private const val WARN_AMBER = "#FBBF24"
    private const val ERR_RED = "#F87171"

    fun show(activity: Activity, repo: AiNewsRepository, onChanged: (() -> Unit)? = null) {
        if (activity.isFinishing || activity.isDestroyed) return
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        fun dp(v: Int): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics
        ).toInt()

        fun cardBg(): GradientDrawable = GradientDrawable().apply {
            setColor(Color.parseColor(BG_CARD))
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), Color.parseColor(STROKE))
        }

        fun pillBtnBg(fill: String = "#253245", stroke: String = STROKE): RippleDrawable {
            val shape = GradientDrawable().apply {
                setColor(Color.parseColor(fill))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor(stroke))
            }
            return RippleDrawable(ColorStateList.valueOf(Color.parseColor("#33E6D4AC")), shape, shape)
        }

        fun makeActionBtn(label: String, textColor: String = TEXT_PRIMARY, fill: String = "#253245"): Button =
            Button(activity).apply {
                text = label
                isAllCaps = false
                textSize = 11.5f
                setTextColor(Color.parseColor(textColor))
                background = pillBtnBg(fill)
                minimumHeight = dp(34)
                minHeight = dp(34)
                setPadding(dp(10), dp(4), dp(10), dp(4))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(2)
                    rightMargin = dp(2)
                }
            }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        val intro = TextView(activity).apply {
            text = "Strictly zero-cost configuration with exactly two providers. API keys are encrypted with Android Keystore and excluded from backups."
            textSize = 11.5f
            setTextColor(Color.parseColor(TEXT_MUTED))
            setPadding(0, 0, 0, dp(10))
        }
        root.addView(intro)

        // ---------- Provider 1: APIHub Forex Factory ----------
        val ahStatusTv = TextView(activity).apply { textSize = 11.5f }
        val ahUsageTv = TextView(activity).apply { textSize = 11f; setTextColor(Color.parseColor(TEXT_MUTED)) }
        val ahErrorTv = TextView(activity).apply { textSize = 11f; setTextColor(Color.parseColor(ERR_RED)); visibility = View.GONE }
        val ahProgress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = QuotaManager.APIHUB_MONTHLY_LIMIT
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(6)).apply {
                topMargin = dp(4)
                bottomMargin = dp(6)
            }
        }
        val ahInput = EditText(activity).apply {
            hint = "Enter APIHub Bearer key"
            setHintTextColor(Color.parseColor("#6E7B8F"))
            setTextColor(Color.parseColor(TEXT_PRIMARY))
            textSize = 12.5f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(repo.keyStore.getKey(ProviderKeyType.APIHUB_FOREX_FACTORY).orEmpty())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#111722"))
                cornerRadius = dp(6).toFloat()
                setStroke(dp(1), Color.parseColor(STROKE))
            }
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        var ahVisible = false
        val ahToggleBtn = makeActionBtn("Show")
        ahToggleBtn.setOnClickListener {
            ahVisible = !ahVisible
            ahInput.inputType = if (ahVisible) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            ahInput.setSelection(ahInput.text.length)
            ahToggleBtn.text = if (ahVisible) "Hide" else "Show"
        }

        val ahAck402Btn = Button(activity).apply {
            text = "Clear HTTP 402 block (after reviewing account)"
            isAllCaps = false
            textSize = 11f
            setTextColor(Color.parseColor(WARN_AMBER))
            background = pillBtnBg("#2B2418", "#5C4726")
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }

        fun refreshUi() {
            val ahHasKey = repo.keyStore.hasKey(ProviderKeyType.APIHUB_FOREX_FACTORY)
            val ahState = repo.quotaManager.getApiHubState()
            val ahMasked = repo.keyStore.maskKey(repo.keyStore.getKey(ProviderKeyType.APIHUB_FOREX_FACTORY))
            ahStatusTv.text = when {
                ahState.paymentBlocked402 -> "Status: BLOCKED (HTTP 402 payment required)"
                ahState.stateCorrupted -> "Status: PAUSED (quota state error)"
                !ahHasKey -> "Status: Not configured"
                ahState.limitReached -> "Status: Monthly cap reached (${ahState.usedCount}/${ahState.hardLimit})"
                ahState.lastSuccessMs > 0L -> "Status: Connected · $ahMasked"
                else -> "Status: Key saved · $ahMasked"
            }
            ahStatusTv.setTextColor(Color.parseColor(when {
                ahState.paymentBlocked402 || ahState.stateCorrupted -> ERR_RED
                ahState.limitReached -> WARN_AMBER
                ahHasKey && ahState.lastSuccessMs > 0L -> OK_GREEN
                else -> ACCENT
            }))
            val lastOkText = if (ahState.lastSuccessMs > 0L) ForexFactoryParser.formatIstDateTime(ahState.lastSuccessMs) else "Never"
            ahUsageTv.text = "Usage (${ahState.monthKey}): ${ahState.usedCount} / ${ahState.hardLimit} requests (20 safety buffer) · Last OK: $lastOkText"
            ahProgress.progress = ahState.usedCount.coerceIn(0, ahState.hardLimit)
            val ahErr = ahState.lastQuotaError ?: ahState.lastError
            if (!ahErr.isNullOrBlank()) {
                ahErrorTv.text = ahErr
                ahErrorTv.visibility = View.VISIBLE
            } else {
                ahErrorTv.visibility = View.GONE
            }
            ahAck402Btn.visibility = if (ahState.paymentBlocked402) View.VISIBLE else View.GONE
        }

        val ahCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        }
        ahCard.addView(TextView(activity).apply {
            text = "1. APIHub Forex Factory"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(ACCENT))
        })
        ahCard.addView(TextView(activity).apply {
            text = "Economic calendar & Forex Factory news · Shared limit: 80 req/month"
            textSize = 11f
            setTextColor(Color.parseColor(TEXT_MUTED))
            setPadding(0, dp(2), 0, dp(6))
        })
        ahCard.addView(ahStatusTv)
        ahCard.addView(ahUsageTv)
        ahCard.addView(ahProgress)
        ahCard.addView(ahErrorTv)
        ahCard.addView(ahInput)

        val ahBtnRow1 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }
        val ahSaveBtn = makeActionBtn("Save / Replace", ACCENT, "#2B3242")
        val ahTestBtn = makeActionBtn("Test")
        val ahRemoveBtn = makeActionBtn("Remove", ERR_RED)
        ahSaveBtn.setOnClickListener {
            val raw = ahInput.text.toString().trim()
            if (raw.isEmpty()) {
                Toast.makeText(activity, "Enter an APIHub key first, or tap Remove.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val ok = repo.saveApiKey(ProviderKeyType.APIHUB_FOREX_FACTORY, raw)
            Toast.makeText(
                activity,
                if (ok) "APIHub key saved. Cache and quota counter preserved (no auto-fetch)." else "Failed to encrypt key.",
                Toast.LENGTH_SHORT
            ).show()
            refreshUi()
            onChanged?.invoke()
        }
        ahTestBtn.setOnClickListener {
            ahTestBtn.isEnabled = false
            ahTestBtn.text = "Testing…"
            scope.launch {
                val res = repo.testApiHubConnection()
                ahTestBtn.isEnabled = true
                ahTestBtn.text = "Test"
                when (res) {
                    is AiNewsResult.Success -> Toast.makeText(
                        activity,
                        "APIHub OK (${res.data} calendar events today). Counted as 1 request.",
                        Toast.LENGTH_LONG
                    ).show()
                    is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                }
                refreshUi()
                onChanged?.invoke()
            }
        }
        ahRemoveBtn.setOnClickListener {
            AlertDialog.Builder(activity)
                .setTitle("Remove APIHub key?")
                .setMessage("Cached news, calendar data, and monthly quota count will be preserved.")
                .setPositiveButton("Remove") { _, _ ->
                    repo.removeApiKey(ProviderKeyType.APIHUB_FOREX_FACTORY)
                    ahInput.setText("")
                    refreshUi()
                    onChanged?.invoke()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        ahAck402Btn.setOnClickListener {
            AlertDialog.Builder(activity)
                .setTitle("Clear HTTP 402 block?")
                .setMessage("Only clear this after confirming your APIHub account is on a free quota with no accidental charges. The monthly request counter will NOT be reset.")
                .setPositiveButton("Clear Block") { _, _ ->
                    repo.quotaManager.acknowledgeApiHub402Block()
                    refreshUi()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        ahBtnRow1.addView(ahToggleBtn)
        ahBtnRow1.addView(ahSaveBtn)
        ahBtnRow1.addView(ahTestBtn)
        ahBtnRow1.addView(ahRemoveBtn)
        ahCard.addView(ahBtnRow1)
        ahCard.addView(ahAck402Btn)
        root.addView(ahCard)

        // ---------- Provider 2: Google Gemini API (Free Tier ONLY) ----------
        val orStatusTv = TextView(activity).apply { textSize = 11.5f }
        val orUsageTv = TextView(activity).apply { textSize = 11f; setTextColor(Color.parseColor(TEXT_MUTED)) }
        val orModelTv = TextView(activity).apply { textSize = 11f; setTextColor(Color.parseColor(ACCENT)) }
        val orErrorTv = TextView(activity).apply { textSize = 11f; setTextColor(Color.parseColor(ERR_RED)); visibility = View.GONE }
        val orProgress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = QuotaManager.GEMINI_DAILY_HARD_MAX
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(6)).apply {
                topMargin = dp(4)
                bottomMargin = dp(6)
            }
        }
        val orLimitLabel = TextView(activity).apply { textSize = 11f; setTextColor(Color.parseColor(TEXT_MUTED)) }
        val orLimitSeek = SeekBar(activity).apply {
            max = QuotaManager.GEMINI_DAILY_HARD_MAX - 1
            progress = (repo.getGeminiDailyLimit() - 1).coerceIn(0, QuotaManager.GEMINI_DAILY_HARD_MAX - 1)
        }
        val orInput = EditText(activity).apply {
            hint = "Enter Google AI Studio API key"
            setHintTextColor(Color.parseColor("#6E7B8F"))
            setTextColor(Color.parseColor(TEXT_PRIMARY))
            textSize = 12.5f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(repo.keyStore.getKey(ProviderKeyType.GEMINI).orEmpty())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#111722"))
                cornerRadius = dp(6).toFloat()
                setStroke(dp(1), Color.parseColor(STROKE))
            }
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        var orVisible = false
        val orToggleBtn = makeActionBtn("Show")
        orToggleBtn.setOnClickListener {
            orVisible = !orVisible
            orInput.inputType = if (orVisible) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            orInput.setSelection(orInput.text.length)
            orToggleBtn.text = if (orVisible) "Hide" else "Show"
        }

        fun refreshOrUi() {
            val gmHasKey = repo.keyStore.hasKey(ProviderKeyType.GEMINI)
            val gmState = repo.quotaManager.getGeminiState()
            val gmMasked = repo.keyStore.maskKey(repo.keyStore.getKey(ProviderKeyType.GEMINI))
            orStatusTv.text = when {
                gmState.stateCorrupted -> "Status: PAUSED (quota state error)"
                !gmHasKey -> "Status: Not configured"
                gmState.usedCount >= gmState.configuredLimit -> "Status: Daily cap reached (${gmState.usedCount}/${gmState.configuredLimit})"
                gmState.lastSuccessMs > 0L -> "Status: Connected · $gmMasked"
                else -> "Status: Key saved · $gmMasked"
            }
            orStatusTv.setTextColor(Color.parseColor(when {
                gmState.stateCorrupted -> ERR_RED
                gmState.usedCount >= gmState.configuredLimit -> WARN_AMBER
                gmHasKey && gmState.lastSuccessMs > 0L -> OK_GREEN
                else -> ACCENT
            }))
            val lastOk = if (gmState.lastSuccessMs > 0L) ForexFactoryParser.formatIstDateTime(gmState.lastSuccessMs) else "Never"
            orUsageTv.text = "Usage (${gmState.dayKey} IST): ${gmState.usedCount} / ${gmState.configuredLimit} (max 40/day) · Remaining: ${gmState.remaining} · Last OK: $lastOk"
            val cat = repo.getCachedModelCatalogue()
            val modeLabel = if (repo.modelSelectionMode == GeminiModelMode.AUTOMATIC) {
                "Auto Recommended Free: ${repo.getActiveModelIdDisplay()}"
            } else {
                val sel = repo.getSelectedModelInfo()
                if (sel != null) {
                    "Individual: ${sel.displayName} (${sel.id}) · Free Tier verified"
                } else {
                    val rawSel = repo.selectedIndividualModelId
                    if (rawSel != null) "Individual: $rawSel (UNAVAILABLE on project — refresh or switch)" else "Individual: None selected"
                }
            }
            val refLabel = if (cat.lastRefreshedMs > 0L) " · Catalogue: ${ForexFactoryParser.formatIstDateTime(cat.lastRefreshedMs)}" else ""
            orModelTv.text = "$modeLabel$refLabel" +
                (gmState.lastModelId?.let { "\nLast responding model: $it" } ?: "")
            orProgress.max = gmState.configuredLimit
            orProgress.progress = gmState.usedCount.coerceIn(0, gmState.configuredLimit)
            orLimitLabel.text = "Daily AI request limit (1–40, cannot exceed 40): ${gmState.configuredLimit}"
            if (!gmState.lastError.isNullOrBlank()) {
                orErrorTv.text = gmState.lastError
                orErrorTv.visibility = View.VISIBLE
            } else {
                orErrorTv.visibility = View.GONE
            }
        }

        fun showFreeModelPicker() {
            val cat = repo.getCachedModelCatalogue()
            if (cat.models.isEmpty()) {
                Toast.makeText(activity, "Tap 'Refresh Models' first (requires Google AI Studio key) to check Free-Tier models available on your project.", Toast.LENGTH_LONG).show()
                return
            }
            val pickerWrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(6))
            }
            val searchEt = EditText(activity).apply {
                hint = "Search verified Free-Tier Gemini models…"
                setHintTextColor(Color.parseColor("#6E7B8F"))
                setTextColor(Color.parseColor(TEXT_PRIMARY))
                textSize = 12.5f
                isSingleLine = true
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#111722"))
                    cornerRadius = dp(6).toFloat()
                    setStroke(dp(1), Color.parseColor(STROKE))
                }
                setPadding(dp(10), dp(8), dp(10), dp(8))
            }
            val listCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val pickerScroll = ScrollView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (activity.resources.displayMetrics.heightPixels * 0.50f).toInt()
                ).apply { topMargin = dp(8) }
                addView(listCol)
            }
            pickerWrap.addView(searchEt)
            pickerWrap.addView(pickerScroll)

            val pickerDialog = AlertDialog.Builder(activity)
                .setTitle("Select Free-Tier Gemini Model (${cat.models.size})")
                .setView(pickerWrap)
                .setNegativeButton("Close", null)
                .create()

            fun populate(query: String) {
                listCol.removeAllViews()
                val q = query.trim().lowercase(java.util.Locale.US)
                val matches = cat.models.filter {
                    q.isEmpty() ||
                        it.displayName.lowercase(java.util.Locale.US).contains(q) ||
                        it.id.lowercase(java.util.Locale.US).contains(q)
                }
                if (matches.isEmpty()) {
                    listCol.addView(TextView(activity).apply {
                        text = "No verified Free-Tier Gemini models match your search."
                        textSize = 12f
                        setTextColor(Color.parseColor(TEXT_MUTED))
                        setPadding(dp(4), dp(12), dp(4), dp(12))
                    })
                    return
                }
                for (m in matches) {
                    val isSelected = repo.modelSelectionMode == GeminiModelMode.INDIVIDUAL &&
                        repo.selectedIndividualModelId == m.id
                    val card = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor(if (isSelected) "#26364D" else "#151D2B"))
                            cornerRadius = dp(8).toFloat()
                            setStroke(dp(1), Color.parseColor(if (isSelected) ACCENT else STROKE))
                        }
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(6) }
                        setOnClickListener {
                            repo.selectedIndividualModelId = m.id
                            repo.modelSelectionMode = GeminiModelMode.INDIVIDUAL
                            refreshOrUi()
                            onChanged?.invoke()
                            Toast.makeText(activity, "Selected ${m.displayName}", Toast.LENGTH_SHORT).show()
                            pickerDialog.dismiss()
                        }
                    }
                    card.addView(TextView(activity).apply {
                        text = (if (isSelected) "✓ " else "") + m.displayName
                        textSize = 12.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor(if (isSelected) ACCENT else TEXT_PRIMARY))
                    })
                    card.addView(TextView(activity).apply {
                        val inCtx = m.inputTokenLimit?.let { "In: ${it} tok" } ?: ""
                        val outCtx = m.outputTokenLimit?.let { "Out: ${it} tok" } ?: ""
                        val limits = listOf(inCtx, outCtx).filter { it.isNotEmpty() }.joinToString(" · ")
                        text = "${m.id}\n${m.tierNote}" + (if (limits.isNotEmpty()) "\n$limits" else "") +
                            "\nCapabilities: generateContent · Available on your project"
                        textSize = 10.5f
                        setTextColor(Color.parseColor(TEXT_MUTED))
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
            pickerDialog.show()
        }

        val modelBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
                bottomMargin = dp(6)
            }
        }
        val autoModeBtn = makeActionBtn("Auto Free", ACCENT, "#2B3242")
        val pickModelBtn = makeActionBtn("Pick Free AI")
        val refreshModelsBtn = makeActionBtn("Refresh Models")
        autoModeBtn.setOnClickListener {
            repo.modelSelectionMode = GeminiModelMode.AUTOMATIC
            refreshOrUi()
            onChanged?.invoke()
            Toast.makeText(activity, "Switched to Automatic Recommended Free Model.", Toast.LENGTH_SHORT).show()
        }
        pickModelBtn.setOnClickListener { showFreeModelPicker() }
        refreshModelsBtn.setOnClickListener {
            refreshModelsBtn.isEnabled = false
            refreshModelsBtn.text = "Loading…"
            scope.launch {
                val res = repo.refreshModelCatalogue()
                refreshModelsBtn.isEnabled = true
                refreshModelsBtn.text = "Refresh Models"
                when (res) {
                    is AiNewsResult.Success -> Toast.makeText(
                        activity,
                        "Found ${res.data.models.size} verified Free-Tier Gemini model(s) on your project (0 AI quota used).",
                        Toast.LENGTH_LONG
                    ).show()
                    is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                }
                refreshOrUi()
                onChanged?.invoke()
            }
        }
        modelBtnRow.addView(autoModeBtn)
        modelBtnRow.addView(pickModelBtn)
        modelBtnRow.addView(refreshModelsBtn)

        orLimitSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val saved = repo.setGeminiDailyLimit(progress + 1)
                    orLimitLabel.text = "Daily AI request limit (1–40, cannot exceed 40): $saved"
                    refreshOrUi()
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val orCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        }
        orCard.addView(TextView(activity).apply {
            text = "2. Google Gemini API (Free Tier Only)"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(ACCENT))
        })
        orCard.addView(TextView(activity).apply {
            text = "Verified Flash / Flash-Lite Free Tier only · No billing · No paid fallback"
            textSize = 11f
            setTextColor(Color.parseColor(TEXT_MUTED))
            setPadding(0, dp(2), 0, dp(6))
        })
        orCard.addView(orStatusTv)
        orCard.addView(orModelTv)
        orCard.addView(modelBtnRow)
        orCard.addView(orUsageTv)
        orCard.addView(orProgress)
        orCard.addView(orLimitLabel)
        orCard.addView(orLimitSeek)
        orCard.addView(orErrorTv)
        orCard.addView(orInput)

        val orBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }
        val orSaveBtn = makeActionBtn("Save / Replace", ACCENT, "#2B3242")
        val orTestBtn = makeActionBtn("Test")
        val orRemoveBtn = makeActionBtn("Remove", ERR_RED)
        orSaveBtn.setOnClickListener {
            val raw = orInput.text.toString().trim()
            if (raw.isEmpty()) {
                Toast.makeText(activity, "Enter a Google AI Studio API key first, or tap Remove.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val ok = repo.saveApiKey(ProviderKeyType.GEMINI, raw)
            Toast.makeText(
                activity,
                if (ok) "Gemini key saved. Cache, history, and daily cap preserved." else "Failed to encrypt key.",
                Toast.LENGTH_SHORT
            ).show()
            refreshOrUi()
            onChanged?.invoke()
        }
        orTestBtn.setOnClickListener {
            orTestBtn.isEnabled = false
            orTestBtn.text = "Testing…"
            scope.launch {
                val res = repo.testGeminiConnection()
                orTestBtn.isEnabled = true
                orTestBtn.text = "Test"
                when (res) {
                    is AiNewsResult.Success -> {
                        Toast.makeText(activity, "Google Gemini OK via ${res.data.modelId}. Counted as 1 request.", Toast.LENGTH_LONG).show()
                    }
                    is AiNewsResult.Failure -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                }
                refreshOrUi()
                onChanged?.invoke()
            }
        }
        orRemoveBtn.setOnClickListener {
            AlertDialog.Builder(activity)
                .setTitle("Remove Google Gemini key?")
                .setMessage("Cached analyses, chat history, and daily usage count will be preserved. Gemini requests will stop until a key is added.")
                .setPositiveButton("Remove") { _, _ ->
                    repo.removeApiKey(ProviderKeyType.GEMINI)
                    orInput.setText("")
                    refreshOrUi()
                    onChanged?.invoke()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        orBtnRow.addView(orToggleBtn)
        orBtnRow.addView(orSaveBtn)
        orBtnRow.addView(orTestBtn)
        orBtnRow.addView(orRemoveBtn)
        orCard.addView(orBtnRow)
        root.addView(orCard)

        // ---------- Behavior & Cache Controls ----------
        val ctxCheck = CheckBox(activity).apply {
            text = "Automatic chart context (use active symbol & timeframe as relevance hint)"
            textSize = 12f
            setTextColor(Color.parseColor(TEXT_PRIMARY))
            isChecked = repo.autoChartContextEnabled
            setOnCheckedChangeListener { _, checked ->
                repo.autoChartContextEnabled = checked
                onChanged?.invoke()
            }
        }
        root.addView(ctxCheck)

        val clearCacheBtn = Button(activity).apply {
            text = "Clear Cached News, Calendar & AI Analyses (keep keys & quota)"
            isAllCaps = false
            textSize = 11.5f
            setTextColor(Color.parseColor(TEXT_MUTED))
            background = pillBtnBg("#182130")
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
            setOnClickListener {
                AlertDialog.Builder(activity)
                    .setTitle("Clear cached AI News data?")
                    .setMessage("Removes cached news stories, calendar events, and AI analyses. Your API keys, bookmarks, and quota counters are NOT affected.")
                    .setPositiveButton("Clear Cache") { _, _ ->
                        scope.launch {
                            repo.clearCachedContent(includeBookmarks = false)
                            Toast.makeText(activity, "Cache cleared. Keys and quotas preserved.", Toast.LENGTH_SHORT).show()
                            onChanged?.invoke()
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
        root.addView(clearCacheBtn)

        refreshUi()
        refreshOrUi()

        val scroll = ScrollView(activity).apply { addView(root) }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("AI & Data Providers")
            .setView(scroll)
            .setPositiveButton("Done", null)
            .create()
        dialog.setOnDismissListener { scope.cancel() }
        dialog.show()
    }
}
