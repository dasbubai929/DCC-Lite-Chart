package com.oanda.litechart

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipData
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private class Market(var symbol: String, var name: String)

    private lateinit var webView: WebView
    private lateinit var statusDot: View
    private var statusPulseAnimator: ObjectAnimator? = null
    private lateinit var symbolBtn: TextView
    private lateinit var alertBtn: FrameLayout
    private lateinit var alertBadgeTv: TextView
    private lateinit var reloadBtn: ImageButton
    private var hasResumedOnce = false
    private lateinit var timeframeBtn: TextView
    private val oanda by lazy { OandaClient(applicationContext) }

    private var streamJob: Job? = null
    private var dataJob: Job? = null
    private var mtfJob: Job? = null
    private var vpJob: Job? = null
    private var prefetchJob: Job? = null
    private var watchlistQuoteJob: Job? = null
    private lateinit var syncBar: View
    private var syncBarAnimator: ObjectAnimator? = null
    private var lastFeedSyncAtMs: Long = 0L
    private var lastJsErrorToastMsg: String = ""
    private var lastJsErrorToastAtMs: Long = 0L
    private var currentHistoryCount: Int = 10000

    private fun formatPriceForSymbol(symbol: String, price: Double): String {
        val up = symbol.uppercase()
        val dec = when {
            up.contains("JPY") -> 3
            up.startsWith("XAG") -> 3
            up.startsWith("XAU") || up.contains("US30") || up.contains("NAS100") || up.contains("SPX500") || oanda.isCryptoSymbol(up) || price > 50.0 -> 2
            else -> 5
        }
        return String.format(java.util.Locale.US, "%.${dec}f", price)
    }
    private var currentVpLookbackBars: Int = 360
    private var currentVpSourceTf: String = "M1"
    private var streamKey = ""
    private var streamGen = 0
    private var loadedKey = ""
    private var pageReady = false
    private var pendingBackupJson: String? = null
    private val backupExportRequest = 7401
    private val backupImportRequest = 7402
    private var apiDialogShowing = false
    private var lastPromptedMarketKey = ""

    private val markets = mutableListOf<Market>()
    private var currentMarketIdx = 0
    private var currentTf = "M5"
    private var latestKnownPrice = 0.0
    private val timeframes = listOf("M1", "M5", "M15", "M30", "H1", "H4", "D")

    private var lastFlush = 0L
    private var tkHi = 0.0
    private var tkLo = 0.0
    private var tkVolume = 0.0
    private var tkHas = false

    private val alertReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncAlertsToChart()
            updateAlertBadge()
        }
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun prefs() = getSharedPreferences("oanda_prefs", Context.MODE_PRIVATE)

    private fun pill(color: String, radiusDp: Int, strokeColor: String? = null): GradientDrawable {
        return GradientDrawable().apply {
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(color))
            if (strokeColor != null) setStroke(dp(1), Color.parseColor(strokeColor))
        }
    }

    private fun ripplePill(color: String, radiusDp: Int, strokeColor: String? = null, rippleColor: String = "#33E6D4AC"): RippleDrawable {
        val content = pill(color, radiusDp, strokeColor)
        val mask = pill("#FFFFFF", radiusDp)
        return RippleDrawable(ColorStateList.valueOf(Color.parseColor(rippleColor)), content, mask)
    }

    private fun animateButtonText(tv: TextView, newText: String) {
        if (tv.text.toString() == newText) return
        tv.animate().cancel()
        tv.animate().alpha(0.55f).setDuration(65L).withEndAction {
            tv.text = newText
            tv.animate().alpha(1f).setDuration(120L).setInterpolator(DecelerateInterpolator()).start()
        }.start()
    }

    private fun setSyncingIndicator(active: Boolean) {
        if (!::syncBar.isInitialized) return
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (active) {
                syncBar.visibility = View.VISIBLE
                syncBar.animate().cancel()
                syncBar.animate().alpha(1f).setDuration(140L).start()
                if (syncBarAnimator == null) {
                    val parentW = (syncBar.parent as? View)?.width?.toFloat()?.takeIf { it > 0f }
                        ?: resources.displayMetrics.widthPixels.toFloat()
                    syncBarAnimator = ObjectAnimator.ofFloat(syncBar, View.TRANSLATION_X, -parentW * 0.45f, parentW).apply {
                        duration = 920L
                        repeatCount = ValueAnimator.INFINITE
                        interpolator = AccelerateDecelerateInterpolator()
                    }
                }
                if (syncBarAnimator?.isRunning != true) syncBarAnimator?.start()
            } else {
                syncBar.animate().cancel()
                syncBar.animate().alpha(0f).setDuration(180L).withEndAction {
                    syncBarAnimator?.cancel()
                    syncBar.visibility = View.INVISIBLE
                }.start()
            }
            if (pageReady) {
                webView.evaluateJavascript("window.setChartSyncing && window.setChartSyncing($active);", null)
            }
        }
    }

    private fun showTimeframeSheet() {
        val dialog = BottomSheetDialog(this)
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill("#151D29", 18, "#2A3648")
            setPadding(dp(16), dp(12), dp(16), dp(22))
        }
        val handle = View(this).apply {
            background = pill("#4A5668", 3)
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
        }
        val title = TextView(this).apply {
            text = "Timeframe"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E6D4AC"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        timeframes.forEachIndexed { index, tf ->
            val selected = tf == currentTf
            val chip = TextView(this).apply {
                text = tf
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(if (selected) "#141A24" else "#D8DEE7"))
                gravity = Gravity.CENTER
                minHeight = dp(42)
                background = ripplePill(
                    if (selected) "#E6D4AC" else "#202B3B",
                    10,
                    if (selected) "#E6D4AC" else "#344154"
                )
                layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                    if (index > 0) leftMargin = dp(6)
                }
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    selectTimeframe(tf)
                    dialog.dismiss()
                }
            }
            row.addView(chip)
        }
        sheet.addView(handle)
        sheet.addView(title)
        sheet.addView(row)
        dialog.setContentView(sheet)
        dialog.setOnShowListener {
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundColor(Color.TRANSPARENT)
        }
        dialog.show()
    }

    private fun js(code: String) {
        if (pageReady) webView.evaluateJavascript(code, null)
    }

    // ---------------- Markets ----------------

    private fun defaultMarkets(): MutableList<Market> {
        val syms = listOf(
            "XAU_USD", "XAG_USD", "EUR_USD", "GBP_USD", "USD_JPY", "AUD_USD", "USD_CAD", "GBP_JPY",
            "NAS100_USD", "US30_USD", "SPX500_USD", "BTC_USD", "ETH_USD"
        )
        return syms.map { Market(it, it) }.toMutableList()
    }

    private fun loadMarkets() {
        markets.clear()
        val raw = prefs().getString("markets_v1", null)
        if (raw != null) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    markets.add(Market(o.getString("s"), o.getString("n")))
                }
            } catch (e: Exception) {
                markets.clear()
            }
        }
        if (markets.isEmpty()) markets.addAll(defaultMarkets())
    }

    private fun saveMarkets() {
        val arr = JSONArray()
        for (m in markets) {
            arr.put(JSONObject().apply {
                put("s", m.symbol)
                put("n", m.name)
            })
        }
        prefs().edit().putString("markets_v1", arr.toString()).apply()
    }

    private fun selectMarket(idx: Int, forceReload: Boolean = false) {
        if (idx < 0 || idx >= markets.size) return
        val prevSym = markets.getOrNull(currentMarketIdx)?.symbol
        currentMarketIdx = idx
        val m = markets[idx]
        if (m.symbol != prevSym) {
            latestKnownPrice = oanda.getCachedWatchlistQuote(isLiveAccount(), m.symbol)?.price ?: 0.0
        }
        animateButtonText(symbolBtn, "${m.name} \u25BE")
        prefs().edit().putString("last_symbol", m.symbol).apply()
        updateAlertBadge()
        reloadFeed(forceReload)
    }

    private fun selectTimeframe(tf: String) {
        currentTf = tf
        prefs().edit().putString("last_tf", tf).apply()
        animateButtonText(timeframeBtn, "$tf  ▾")
        reloadFeed(false)
    }

    // ---------------- Swipe-up BottomSheet Symbol Selector ----------------

    private fun showSymbolBottomSheet() {
        prefetchForWatchlistSheet()
        val dialog = BottomSheetDialog(this)
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#181B22"))
            setPadding(dp(16), dp(10), dp(16), dp(16))
        }

        val handle = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
            background = pill("#3B4252", 2)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val title = TextView(this).apply {
            text = "Watchlist & Symbols"
            setTextColor(Color.parseColor("#F3F4F6"))
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val addBtn = TextView(this).apply {
            text = "+ Add"
            setTextColor(Color.parseColor("#171A20"))
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            background = pill("#E0D2B8", 8)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener {
                dialog.dismiss()
                showAddDialog()
            }
        }
        header.addView(title)
        header.addView(addBtn)

        // Drag-to-dismiss is deliberately scoped to the visible selector header.
        // The symbol list and search field never participate in this gesture.
        fun installHeaderDrag(target: View, sheetView: View) {
            val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
            var downX = 0f
            var downY = 0f
            var startTranslationY = 0f
            var dragging = false
            var velocityTracker: VelocityTracker? = null

            target.setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX
                        downY = event.rawY
                        startTranslationY = sheetView.translationY
                        dragging = false
                        velocityTracker?.recycle()
                        velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        velocityTracker?.addMovement(event)
                        val dx = event.rawX - downX
                        val dy = event.rawY - downY
                        if (!dragging && dy > touchSlop && dy > kotlin.math.abs(dx) * 1.15f) {
                            dragging = true
                            view.parent?.requestDisallowInterceptTouchEvent(true)
                        }
                        if (dragging) {
                            sheetView.translationY = (startTranslationY + dy).coerceAtLeast(0f)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        velocityTracker?.addMovement(event)
                        velocityTracker?.computeCurrentVelocity(1000)
                        val velocityY = velocityTracker?.yVelocity ?: 0f
                        velocityTracker?.recycle()
                        velocityTracker = null

                        if (dragging) {
                            val distance = sheetView.translationY
                            val dismiss = event.actionMasked == MotionEvent.ACTION_UP &&
                                (distance >= dp(96) || velocityY >= dp(900))
                            val endY = if (dismiss) sheetView.height.toFloat() else 0f
                            ValueAnimator.ofFloat(sheetView.translationY, endY).apply {
                                duration = if (dismiss) 190L else 230L
                                interpolator = DecelerateInterpolator(1.8f)
                                addUpdateListener { animator ->
                                    sheetView.translationY = animator.animatedValue as Float
                                }
                                if (dismiss) {
                                    addListener(object : android.animation.AnimatorListenerAdapter() {
                                        override fun onAnimationEnd(animation: android.animation.Animator) {
                                            dialog.dismiss()
                                        }
                                    })
                                }
                                start()
                            }
                        } else if (event.actionMasked == MotionEvent.ACTION_UP && view.isClickable) {
                            // Preserve the + Add tap while allowing a drag to take over.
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

        val searchInput = EditText(this).apply {
            hint = "Search symbol (e.g. XAU, BTC, EUR)..."
            setHintTextColor(Color.parseColor("#6B7280"))
            setTextColor(Color.parseColor("#F3F4F6"))
            textSize = 13.5f
            background = pill("#222631", 10, "#323846")
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(360))
            isFillViewport = true
            isNestedScrollingEnabled = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listContainer)

        val quoteViews = HashMap<String, Pair<TextView, TextView>>()
        fun applyQuoteToViews(symbol: String, isSelected: Boolean, quote: OandaClient.WatchlistQuote?) {
            val pair = quoteViews[symbol] ?: return
            val (pView, pctView) = pair
            val price = if (isSelected && latestKnownPrice > 0.0) latestKnownPrice else quote?.price
            if (price != null && price.isFinite() && price > 0.0) {
                pView.text = formatPriceForSymbol(symbol, price)
                pView.setTextColor(Color.parseColor(if (isSelected) "#E0D2B8" else "#C9D1DC"))
            } else {
                pView.text = "\u2014"
                pView.setTextColor(Color.parseColor("#6B7280"))
            }
            val prevClose = quote?.prevClose?.takeIf { it.isFinite() && it > 0.0 }
            val changeAbs = if (price != null && price.isFinite() && price > 0.0 && prevClose != null) {
                price - prevClose
            } else {
                quote?.changeAbs
            }
            val pct = if (changeAbs != null && prevClose != null) {
                (changeAbs / prevClose) * 100.0
            } else {
                quote?.changePct
            }
            if (changeAbs != null && changeAbs.isFinite() && pct != null && pct.isFinite()) {
                val absSign = if (changeAbs >= 0.0) "+" else "-"
                val pctSign = if (pct >= 0.0) "+" else "-"
                val absFormatted = formatPriceForSymbol(symbol, kotlin.math.abs(changeAbs))
                val pctFormatted = String.format(java.util.Locale.US, "%.2f%%", kotlin.math.abs(pct))
                val colHex = when {
                    pct > 0.004 -> "#4F9B75"
                    pct < -0.004 -> "#C86E74"
                    else -> "#8B949E"
                }
                pctView.text = "$absSign$absFormatted ($pctSign$pctFormatted)"
                pctView.setTextColor(Color.parseColor(colHex))
                pctView.visibility = View.VISIBLE
            } else {
                pctView.text = ""
                pctView.visibility = View.GONE
            }
        }

        fun populateList(filter: String) {
            listContainer.removeAllViews()
            quoteViews.clear()
            val q = filter.trim().uppercase()
            val isLive = isLiveAccount()
            var matchCount = 0
            markets.forEachIndexed { idx, m ->
                if (q.isNotEmpty() && !m.name.uppercase().contains(q) && !m.symbol.uppercase().contains(q)) {
                    return@forEachIndexed
                }
                matchCount++
                val isSelected = idx == currentMarketIdx
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(11), dp(8), dp(11))
                    background = pill(if (isSelected) "#262C3A" else "#1E222B", 9, if (isSelected) "#E0D2B8" else null)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                    setOnClickListener {
                        dialog.dismiss()
                        selectMarket(idx)
                    }
                }

                val col = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val nameTv = TextView(this).apply {
                    text = m.name
                    setTextColor(Color.parseColor(if (isSelected) "#E0D2B8" else "#F3F4F6"))
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                }
                val symTv = TextView(this).apply {
                    text = if (oanda.isCryptoSymbol(m.symbol)) "${m.symbol} · BINANCE" else "${m.symbol} · OANDA"
                    setTextColor(Color.parseColor("#8B949E"))
                    textSize = 11f
                }
                col.addView(nameTv)
                col.addView(symTv)

                val pView = TextView(this@MainActivity).apply {
                    textSize = 12.5f
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                }
                val pctView = TextView(this@MainActivity).apply {
                    textSize = 10f
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                }
                val priceCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.END
                    setPadding(dp(8), 0, dp(4), 0)
                    addView(pView)
                    addView(pctView)
                }
                quoteViews[m.symbol] = Pair(pView, pctView)
                applyQuoteToViews(m.symbol, isSelected, oanda.getCachedWatchlistQuote(isLive, m.symbol))

                val moreBtn = TextView(this).apply {
                    text = "\u22EE"
                    setTextColor(Color.parseColor("#9CA3AF"))
                    textSize = 16f
                    setPadding(dp(12), dp(4), dp(10), dp(4))
                    setOnClickListener {
                        dialog.dismiss()
                        showMarketOptions(idx)
                    }
                }

                if (q.isEmpty()) {
                    row.setOnLongClickListener {
                        val dragData = ClipData.newPlainText("market-index", idx.toString())
                        row.startDragAndDrop(dragData, View.DragShadowBuilder(row), row, 0)
                        true
                    }
                    row.setOnDragListener { view, event ->
                        when (event.action) {
                            android.view.DragEvent.ACTION_DRAG_STARTED -> true
                            android.view.DragEvent.ACTION_DRAG_ENTERED -> {
                                view.background = pill("#343B4A", 9, "#E0D2B8")
                                true
                            }
                            android.view.DragEvent.ACTION_DRAG_EXITED -> {
                                view.background = pill(if (isSelected) "#262C3A" else "#1E222B", 9, if (isSelected) "#E0D2B8" else null)
                                true
                            }
                            android.view.DragEvent.ACTION_DROP -> {
                                val from = event.clipData.getItemAt(0).text.toString().toIntOrNull()
                                val to = idx
                                if (from != null && from in markets.indices && to in markets.indices && from != to) {
                                    val moved = markets.removeAt(from)
                                    markets.add(to, moved)
                                    currentMarketIdx = when {
                                        currentMarketIdx == from -> to
                                        from < currentMarketIdx && to >= currentMarketIdx -> currentMarketIdx - 1
                                        from > currentMarketIdx && to <= currentMarketIdx -> currentMarketIdx + 1
                                        else -> currentMarketIdx
                                    }
                                    saveMarkets()
                                    symbolBtn.text = "${markets[currentMarketIdx].name} \u25BE"
                                    populateList(q)
                                }
                                true
                            }
                            android.view.DragEvent.ACTION_DRAG_ENDED -> {
                                view.background = pill(if (isSelected) "#262C3A" else "#1E222B", 9, if (isSelected) "#E0D2B8" else null)
                                true
                            }
                            else -> true
                        }
                    }
                }
                row.addView(col)
                row.addView(priceCol)
                row.addView(moreBtn)
                listContainer.addView(row)
            }
            if (matchCount == 0) {
                val emptyTv = TextView(this).apply {
                    text = "No markets match \"${filter.trim()}\""
                    setTextColor(Color.parseColor("#8B95A5"))
                    textSize = 12.5f
                    gravity = Gravity.CENTER
                    setPadding(dp(16), dp(22), dp(16), dp(22))
                    background = pill("#1E222B", 9)
                }
                listContainer.addView(emptyTv)
            }
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                populateList(s?.toString() ?: "")
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        populateList("")
        sheet.addView(handle)
        sheet.addView(header)
        sheet.addView(searchInput)
        sheet.addView(scroll)
        dialog.setContentView(sheet)
        dialog.setOnDismissListener {
            watchlistQuoteJob?.cancel()
            watchlistQuoteJob = null
        }
        dialog.setOnShowListener {
            val bottomSheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            bottomSheet?.let {
                val behavior = com.google.android.material.bottomsheet.BottomSheetBehavior.from(it)
                behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
                behavior.skipCollapsed = true
                // Keep native sheet dragging disabled; only the selector header owns drag-to-dismiss.
                behavior.isDraggable = false
                it.translationY = 0f
                installHeaderDrag(handle, it)
                installHeaderDrag(header, it)
                installHeaderDrag(title, it)
                installHeaderDrag(addBtn, it)
            }
            watchlistQuoteJob?.cancel()
            watchlistQuoteJob = lifecycleScope.launch {
                while (isActive && dialog.isShowing) {
                    val symbols = markets.map { it.symbol }
                    val isLive = isLiveAccount()
                    val fresh = oanda.fetchWatchlistQuotes(getToken(), isLive, symbols)
                    if (isActive && dialog.isShowing && fresh.isNotEmpty()) {
                        val activeSym = markets.getOrNull(currentMarketIdx)?.symbol
                        for ((sym, quote) in fresh) {
                            applyQuoteToViews(sym, sym == activeSym, quote)
                        }
                    }
                    delay(3000L)
                }
            }
        }
        dialog.show()
    }

    private fun validateSymbol(sym: String): String? {
        if (sym.isEmpty()) return "Enter a symbol"
        if (sym.contains("_")) {
            val parts = sym.split("_")
            if (parts.size != 2 || parts[0].length < 2 || parts[1].length < 2) {
                return "OANDA format is BASE_QUOTE, e.g. EUR_USD"
            }
            return null
        }
        if (sym.length > 4 && (sym.endsWith("USDT") || sym.endsWith("USDC"))) return null
        return "Use OANDA format (EUR_USD) or Binance format (SOLUSDT)"
    }

    private fun showMarketOptions(idx: Int) {
        val m = markets[idx]
        val opts = arrayOf<CharSequence>("Rename", "Delete")
        AlertDialog.Builder(this)
            .setTitle("${m.name} (${m.symbol})")
            .setItems(opts) { _, which ->
                if (which == 0) showRenameDialog(idx) else showDeleteConfirm(idx)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRenameDialog(idx: Int) {
        val m = markets[idx]
        val input = EditText(this).apply {
            setText(m.name)
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("Rename market")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val nm = input.text.toString().trim()
                if (nm.isNotEmpty()) {
                    m.name = nm
                    saveMarkets()
                    if (idx == currentMarketIdx) symbolBtn.text = "${m.name} \u25BE"
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showDeleteConfirm(idx: Int) {
        if (markets.size <= 1) {
            Toast.makeText(this, "Keep at least one market", Toast.LENGTH_SHORT).show()
            return
        }
        val m = markets[idx]
        AlertDialog.Builder(this)
            .setTitle("Delete ${m.name}?")
            .setPositiveButton("Delete") { _, _ ->
                val deletedActive = idx == currentMarketIdx
                markets.removeAt(idx)
                when {
                    idx < currentMarketIdx -> currentMarketIdx -= 1
                    currentMarketIdx >= markets.size -> currentMarketIdx = markets.lastIndex
                }
                saveMarkets()
                if (deletedActive) {
                    selectMarket(currentMarketIdx, false)
                } else {
                    symbolBtn.text = "${markets[currentMarketIdx].name} \u25BE"
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAddDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val info = TextView(this).apply {
            text = "OANDA: BASE_QUOTE, e.g. EUR_USD, XAU_USD, NAS100_USD, US30_USD\nBinance: coin + USDT, e.g. SOLUSDT, BNBUSDT, XRPUSDT"
            textSize = 12f
        }
        val symInput = EditText(this).apply {
            hint = "Symbol (required)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        val nameInput = EditText(this).apply {
            hint = "Display name (optional)"
        }
        box.addView(info)
        box.addView(symInput)
        box.addView(nameInput)

        AlertDialog.Builder(this)
            .setTitle("Add market")
            .setView(box)
            .setPositiveButton("Add") { _, _ ->
                val sym = symInput.text.toString().trim().uppercase().replace(" ", "")
                val nm = nameInput.text.toString().trim()
                val err = validateSymbol(sym)
                if (err != null) {
                    Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                } else {
                    val existing = markets.indexOfFirst { it.symbol == sym }
                    if (existing >= 0) {
                        selectMarket(existing)
                    } else {
                        markets.add(Market(sym, if (nm.isEmpty()) sym else nm))
                        saveMarkets()
                        selectMarket(markets.size - 1)
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------------- Price Alerts ----------------

    private fun loadAlerts(): JSONArray {
        val raw = prefs().getString("price_alerts_v1", "[]") ?: "[]"
        return try { JSONArray(raw) } catch (e: Exception) { JSONArray() }
    }

    private fun saveAlerts(arr: JSONArray) {
        prefs().edit().putString("price_alerts_v1", arr.toString()).apply()
        updateAlertBadge()
        syncAlertsToChart()
        ensureAlertServiceRunning()
    }

    private fun ensureAlertServiceRunning() {
        val arr = loadAlerts()
        val intent = Intent(this, PriceAlertService::class.java)
        if (arr.length() > 0) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } else {
            stopService(intent)
        }
    }

    private fun updateAlertBadge() {
        if (markets.isEmpty()) return
        val curSym = markets[currentMarketIdx].symbol
        val arr = loadAlerts()
        var count = 0
        for (i in 0 until arr.length()) {
            if (arr.getJSONObject(i).getString("symbol") == curSym) count++
        }
        alertBadgeTv.text = if (count > 9) "9+" else count.toString()
        alertBadgeTv.visibility = if (count > 0) View.VISIBLE else View.GONE
    }

    private fun syncAlertsToChart() {
        if (!pageReady || markets.isEmpty()) return
        val curSym = markets[currentMarketIdx].symbol
        val arr = loadAlerts()
        val filtered = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.getString("symbol") == curSym) {
                filtered.put(o)
            }
        }
        js("if(window.setChartAlerts) window.setChartAlerts(${filtered});")
    }

    private fun showAlertDialog() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        val m = markets[currentMarketIdx]
        val dialog = BottomSheetDialog(this)
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#181B22"))
            setPadding(dp(16), dp(12), dp(16), dp(18))
        }

        val dragHandle = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(10)
            }
            background = pill("#3B4252", 2)
        }

        val title = TextView(this).apply {
            text = "Price alerts"
            setTextColor(Color.parseColor("#E0D2B8"))
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(3))
        }
        val symbolSubtitle = TextView(this).apply {
            text = "${m.name} · ${m.symbol}"
            setTextColor(Color.parseColor("#A5AFBE"))
            textSize = 11f
            setPadding(0, 0, 0, dp(8))
        }

        val alertHeader = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(dragHandle)
            addView(title)
            addView(symbolSubtitle)
        }

        val curTv = TextView(this).apply {
            text = if (latestKnownPrice > 0) "Current Price: ${formatPriceForSymbol(m.symbol, latestKnownPrice)}" else "Enter target price below"
            setTextColor(Color.parseColor("#9CA3AF"))
            textSize = 12f
            setPadding(0, 0, 0, dp(10))
        }

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }

        val priceInput = EditText(this).apply {
            hint = "Target Price"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setTextColor(Color.parseColor("#F3F4F6"))
            setHintTextColor(Color.parseColor("#6B7280"))
            background = pill("#222631", 8, "#3B4252")
            setPadding(dp(12), dp(9), dp(12), dp(9))
            if (latestKnownPrice > 0) setText(formatPriceForSymbol(m.symbol, latestKnownPrice))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        }

        val addAlertBtn = TextView(this).apply {
            text = "+ Set Alert"
            setTextColor(Color.parseColor("#171A20"))
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            background = pill("#E0D2B8", 8)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }

        inputRow.addView(priceInput)
        inputRow.addView(addAlertBtn)

        val listHeader = TextView(this).apply {
            text = "ACTIVE ALERTS"
            setTextColor(Color.parseColor("#9AA6B7"))
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(7))
        }
        val listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val alertScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(220))
            isFillViewport = true
            isNestedScrollingEnabled = true
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(listContainer)
        }

        fun renderAlertList() {
            listContainer.removeAllViews()
            val all = loadAlerts()
            var hasAny = false
            var activeCount = 0
            for (i in 0 until all.length()) {
                val o = all.getJSONObject(i)
                if (o.getString("symbol") != m.symbol) continue
                hasAny = true
                activeCount++
                val target = o.getDouble("target")
                val targetStr = formatPriceForSymbol(m.symbol, target)
                val dir = o.getString("dir")
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = pill("#222631", 8)
                    setPadding(dp(12), dp(8), dp(10), dp(8))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                }
                val info = TextView(this).apply {
                    text = "${if (dir == "ABOVE") "\u25B2 Crossing Up" else "\u25BC Crossing Down"}  $targetStr"
                    setTextColor(Color.parseColor(if (dir == "ABOVE") "#62A383" else "#CC727A"))
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val delBtn = TextView(this).apply {
                    text = "✕"
                    contentDescription = "Delete alert at $targetStr"
                    setTextColor(Color.parseColor("#E08B91"))
                    textSize = 14f
                    gravity = Gravity.CENTER
                    minimumWidth = dp(40)
                    minimumHeight = dp(40)
                    setPadding(dp(10), dp(4), dp(6), dp(4))
                    setOnClickListener {
                        val updated = JSONArray()
                        for (j in 0 until all.length()) {
                            if (j != i) updated.put(all.getJSONObject(j))
                        }
                        saveAlerts(updated)
                        renderAlertList()
                    }
                }
                row.addView(info)
                row.addView(delBtn)
                listContainer.addView(row)
            }
            if (!hasAny) {
                val emptyTv = TextView(this).apply {
                    text = "No active alerts for ${m.name}. Add a target price above to get notified when price crosses it."
                    setTextColor(Color.parseColor("#8B95A5"))
                    textSize = 12f
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                    background = pill("#202631", 9)
                }
                listContainer.addView(emptyTv)
            }
            listHeader.text = "ACTIVE ALERTS  ·  $activeCount"
        }

        addAlertBtn.setOnClickListener {
            if (!oanda.isCryptoSymbol(m.symbol) && getToken().isBlank()) {
                Toast.makeText(this, "OANDA API token required for ${m.name} alerts", Toast.LENGTH_SHORT).show()
                showApiDialog(reasonMessage = "Enter your OANDA API token to monitor price alerts on ${m.name}.")
                return@setOnClickListener
            }
            val target = priceInput.text.toString().trim().toDoubleOrNull()
            if (target == null || target <= 0.0) {
                Toast.makeText(this, "Enter a valid price", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val dir = if (latestKnownPrice > 0.0 && target < latestKnownPrice) "BELOW" else "ABOVE"
            val arr = loadAlerts()
            arr.put(JSONObject().apply {
                put("id", System.currentTimeMillis())
                put("symbol", m.symbol)
                put("target", target)
                put("dir", dir)
            })
            saveAlerts(arr)
            renderAlertList()
            Toast.makeText(this, "Alert set at ${formatPriceForSymbol(m.symbol, target)}", Toast.LENGTH_SHORT).show()
        }

        renderAlertList()
        val hint = TextView(this).apply {
            text = "Alerts trigger when this market crosses your target price. Direction is selected automatically from the current price."
            setTextColor(Color.parseColor("#8B95A5"))
            textSize = 10.5f
            setPadding(0, 0, 0, dp(10))
        }
        sheet.addView(alertHeader)
        sheet.addView(curTv)
        sheet.addView(inputRow)
        sheet.addView(hint)
        sheet.addView(listHeader)
        sheet.addView(alertScroll)
        dialog.setContentView(sheet)
        dialog.setOnShowListener {
            val bottomSheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            bottomSheet?.let {
                val behavior = com.google.android.material.bottomsheet.BottomSheetBehavior.from(it)
                behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
                behavior.skipCollapsed = true
                behavior.isDraggable = false

                fun installAlertHeaderDrag(target: View) {
                    val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
                    var downX = 0f
                    var downY = 0f
                    var dragging = false
                    var tracker: VelocityTracker? = null
                    target.setOnTouchListener { view, event ->
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                downX = event.rawX
                                downY = event.rawY
                                dragging = false
                                tracker?.recycle()
                                tracker = VelocityTracker.obtain().also { it.addMovement(event) }
                                true
                            }
                            MotionEvent.ACTION_MOVE -> {
                                tracker?.addMovement(event)
                                val dx = event.rawX - downX
                                val dy = event.rawY - downY
                                if (!dragging && dy > touchSlop && dy > kotlin.math.abs(dx) * 1.15f) {
                                    dragging = true
                                    view.parent?.requestDisallowInterceptTouchEvent(true)
                                }
                                if (dragging) it.translationY = (dy).coerceAtLeast(0f)
                                true
                            }
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                tracker?.addMovement(event)
                                tracker?.computeCurrentVelocity(1000)
                                val velocityY = tracker?.yVelocity ?: 0f
                                tracker?.recycle()
                                tracker = null
                                if (dragging) {
                                    val dismiss = event.actionMasked == MotionEvent.ACTION_UP &&
                                        (it.translationY >= dp(96) || velocityY >= dp(900))
                                    val targetY = if (dismiss) it.height.toFloat() else 0f
                                    ValueAnimator.ofFloat(it.translationY, targetY).apply {
                                        duration = if (dismiss) 190L else 230L
                                        interpolator = DecelerateInterpolator(1.8f)
                                        addUpdateListener { animator -> it.translationY = animator.animatedValue as Float }
                                        if (dismiss) addListener(object : android.animation.AnimatorListenerAdapter() {
                                            override fun onAnimationEnd(animation: android.animation.Animator) { dialog.dismiss() }
                                        })
                                        start()
                                    }
                                }
                                dragging = false
                                view.parent?.requestDisallowInterceptTouchEvent(false)
                                true
                            }
                            else -> true
                        }
                    }
                }
                it.translationY = 0f
                installAlertHeaderDrag(dragHandle)
                installAlertHeaderDrag(alertHeader)
                installAlertHeaderDrag(title)
                installAlertHeaderDrag(symbolSubtitle)
            }
        }
        dialog.show()
    }

    // ---------------- UI Setup ----------------

    private fun styledIconButton(iconRes: Int, bg: String = "#1D2736", stroke: String = "#2E3B4E"): ImageButton {
        return ImageButton(this).apply {
            setImageResource(iconRes)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = ripplePill(bg, 10, stroke)
            minimumWidth = dp(40)
            minimumHeight = dp(40)
            isFocusable = true
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        loadMarkets()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#101620"))
            fitsSystemWindows = true
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(10), dp(7))
            setBackgroundColor(Color.parseColor("#111722"))
            elevation = dp(4).toFloat()
        }

        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                rightMargin = dp(8)
                leftMargin = dp(2)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#D39B58"))
            }
            contentDescription = "Market data connecting"
        }
        statusPulseAnimator = ObjectAnimator.ofFloat(statusDot, View.ALPHA, 1f, 0.42f).apply {
            duration = 1400L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }

        symbolBtn = TextView(this).apply {
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F3F4F7"))
            background = ripplePill("#1D2736", 10, "#2E3B4E")
            setPadding(dp(11), dp(6), dp(10), dp(6))
            maxLines = 1
            maxWidth = dp(128)
            ellipsize = android.text.TextUtils.TruncateAt.END
            minHeight = dp(40)
            gravity = Gravity.CENTER
            contentDescription = "Select market and watchlist"
            isFocusable = true
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                showSymbolBottomSheet()
            }
        }

        timeframeBtn = TextView(this).apply {
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E6D4AC"))
            gravity = Gravity.CENTER
            text = "$currentTf  ▾"
            background = ripplePill("#1D2736", 10, "#3A4659")
            setPadding(dp(10), dp(6), dp(9), dp(6))
            layoutParams = LinearLayout.LayoutParams(dp(62), dp(40)).apply {
                leftMargin = dp(6)
                rightMargin = dp(6)
            }
            contentDescription = "Select chart timeframe"
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                showTimeframeSheet()
            }
        }

        reloadBtn = styledIconButton(R.drawable.ic_reload).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(5) }
            contentDescription = "Reload chart data"
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                it.animate().rotationBy(360f).setDuration(420L).setInterpolator(DecelerateInterpolator()).start()
                if (pageReady) {
                    reloadFeed(true)
                }
            }
        }

        alertBadgeTv = TextView(this).apply {
            textSize = 9f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#141A24"))
            background = pill("#E6D4AC", 9)
            gravity = Gravity.CENTER
            setPadding(dp(4), 0, dp(4), 0)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                dp(15),
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(2)
                rightMargin = dp(2)
            }
        }

        alertBtn = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(5) }
            background = ripplePill("#1D2736", 10, "#2E3B4E")
            isClickable = true
            isFocusable = true
            contentDescription = "Price alerts"
            val bellIcon = ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_bell)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
            }
            addView(bellIcon)
            addView(alertBadgeTv)
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                showAlertDialog()
            }
        }

        val dccBtn = styledIconButton(R.drawable.ic_settings).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(5) }
            contentDescription = "DCC Settings"
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                js("window.toggleSettingsPanel();")
            }
        }

        val apiBtn = styledIconButton(R.drawable.ic_draw).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            contentDescription = "Drawing tools"
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                js("window.openDrawingPopup();")
            }
        }

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }

        topBar.addView(statusDot)
        topBar.addView(symbolBtn)
        topBar.addView(timeframeBtn)
        topBar.addView(spacer)
        topBar.addView(reloadBtn)
        topBar.addView(alertBtn)
        topBar.addView(dccBtn)
        topBar.addView(apiBtn)

        val topDivider = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
            setBackgroundColor(Color.parseColor("#232F40"))
        }

        val intentSym = intent?.getStringExtra("open_symbol")
        val lastSym = intentSym ?: (prefs().getString("last_symbol", "") ?: "")
        val lastTf = prefs().getString("last_tf", "M5") ?: "M5"
        var symPos = markets.indexOfFirst { it.symbol == lastSym }
        if (symPos < 0) symPos = 0
        currentMarketIdx = symPos
        symbolBtn.text = "${markets[symPos].name} \u25BE"

        currentTf = if (timeframes.contains(lastTf)) lastTf else "M5"
        timeframeBtn.text = "$currentTf  ▾"
        updateAlertBadge()

        val isDebuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        WebView.setWebContentsDebuggingEnabled(isDebuggable)

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (pageReady && ::webView.isInitialized) {
                    webView.evaluateJavascript("window.closeTopOverlay ? window.closeTopOverlay() : 'none'") { result ->
                        val cleaned = result?.trim()?.trim('"') ?: "none"
                        if (cleaned != "closed") {
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                            isEnabled = true
                        }
                    }
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#121417"))
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.setSupportZoom(false)
            settings.builtInZoomControls = false
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                    Log.e("LiteChartJS", "${msg.message()} -- Line ${msg.lineNumber()}")
                    if (msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                        val errText = "JS Err L${msg.lineNumber()}: ${msg.message()}"
                        val nowMs = System.currentTimeMillis()
                        val sameRecent = errText == lastJsErrorToastMsg && (nowMs - lastJsErrorToastAtMs) < 10_000L
                        val tooSoon = (nowMs - lastJsErrorToastAtMs) < 2_500L
                        if (!sameRecent && !tooSoon) {
                            lastJsErrorToastMsg = errText
                            lastJsErrorToastAtMs = nowMs
                            Toast.makeText(
                                this@MainActivity,
                                errText,
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    return true
                }
            }
            addJavascriptInterface(object {
                @JavascriptInterface
                fun setKeepScreenAwake(enabled: Boolean) {
                    runOnUiThread {
                        if (enabled) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }

                @JavascriptInterface
                fun onChartPriceUpdate(price: Double) {
                    latestKnownPrice = price
                }

                @JavascriptInterface
                fun showApiSettings() {
                    runOnUiThread { showApiDialog() }
                }

                @JavascriptInterface
                fun exportChartBackup(json: String) {
                    runOnUiThread {
                        pendingBackupJson = json
                        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "application/json"
                            putExtra(Intent.EXTRA_TITLE, "DCC-Lite-Chart-Backup.json")
                        }
                        startActivityForResult(intent, backupExportRequest)
                    }
                }

                @JavascriptInterface
                fun importChartBackup() {
                    runOnUiThread {
                        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "application/json"
                        }
                        startActivityForResult(intent, backupImportRequest)
                    }
                }

                @JavascriptInterface
                fun setHistoryLength(count: Int) {
                    val safeCount = count.coerceIn(1, 100000)
                    runOnUiThread { currentHistoryCount = safeCount; reloadFeed(true, safeCount) }
                }

                @JavascriptInterface
                fun setVolumeProfileAutoSource(chartTf: String, lookbackBars: Int) {
                    val safeLookback = lookbackBars.coerceIn(1, 100000)
                    runOnUiThread {
                        if (chartTf != currentTf) return@runOnUiThread
                        if (currentVpLookbackBars != safeLookback) {
                            currentVpLookbackBars = safeLookback
                            refreshVpSourceOnly(safeLookback)
                        }
                    }
                }

                @JavascriptInterface
                fun pasteApiKey() {
                    runOnUiThread {
                        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        val pasted = if (clipboard.hasPrimaryClip() && clipboard.primaryClip!!.itemCount > 0) {
                            clipboard.primaryClip!!.getItemAt(0).coerceToText(this@MainActivity).toString().trim()
                        } else ""
                        if (pasted.isBlank()) {
                            Toast.makeText(this@MainActivity, "No API key found in clipboard", Toast.LENGTH_SHORT).show()
                            showApiDialog()
                        } else {
                            showApiDialog(pasted)
                        }
                    }
                }
            }, "AndroidBridge")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    pageReady = true
                    webView.evaluateJavascript("window.getHistoryLength ? window.getHistoryLength() : 10000") { value ->
                        val count = value?.trim('\"')?.toIntOrNull()?.coerceIn(1, 100000) ?: 10000
                        currentHistoryCount = count
                        reloadFeed(false, count)
                    }
                    syncAlertsToChart()
                }
            }
        }

        val syncBarContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(2))
            setBackgroundColor(Color.parseColor("#111722"))
        }
        syncBar = View(this).apply {
            alpha = 0f
            visibility = View.INVISIBLE
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(
                    Color.TRANSPARENT,
                    Color.parseColor("#E6D4AC"),
                    Color.parseColor("#7FB69A"),
                    Color.TRANSPARENT
                )
            )
            layoutParams = FrameLayout.LayoutParams(
                (resources.displayMetrics.widthPixels * 0.45f).toInt().coerceAtLeast(dp(120)),
                dp(2),
                Gravity.START
            )
        }
        syncBarContainer.addView(syncBar)

        root.addView(topBar)
        root.addView(topDivider)
        root.addView(syncBarContainer)
        root.addView(webView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(root)

        webView.loadUrl("file:///android_asset/chart.html")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(alertReceiver, IntentFilter(PriceAlertService.ACTION_REFRESH), Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(alertReceiver, IntentFilter(PriceAlertService.ACTION_REFRESH))
        }
        ensureAlertServiceRunning()
    }

    // ---------------- Data Feed ----------------

    private fun resolveVolumeProfileSourceTf(chartTf: String, lookbackBars: Int): String {
        val seconds = mapOf("M1" to 60, "M5" to 300, "M15" to 900, "M30" to 1800, "H1" to 3600, "H4" to 14400, "D" to 86400)
        val chartSeconds = seconds[chartTf] ?: 300
        val totalSeconds = chartSeconds.toDouble() * lookbackBars.coerceIn(1, 100000).toDouble()
        for (candidate in listOf("M1", "M5", "M15", "M30", "H1", "H4", "D")) {
            val candidateSeconds = seconds[candidate] ?: continue
            if (totalSeconds / candidateSeconds.toDouble() < 5000.0) return candidate
        }
        return chartTf
    }

    private fun adjacentTimeframesFor(tf: String): List<String> = when (tf) {
        "M1" -> listOf("M5", "M15")
        "M5" -> listOf("M15", "M1")
        "M15" -> listOf("M5", "H1")
        "M30" -> listOf("M15", "H1")
        "H1" -> listOf("M15", "H4")
        "H4" -> listOf("H1", "D")
        else -> listOf("H4", "H1")
    }

    private fun scheduleIdlePrefetch(activeKey: String, instrument: String, tf: String, token: String, isLive: Boolean, historyCount: Int, vpSourceTf: String, vpLookback: Int) {
        prefetchJob?.cancel()
        prefetchJob = lifecycleScope.launch {
            delay(1800L)
            if (!isActive || loadedKey != activeKey || markets.isEmpty()) return@launch
            val neighbors = mutableListOf<Pair<String, String>>()
            if (markets.size > 1) {
                val nextSym = markets[(currentMarketIdx + 1) % markets.size].symbol
                val prevSym = markets[(currentMarketIdx - 1 + markets.size) % markets.size].symbol
                if (nextSym != instrument) neighbors.add(nextSym to tf)
                if (prevSym != instrument && prevSym != nextSym) neighbors.add(prevSym to tf)
            }
            adjacentTimeframesFor(tf).firstOrNull()?.let { adjTf ->
                if (adjTf != tf) neighbors.add(instrument to adjTf)
            }
            for ((sym, targetTf) in neighbors) {
                if (!isActive || loadedKey != activeKey) break
                if (!oanda.isCryptoSymbol(sym) && token.isBlank()) continue
                val targetVpTf = resolveVolumeProfileSourceTf(targetTf, vpLookback)
                oanda.prefetchMarketSeries(token, isLive, sym, targetTf, historyCount, targetVpTf, vpLookback)
            }
        }
    }

    private fun prefetchForWatchlistSheet() {
        if (!pageReady || markets.size <= 1) return
        val token = getToken()
        val isLive = isLiveAccount()
        val tf = currentTf
        val historyCount = currentHistoryCount.coerceIn(1, 100000)
        val vpLookback = currentVpLookbackBars.coerceIn(1, 100000)
        val vpTf = resolveVolumeProfileSourceTf(tf, vpLookback)
        val activeKey = loadedKey
        val idx = currentMarketIdx
        val targets = linkedSetOf<String>()
        listOf(1, -1, 2).forEach { offset ->
            val pos = (idx + offset + markets.size) % markets.size
            val sym = markets[pos].symbol
            if (sym != markets[idx].symbol && (oanda.isCryptoSymbol(sym) || token.isNotBlank())) {
                targets.add(sym)
            }
        }
        if (targets.isEmpty()) return
        prefetchJob?.cancel()
        prefetchJob = lifecycleScope.launch {
            for (sym in targets) {
                if (!isActive || loadedKey != activeKey) break
                oanda.prefetchMarketSeries(token, isLive, sym, tf, historyCount, vpTf, vpLookback)
            }
        }
    }

    private fun refreshVpSourceOnly(lookbackBars: Int) {
        if (!pageReady || markets.isEmpty()) return
        val market = markets[currentMarketIdx]
        val instrument = market.symbol
        val token = getToken()
        if (!oanda.isCryptoSymbol(instrument) && token.isBlank()) {
            showApiDialog(reasonMessage = "Enter your OANDA API token to load ${market.name} Volume Profile data. Crypto markets (BTC/ETH) work without a token.")
            return
        }
        val tf = currentTf
        val isLive = isLiveAccount()
        val safeVpLookback = lookbackBars.coerceIn(1, 100000)
        val vpSourceTf = resolveVolumeProfileSourceTf(tf, safeVpLookback)
        currentVpSourceTf = vpSourceTf
        val activeKey = loadedKey

        vpJob?.cancel()
        vpJob = lifecycleScope.launch {
            val res = oanda.fetchVpOnly(token, isLive, instrument, tf, vpSourceTf, safeVpLookback)
            if (!isActive || loadedKey != activeKey) return@launch
            res.onSuccess { patch ->
                webView.evaluateJavascript(
                    "window.patchVpSource && window.patchVpSource(${patch.json}, ${JSONObject.quote(patch.vpAutoTf)});",
                    null
                )
            }
        }
    }

    private fun reloadFeed(force: Boolean, historyCount: Int = currentHistoryCount) {
        if (!pageReady || markets.isEmpty()) return
        if (force) oanda.clearCache()
        val market = markets[currentMarketIdx]
        val instrument = market.symbol

        val token = getToken()
        val tf = currentTf
        val isLive = isLiveAccount()
        val isCrypto = oanda.isCryptoSymbol(instrument)
        val safeHistoryCount = historyCount.coerceIn(1, 100000)
        val safeVpLookback = currentVpLookbackBars.coerceIn(1, 100000)
        val vpSourceTf = resolveVolumeProfileSourceTf(tf, safeVpLookback)
        currentVpSourceTf = vpSourceTf

        if (!isCrypto && token.isBlank()) {
            dataJob?.cancel()
            mtfJob?.cancel()
            vpJob?.cancel()
            prefetchJob?.cancel()
            streamJob?.cancel()
            streamKey = ""
            loadedKey = ""
            setSyncingIndicator(false)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                (statusDot.background as GradientDrawable).setColor(Color.parseColor("#D39B58"))
                statusDot.contentDescription = "OANDA API token required"
            }
            val missingKey = "$instrument|$tf|$isLive"
            dataJob = lifecycleScope.launch {
                val warm = oanda.loadWarmBundle(isLive, instrument, tf, safeHistoryCount, vpSourceTf, safeVpLookback)
                if (!isActive) return@launch
                if (warm != null) {
                    if (warm.lastClose.isFinite() && warm.lastClose > 0.0) {
                        latestKnownPrice = warm.lastClose
                    }
                    val warmCall = "window.loadDccBundle(${warm.json}, ${JSONObject.quote(market.symbol)}, ${JSONObject.quote(tf)}, 'OANDA', true, true, ${JSONObject.quote(market.name)}); window.setConnectionState && window.setConnectionState('offline');"
                    webView.evaluateJavascript(warmCall, null)
                    syncAlertsToChart()
                } else {
                    webView.evaluateJavascript(
                        "window.feedError && window.feedError(${JSONObject.quote("OANDA API token required for ${market.name}. Crypto markets work without a token.")});",
                        null
                    )
                }
            }
            if (force || lastPromptedMarketKey != missingKey) {
                lastPromptedMarketKey = missingKey
                showApiDialog(reasonMessage = "Enter your OANDA API token to load ${market.name} and other non-crypto markets. Crypto (BTC/ETH) works without a token.")
            }
            return
        }

        val key = "$instrument|$tf|$isLive|$token|$safeHistoryCount"
        val recentlySynced = (System.currentTimeMillis() - lastFeedSyncAtMs) < 10_000L
        if (!force && key == loadedKey && recentlySynced) return
        loadedKey = key
        lastPromptedMarketKey = ""

        val sourceTag = if (isCrypto) "BINANCE" else "OANDA"
        val label = "${market.name} \u00B7 $tf"

        dataJob?.cancel()
        mtfJob?.cancel()
        vpJob?.cancel()
        prefetchJob?.cancel()

        dataJob = lifecycleScope.launch {
            var hasWarmBundle = false

            // Step 1: Zero-network warm-start from RAM LRU or persisted disk cache.
            val warm = oanda.loadWarmBundle(isLive, instrument, tf, safeHistoryCount, vpSourceTf, safeVpLookback)
            if (warm != null && isActive && loadedKey == key) {
                hasWarmBundle = true
                if (warm.lastClose.isFinite() && warm.lastClose > 0.0) {
                    latestKnownPrice = warm.lastClose
                }
                setSyncingIndicator(true)
                val warmCall = "window.loadDccBundle(${warm.json}, ${JSONObject.quote(market.symbol)}, ${JSONObject.quote(tf)}, ${JSONObject.quote(sourceTag)}, true, true, ${JSONObject.quote(market.name)});"
                webView.evaluateJavascript(warmCall, null)
                syncAlertsToChart()
            } else if (isActive && loadedKey == key) {
                // Show the blocking frosted loading card only on a true cold start.
                val coldStartCall = "window.beginLoading(${JSONObject.quote("Loading $label candles…")}); window.updateLoadingProgress && window.updateLoadingProgress(0, 2, 'Connecting to market feed…');"
                webView.evaluateJavascript(coldStartCall, null)
            }

            // Step 2 (Stage A): Fetch/delta-sync main + vpAuto in parallel.
            val primaryRes = oanda.fetchPrimaryStage(
                token, isLive, instrument, tf, safeHistoryCount, vpSourceTf, safeVpLookback,
                forceRefresh = force,
                onProgress = { done, total, detail ->
                    if (!hasWarmBundle && isActive && loadedKey == key) {
                        runOnUiThread {
                            if (isFinishing || isDestroyed || loadedKey != key) return@runOnUiThread
                            webView.evaluateJavascript(
                                "window.updateLoadingProgress && window.updateLoadingProgress($done, $total, ${JSONObject.quote(detail)});",
                                null
                            )
                        }
                    }
                }
            )
            if (!isActive || loadedKey != key) return@launch

            primaryRes.onSuccess { primary ->
                if (primary.lastClose.isFinite() && primary.lastClose > 0.0) {
                    latestKnownPrice = primary.lastClose
                }
                lastFeedSyncAtMs = System.currentTimeMillis()
                val prefix = if (!hasWarmBundle) {
                    "window.prepareChartLoading && window.prepareChartLoading('Computing candles, VWAPs and Volume Profile…');"
                } else ""
                val call = "$prefix window.loadDccBundle(${primary.json}, ${JSONObject.quote(market.symbol)}, ${JSONObject.quote(tf)}, ${JSONObject.quote(sourceTag)}, true, false, ${JSONObject.quote(market.name)});"
                webView.evaluateJavascript(call, null)
                syncAlertsToChart()

                // Step 3 (Stage B): Refresh secondary MTF series in the background without blocking candles.
                mtfJob = lifecycleScope.launch {
                    try {
                        val mtfRes = oanda.fetchMtfStage(
                            token, isLive, instrument, tf,
                            forceRefresh = force,
                            includeUnchanged = !primary.hasAllMtf
                        )
                        if (!isActive || loadedKey != key) return@launch
                        mtfRes.onSuccess { patch ->
                            if (patch.updatedCount > 0) {
                                webView.evaluateJavascript(
                                    "window.patchMtfBundle && window.patchMtfBundle(${patch.json});",
                                    null
                                )
                            }
                        }
                    } finally {
                        if (loadedKey == key) {
                            setSyncingIndicator(false)
                            scheduleIdlePrefetch(key, instrument, tf, token, isLive, safeHistoryCount, vpSourceTf, safeVpLookback)
                        }
                    }
                }
            }.onFailure { err ->
                setSyncingIndicator(false)
                if (!hasWarmBundle) {
                    if (loadedKey == key) loadedKey = ""
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        (statusDot.background as GradientDrawable).setColor(Color.parseColor("#D65B5B"))
                        statusDot.contentDescription = "Market data offline"
                    }
                    webView.evaluateJavascript("window.feedError && window.feedError(${JSONObject.quote(err.message ?: "Unable to load market data")});", null)
                    Toast.makeText(this@MainActivity, "Chart data could not be loaded. Check connection or API settings.", Toast.LENGTH_LONG).show()
                } else {
                    webView.evaluateJavascript("window.setConnectionState && window.setConnectionState('offline');", null)
                }
            }
        }

        ensureStream(instrument, token, isLive)
    }

    private fun ensureStream(instrument: String, token: String, isLive: Boolean) {
        if (!oanda.isCryptoSymbol(instrument) && token.isBlank()) {
            streamJob?.cancel()
            streamKey = ""
            streamGen += 1
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                (statusDot.background as GradientDrawable).setColor(Color.parseColor("#D39B58"))
                statusDot.contentDescription = "OANDA API token required"
                if (pageReady) {
                    webView.evaluateJavascript("window.setConnectionState && window.setConnectionState('offline');", null)
                }
            }
            return
        }
        val key = "$instrument|$isLive|$token"
        val running = streamJob?.isActive == true
        if (running && key == streamKey) return
        streamKey = key
        streamGen += 1
        val gen = streamGen
        tkHas = false
        tkVolume = 0.0
        streamJob?.cancel()
        streamJob = lifecycleScope.launch {
            while (isActive) {
                oanda.streamPrices(
                    token = token,
                    isLive = isLive,
                    instrument = instrument,
                    onStatus = { connected ->
                        if (gen == streamGen) {
                            runOnUiThread {
                                if (isFinishing || isDestroyed) return@runOnUiThread
                                (statusDot.background as GradientDrawable).setColor(
                                    Color.parseColor(if (connected) "#4F9B75" else "#D39B58")
                                )
                                statusDot.contentDescription = if (connected) "Market data live" else "Market data connecting or retrying"
                                if (pageReady) {
                                    val st = if (connected) "live" else "connecting"
                                    webView.evaluateJavascript("window.setConnectionState && window.setConnectionState('$st');", null)
                                }
                            }
                        }
                    },
                    onTick = { price, epochSec, volumeDelta, spread ->
                        if (gen == streamGen) {
                            latestKnownPrice = price
                            tkVolume += volumeDelta
                            if (!tkHas) {
                                tkHi = price
                                tkLo = price
                                tkHas = true
                            } else {
                                if (price > tkHi) tkHi = price
                                if (price < tkLo) tkLo = price
                            }
                            val now = System.currentTimeMillis()
                            if (now - lastFlush >= 120) {
                                lastFlush = now
                                val hi = tkHi
                                val lo = tkLo
                                val volume = tkVolume
                                tkHas = false
                                tkVolume = 0.0
                                runOnUiThread {
                                    if (gen == streamGen) {
                                        webView.evaluateJavascript(
                                            "if (typeof window.onLiveTick === 'function') { window.onLiveTick($price, $epochSec, $hi, $lo, $volume, $spread); } else { console.error('DCC live-tick handler unavailable'); }", null
                                        )
                                    }
                                }
                            }
                        }
                    }
                )
                delay(3000)
            }
        }
    }

    // ---------------- API Dialog ----------------

    private fun showApiDialog(prefillToken: String? = null, reasonMessage: String? = null) {
        if (isFinishing || isDestroyed || apiDialogShowing) return
        val p = prefs()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }
        if (!reasonMessage.isNullOrBlank()) {
            val msgView = TextView(this).apply {
                text = reasonMessage
                textSize = 12.5f
                setPadding(0, 0, 0, dp(10))
            }
            layout.addView(msgView)
        }
        val tokenInput = EditText(this).apply {
            hint = "OANDA API Token (optional for Crypto)"
            setText(prefillToken ?: getToken())
        }
        val liveCheck = CheckBox(this).apply {
            text = "Live Account (unchecked = Practice)"
            isChecked = p.getBoolean("is_live", false)
        }
        layout.addView(tokenInput)
        layout.addView(liveCheck)

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (reasonMessage != null) "OANDA API Token Required" else "Oanda Account and API Key")
            .setView(layout)
            .setPositiveButton("Save & Connect") { _, _ ->
                val newToken = tokenInput.text.toString().trim()
                p.edit()
                    .putString("token", newToken)
                    .putBoolean("is_live", liveCheck.isChecked)
                    .apply()
                if (newToken.isNotBlank()) {
                    lastPromptedMarketKey = ""
                } else if (markets.isNotEmpty() && !oanda.isCryptoSymbol(markets[currentMarketIdx].symbol)) {
                    lastPromptedMarketKey = "${markets[currentMarketIdx].symbol}|$currentTf|${liveCheck.isChecked}"
                }
                reloadFeed(newToken.isNotBlank())
            }
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Copy Key", null)
            .create()
        dialog.setOnDismissListener {
            apiDialogShowing = false
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val saved = getToken()
                if (saved.isBlank()) {
                    Toast.makeText(this, "No API key saved", Toast.LENGTH_SHORT).show()
                } else {
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("OANDA API Key", saved))
                    Toast.makeText(this, "API key copied", Toast.LENGTH_SHORT).show()
                }
            }
        }
        apiDialogShowing = true
        dialog.show()
    }

    private fun getToken(): String = prefs().getString("token", "")?.trim() ?: ""

    private fun isLiveAccount(): Boolean = prefs().getBoolean("is_live", false)

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) webView.onResume()
        if (hasResumedOnce && pageReady) {
            js("window.refreshChartLayout && window.refreshChartLayout();")
            if (markets.isNotEmpty()) {
                ensureStream(markets[currentMarketIdx].symbol, getToken(), isLiveAccount())
            }
            reloadFeed(false)
        }
        hasResumedOnce = true
    }

    override fun onPause() {
        prefetchJob?.cancel()
        watchlistQuoteJob?.cancel()
        streamJob?.cancel()
        streamJob = null
        streamKey = ""
        if (::webView.isInitialized) webView.onPause()
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data?.data == null) { pendingBackupJson = null; return }
        try {
            when (requestCode) {
                backupExportRequest -> {
                    val payload = pendingBackupJson ?: throw IllegalStateException("No backup data prepared")
                    contentResolver.openOutputStream(data.data!!)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(payload) }
                        ?: throw IllegalStateException("Unable to write backup file")
                    Toast.makeText(this, "Chart backup exported", Toast.LENGTH_LONG).show()
                }
                backupImportRequest -> {
                    val payload = contentResolver.openInputStream(data.data!!)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?: throw IllegalStateException("Unable to read backup file")
                    val parsed = JSONObject(payload)
                    if (parsed.optString("app") != "DCC-Lite-Chart" || parsed.optInt("formatVersion", 0) != 1) throw IllegalArgumentException("This is not a supported DCC Lite Chart backup")
                    js("window.importChartBackup && window.importChartBackup(" + JSONObject.quote(payload) + ");")
                }
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Backup failed: " + (e.message ?: "Invalid file"), Toast.LENGTH_LONG).show()
        } finally { pendingBackupJson = null }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val sym = intent.getStringExtra("open_symbol") ?: return
        val idx = markets.indexOfFirst { it.symbol == sym }
        if (idx >= 0 && idx != currentMarketIdx) {
            selectMarket(idx)
        }
    }

    override fun onDestroy() {
        statusPulseAnimator?.cancel()
        statusPulseAnimator = null
        syncBarAnimator?.cancel()
        syncBarAnimator = null
        try { unregisterReceiver(alertReceiver) } catch (_: Exception) {}
        streamJob?.cancel()
        dataJob?.cancel()
        mtfJob?.cancel()
        vpJob?.cancel()
        prefetchJob?.cancel()
        watchlistQuoteJob?.cancel()
        if (::webView.isInitialized) {
            try {
                (webView.parent as? android.view.ViewGroup)?.removeView(webView)
                webView.stopLoading()
                webView.destroy()
            } catch (_: Exception) {}
        }
        super.onDestroy()
    }
}
