package com.oanda.litechart

import android.Manifest
import android.annotation.SuppressLint
import android.app.Dialog
import androidx.appcompat.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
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
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Log
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayList
import java.util.HashMap
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import android.os.Environment
import com.oanda.litechart.ui.UiTheme
import com.oanda.litechart.ui.UnifiedBottomSheet
import com.oanda.litechart.ui.addPressFeedback

class MainActivity : AppCompatActivity() {

    private val viewModel: MainViewModel by lazy {
        ViewModelProvider(
            this,
            ViewModelProvider.AndroidViewModelFactory.getInstance(application)
        )[MainViewModel::class.java]
    }

    private lateinit var webView: WebView
    private lateinit var headerContainer: FrameLayout
    private lateinit var headerContent: LinearLayout
    private var isFullscreen: Boolean = false
    private var headerAnimator: ValueAnimator? = null
    private var headerMeasuredHeight: Int = 0
    private lateinit var statusDot: View
    private var statusPulseAnimator: ObjectAnimator? = null
    private lateinit var symbolBtn: LinearLayout
    private lateinit var symbolNameTv: TextView
    private lateinit var symbolDayTv: TextView
    private lateinit var symbolOhlcTv: TextView
    private lateinit var alertBadgeTv: TextView
    private lateinit var reloadBtn: FrameLayout
    private lateinit var reloadIcon: ImageView
    private var hasResumedOnce = false
    private lateinit var bottomTfBadgeTv: TextView
    private val oanda by lazy { OandaClient.getInstance(applicationContext) }
    private val aiNewsRepo by lazy { com.oanda.litechart.ainews.AiNewsRepository.getInstance(applicationContext) }

    private var streamJob: Job? = null
    private var dataJob: Job? = null
    private var mtfJob: Job? = null
    private var vpJob: Job? = null
    @Volatile private var mtfSyncPending: Boolean = false
    @Volatile private var vpSyncPending: Boolean = false
    private var prefetchJob: Job? = null
    private var watchlistQuoteJob: Job? = null
    private var activeWatchlistDialog: BottomSheetDialog? = null
    private var activeAiNewsDialog: BottomSheetDialog? = null
    private var activeAlertDialog: BottomSheetDialog? = null
    private var activeTimeframeDialog: BottomSheetDialog? = null
    private var activeApiDialog: AlertDialog? = null
    private var activePopupDialog: Dialog? = null
    private var activeWatchlistPollingStarter: (() -> Unit)? = null
    private var activeAlertListRefresh: (() -> Unit)? = null
    @Volatile private var activeAlertPriceRefresh: (() -> Unit)? = null
    private var activeAlertNotifRefresh: (() -> Unit)? = null
    @Volatile private var lastAlertPriceUiPushMs: Long = 0L
    @Volatile private var latestSpread: Double = -1.0
    private var headerMeasuredWidth: Int = 0
    private var backupExportJob: Job? = null
    private var pendingImportBackupJson: String? = null
    private var drawingsHidden: Boolean = false
    private var drawSingleTapRunnable: Runnable? = null
    private var drawDoubleHoldRunnable: Runnable? = null
    private var lastDrawTapUpMs: Long = 0L
    private var drawDoubleTapCandidate: Boolean = false
    private var drawGestureConsumed: Boolean = false
    private lateinit var syncBar: View
    private var syncBarAnimator: ObjectAnimator? = null
    private var syncBarLastWidth: Int = 0
    private var lastFeedSyncAtMs: Long = 0L
    private var lastJsErrorToastMsg: String = ""
    private var lastJsErrorToastAtMs: Long = 0L
    private var currentHistoryCount: Int = 10000
    private var lastConnectionState: String = ""
    private var backDispatchInFlight: Boolean = false
    
    // Bottom Navigation
    private lateinit var bottomNav: LinearLayout
    private val navButtons = mutableMapOf<String, LinearLayout>()
    private var activeNavItem: String = ""
    
    private val mainHandler = Handler(Looper.getMainLooper())
    private var backTimeoutRunnable: Runnable? = null

    private fun formatPriceForSymbol(symbol: String, price: Double): String = MarketSymbolUtils.formatPrice(symbol, price)

    private suspend fun buildActiveChartSnapshot(): com.oanda.litechart.ainews.ChartSnapshot? {
        val market = markets.getOrNull(currentMarketIdx) ?: return null
        val isLive = isLiveAccount()
        val activeTf = currentTf
        val prefSnapTf = com.oanda.litechart.ainews.ChartSnapshotConfig.normalize(aiNewsRepo.chartSnapshotTimeframe)
        val isMtf = prefSnapTf == "MTF"
        var snapTf = if (prefSnapTf == "AUTO" || isMtf) activeTf else prefSnapTf
        val targetBars = if (isMtf) 40 else com.oanda.litechart.ainews.ChartSnapshotConfig.smartBarCount(snapTf)
        val token = getToken()

        suspend fun loadBarsOrFetch(gran: String, count: Int): List<com.oanda.litechart.ainews.ChartOhlcvBar> {
            var raw = oanda.getRecentCachedCandles(isLive, market.symbol, gran, count)
            if (raw.isEmpty() && (oanda.isCryptoSymbol(market.symbol) || token.isNotBlank())) {
                oanda.prefetchMarketSeries(token, isLive, market.symbol, gran, count, gran, count)
                raw = oanda.getRecentCachedCandles(isLive, market.symbol, gran, count)
            }
            return raw.map {
                com.oanda.litechart.ainews.ChartOhlcvBar(it.timeSec, it.open, it.high, it.low, it.close, it.volume)
            }
        }

        var cachedBars = loadBarsOrFetch(snapTf, targetBars)
        if (cachedBars.isEmpty() && snapTf != activeTf) {
            // Fall back cleanly to open chart TF if offline or selected TF unavailable.
            snapTf = activeTf
            cachedBars = loadBarsOrFetch(activeTf, com.oanda.litechart.ainews.ChartSnapshotConfig.smartBarCount(activeTf))
        }
        val tf = snapTf
        val htfSpec = if (isMtf) com.oanda.litechart.ainews.ChartSnapshotConfig.higherTimeframeFor(activeTf) else null
        val htfBars = if (htfSpec != null) loadBarsOrFetch(htfSpec.first, htfSpec.second) else emptyList()
        val cachedHourlyBars = if (tf.equals("M1", ignoreCase = true)) {
            oanda.getRecentCachedCandles(isLive, market.symbol, "H1", 24).map {
                com.oanda.litechart.ainews.ChartOhlcvBar(it.timeSec, it.open, it.high, it.low, it.close, it.volume)
            }
        } else {
            emptyList()
        }
        val livePrice = latestKnownPrice.takeIf { it.isFinite() && it > 0.0 }
            ?: cachedBars.lastOrNull()?.close?.takeIf { it.isFinite() && it > 0.0 }
        // Keep trailing cached bar aligned with the fresher live tick between REST syncs.
        val syncedBars = if (cachedBars.isNotEmpty() && livePrice != null) {
            val last = cachedBars.last()
            val patched = last.copy(
                high = maxOf(last.high, livePrice),
                low = minOf(last.low, livePrice),
                close = livePrice
            )
            cachedBars.dropLast(1) + patched
        } else {
            cachedBars
        }
        val spread = latestSpread.takeIf { it.isFinite() && it >= 0.0 }
        val updatedAtMs = latestTickAtMs.takeIf { it > 0L }
            ?: cachedBars.lastOrNull()?.timeSec?.let { it * 1000L }
        val dailyChangePct = oanda.getCachedDailyChangePct(isLive, market.symbol, livePrice)
        val fallbackDecimals = livePrice?.let { p ->
            val formatted = MarketSymbolUtils.formatPrice(market.symbol, p)
            val dot = formatted.indexOf('.')
            if (dot >= 0) formatted.length - dot - 1 else 0
        } ?: 2

        val jsJsonStr = if (pageReady && ::webView.isInitialized && !isFinishing && !isDestroyed) {
            withTimeoutOrNull(800L) {
                suspendCancellableCoroutine<String?> { cont ->
                    webView.evaluateJavascript("window.getAiChartSnapshot ? window.getAiChartSnapshot() : ''") { raw ->
                        if (!cont.isActive) return@evaluateJavascript
                        val decoded = try {
                            if (raw.isNullOrBlank() || raw == "null") null
                            else org.json.JSONTokener(raw).nextValue() as? String
                        } catch (_: Exception) {
                            null
                        }
                        cont.resume(decoded?.takeIf { it.isNotBlank() })
                    }
                }
            }
        } else {
            null
        }

        val jsObj = try {
            jsJsonStr?.let { JSONObject(it) }
        } catch (_: Exception) {
            null
        }
        val jsMatchesChart = jsObj != null &&
            jsObj.optString("symbol").equals(market.symbol, ignoreCase = true) &&
            jsObj.optString("timeframe").equals(activeTf, ignoreCase = true)

        val maList = ArrayList<com.oanda.litechart.ainews.ChartMaValue>()
        if (jsMatchesChart) {
            val arr = jsObj!!.optJSONArray("mas")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val v = o.optDouble("value", Double.NaN)
                    if (!v.isFinite()) continue
                    maList.add(
                        com.oanda.litechart.ainews.ChartMaValue(
                            slot = o.optString("slot"),
                            type = o.optString("type"),
                            length = o.optInt("length", 0),
                            timeframe = o.optString("tf"),
                            value = v
                        )
                    )
                }
            }
        }

        val vpLevels = if (jsMatchesChart && jsObj!!.has("vp") && !jsObj.isNull("vp")) {
            val vpObj = jsObj.optJSONObject("vp")
            if (vpObj != null) {
                com.oanda.litechart.ainews.ChartVpLevels(
                    poc = vpObj.optDouble("poc", Double.NaN).takeIf { it.isFinite() },
                    vah = vpObj.optDouble("vah", Double.NaN).takeIf { it.isFinite() },
                    valueAreaLow = vpObj.optDouble("val", Double.NaN).takeIf { it.isFinite() },
                    mode = vpObj.optString("mode").takeIf { it.isNotBlank() }
                )
            } else null
        } else null

        val keyLevelsMap = LinkedHashMap<String, Double>()
        if (jsMatchesChart && jsObj!!.has("keyLevels") && !jsObj.isNull("keyLevels")) {
            val klObj = jsObj.optJSONObject("keyLevels")
            if (klObj != null) {
                val it = klObj.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val v = klObj.optDouble(k, Double.NaN)
                    if (v.isFinite()) keyLevelsMap[k] = v
                }
            }
        }

        val jsLastClose = if (jsMatchesChart && jsObj!!.has("lastClose") && !jsObj.isNull("lastClose")) {
            jsObj.optDouble("lastClose", Double.NaN).takeIf { it.isFinite() && it > 0.0 }
        } else {
            null
        }

        return com.oanda.litechart.ainews.ChartSnapshot(
            symbol = market.symbol,
            displayName = market.name,
            timeframe = tf,
            lastPrice = livePrice ?: jsLastClose,
            spread = spread,
            updatedAtMs = updatedAtMs,
            dailyChangePct = dailyChangePct,
            decimals = if (jsMatchesChart) jsObj!!.optInt("decimals", fallbackDecimals) else fallbackDecimals,
            bars = syncedBars,
            adxLabel = if (jsMatchesChart) jsObj!!.optString("adxLabel").takeIf { it.isNotBlank() } else null,
            adx = if (jsMatchesChart) jsObj!!.optString("adx").takeIf { it.isNotBlank() } else null,
            maBias = if (jsMatchesChart) jsObj!!.optString("maBias").takeIf { it.isNotBlank() } else null,
            vwapBias = if (jsMatchesChart) jsObj!!.optString("vwapBias").takeIf { it.isNotBlank() } else null,
            tsm = if (jsMatchesChart) jsObj!!.optString("tsm").takeIf { it.isNotBlank() } else null,
            sqz = if (jsMatchesChart) jsObj!!.optString("sqz").takeIf { it.isNotBlank() } else null,
            mas = maList,
            hourlyBars = cachedHourlyBars,
            vpLevels = vpLevels,
            keyLevels = keyLevelsMap,
            indicatorTimeframe = if (!tf.equals(activeTf, ignoreCase = true)) activeTf else null,
            htfTimeframe = if (htfBars.isNotEmpty()) htfSpec?.first else null,
            htfBars = htfBars
        )
    }

    private fun tokenKey(token: String): String =
        if (token.isBlank()) "0" else "${tokenEpoch}_${token.hashCode()}"

    private var currentVpLookbackBars: Int = 360
    private var currentVpSourceTf: String = "M1"
    private var streamKey = ""
    private val streamGen = AtomicInteger(0)
    private var tokenEpoch = 0
    private var loadedKey = ""
    private var pageReady = false
    private var pendingBackupJson: String? = null
    private fun pendingBackupFile(): java.io.File = java.io.File(cacheDir, "pending_backup_export.json")
    private var lastStreamAuthWarnKey = ""
    private val exportBackupLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val inMemory = pendingBackupJson
        pendingBackupJson = null
        val backupFile = pendingBackupFile()
        if (uri == null) {
            val writeJob = backupExportJob
            lifecycleScope.launch(Dispatchers.IO) {
                try { writeJob?.join() } catch (_: Exception) {}
                try { if (backupFile.exists()) backupFile.delete() } catch (_: Exception) {}
            }
            return@registerForActivityResult
        }
        lifecycleScope.launch {
            try {
                val writeJob = backupExportJob
                withContext(Dispatchers.IO) {
                    writeJob?.join()
                    val payload = inMemory ?: (if (backupFile.isFile) backupFile.readText(Charsets.UTF_8) else null)
                        ?: throw IllegalStateException("Export expired. Please try exporting again.")
                    contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(payload) }
                        ?: throw IllegalStateException("Unable to write backup file")
                    try { if (backupFile.exists()) backupFile.delete() } catch (_: Exception) {}
                }
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@MainActivity, "Chart backup exported", Toast.LENGTH_LONG).show()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                try { if (backupFile.exists()) backupFile.delete() } catch (_: Exception) {}
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@MainActivity, "Backup failed: " + (e.message ?: "Unable to write"), Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    private val importBackupLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            try {
                val payload = withContext(Dispatchers.IO) {
                    val maxBytes = 5L * 1024L * 1024L
                    val text = contentResolver.openInputStream(uri)?.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var total = 0L
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            total += read
                            if (total > maxBytes) {
                                throw IllegalArgumentException("Backup file is too large (max 5 MB)")
                            }
                            out.write(buf, 0, read)
                        }
                        out.toString(Charsets.UTF_8.name())
                    } ?: throw IllegalStateException("Unable to read backup file")
                    val parsed = JSONObject(text)
                    if (parsed.optString("app") != "DCC-Lite-Chart" || parsed.optInt("formatVersion", 0) != 1) {
                        throw IllegalArgumentException("This is not a supported DCC Lite Chart backup")
                    }
                    text
                }
                if (!isFinishing && !isDestroyed && ::webView.isInitialized && pageReady) {
                    webView.evaluateJavascript("window.importChartBackup ? window.importChartBackup(" + JSONObject.quote(payload) + ") : false") { result ->
                        if (isFinishing || isDestroyed) return@evaluateJavascript
                        val ok = result?.trim() == "true"
                        Toast.makeText(
                            this@MainActivity,
                            if (ok) "Chart backup restored" else "Backup restore failed. Check Settings status.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } else if (!isFinishing && !isDestroyed) {
                    pendingImportBackupJson = payload
                    Toast.makeText(this@MainActivity, "Chart is loading — backup will restore automatically.", Toast.LENGTH_SHORT).show()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@MainActivity, "Backup failed: " + (e.message ?: "Invalid file"), Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    private var apiDialogShowing = false
    private var lastPromptedMarketKey = ""

    private val markets = mutableListOf<MarketRepository.Market>()
    private var currentMarketIdx = 0
    private var currentTf = "M5"
    @Volatile private var latestKnownPrice = 0.0
    @Volatile private var latestTickAtMs = 0L
    private val timeframes = listOf("M1", "M5", "M15", "M30", "H1", "H4", "D")

    private val alertReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncAlertsToChart()
            updateAlertBadge()
            activeAlertListRefresh?.invoke()
        }
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun prefs() = getSharedPreferences("oanda_prefs", Context.MODE_PRIVATE)

    private fun animateButtonText(tv: TextView, newText: String) {
        if (tv.text.toString() == newText) {
            tv.alpha = 1f
            return
        }
        tv.animate().cancel()
        tv.alpha = 1f
        tv.animate().alpha(0.55f).setDuration(65L).withEndAction {
            tv.text = newText
            if (!tv.isAttachedToWindow) {
                tv.alpha = 1f
                return@withEndAction
            }
            tv.animate().alpha(1f).setDuration(120L).setInterpolator(DecelerateInterpolator()).start()
        }.start()
    }

    private fun updateConnectionUi(state: String, dotColorHex: String, description: String) {
        if (isFinishing || isDestroyed) return
        if (::statusDot.isInitialized) {
            (statusDot.background as? GradientDrawable)?.setColor(Color.parseColor(dotColorHex))
            statusDot.contentDescription = description
            if (state == "connecting") {
                statusPulseAnimator?.let { anim ->
                    if (anim.isPaused) anim.resume() else if (!anim.isStarted) anim.start()
                }
            } else {
                statusPulseAnimator?.pause()
                statusDot.alpha = 1f
            }
        }
        if (pageReady && ::webView.isInitialized && state != lastConnectionState) {
            lastConnectionState = state
            webView.evaluateJavascript("window.setConnectionState && window.setConnectionState('$state');", null)
        }
    }

    private fun setSyncingIndicator(active: Boolean) {
        if (!::syncBar.isInitialized) return
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (active) {
                syncBar.visibility = View.VISIBLE
                syncBar.animate().cancel()
                syncBar.animate().alpha(1f).setDuration(140L).start()
                val parentW = (syncBar.parent as? View)?.width?.takeIf { it > 0 }
                    ?: resources.displayMetrics.widthPixels
                if (syncBarAnimator == null || syncBarLastWidth != parentW) {
                    syncBarAnimator?.cancel()
                    syncBarLastWidth = parentW
                    syncBar.layoutParams = (syncBar.layoutParams as FrameLayout.LayoutParams).apply {
                        width = (parentW * 0.45f).toInt().coerceAtLeast(dp(120))
                    }
                    syncBarAnimator = ObjectAnimator.ofFloat(syncBar, View.TRANSLATION_X, -parentW * 0.45f, parentW.toFloat()).apply {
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

    private fun installSheetHeaderDrag(dialog: BottomSheetDialog, target: View, sheetView: View) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startTranslationY = 0f
        var dragging = false
        var velocityTracker: VelocityTracker? = null

        fun cancelSheetAnimator() {
            (sheetView.tag as? ValueAnimator)?.cancel()
            sheetView.tag = null
        }

        target.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelSheetAnimator()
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
                        cancelSheetAnimator()
                        sheetView.tag = ValueAnimator.ofFloat(sheetView.translationY, endY).apply {
                            duration = if (dismiss) 190L else 230L
                            interpolator = DecelerateInterpolator(1.8f)
                            addUpdateListener { animator ->
                                sheetView.translationY = animator.animatedValue as Float
                            }
                            if (dismiss) {
                                addListener(object : android.animation.AnimatorListenerAdapter() {
                                    override fun onAnimationEnd(animation: android.animation.Animator) {
                                        if (dialog.isShowing && !isFinishing && !isDestroyed) {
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

    // ---------------- Bottom Navigation ----------------

    private fun setBottomNavActive(key: String) {
        activeNavItem = key
        navButtons.forEach { (itemKey, btn) ->
            val isActive = itemKey == key && key.isNotEmpty()
            btn.background = if (isActive) {
                UiTheme.ripplePill(this@MainActivity, "#1C2636", UiTheme.RADIUS_MD, "#2D3C52")
            } else {
                UiTheme.ripplePill(this@MainActivity, "#00000000", UiTheme.RADIUS_MD)
            }
            if (btn.childCount >= 2) {
                val topView = btn.getChildAt(0)
                val label = btn.getChildAt(1) as? TextView
                val isHiddenDraw = itemKey == "draw" && drawingsHidden
                val fgHex = when {
                    isHiddenDraw -> "#D67A80"
                    isActive -> UiTheme.ACCENT
                    else -> UiTheme.TEXT_MUTED
                }
                when (topView) {
                    is ImageView -> topView.setImageTintList(ColorStateList.valueOf(Color.parseColor(fgHex)))
                    is FrameLayout -> {
                        val innerIcon = topView.getChildAt(0) as? ImageView
                        innerIcon?.setImageTintList(ColorStateList.valueOf(Color.parseColor(fgHex)))
                    }
                    is TextView -> {
                        topView.background = UiTheme.pill(
                            this@MainActivity,
                            if (isActive) "#263348" else "#1A2332",
                            UiTheme.RADIUS_SM,
                            if (isActive) UiTheme.ACCENT else UiTheme.BORDER_BRIGHT
                        )
                    }
                }
                if (label != null) {
                    UiTheme.styleTextView(label, UiTheme.SIZE_CAPTION, fgHex, isActive, Gravity.CENTER)
                }
            }
        }
    }

    private fun onBottomNavItemSelected(key: String) {
        setBottomNavActive(key)
        when (key) {
            "timeframe" -> showTimeframeSheet()
            "alert" -> showAlertDialog()
            "draw" -> {
                js("window.openDrawingPopup();")
                setBottomNavActive("")
            }
            "ai" -> {
                if (activeAiNewsDialog?.isShowing == true) return
                activeAiNewsDialog = com.oanda.litechart.ainews.AiNewsDialog.show(
                    activity = this@MainActivity,
                    repo = aiNewsRepo,
                    activeSymbolProvider = { markets.getOrNull(currentMarketIdx)?.let { m -> m.symbol to m.name } },
                    activeTimeframeProvider = { currentTf },
                    chartSnapshotProvider = { buildActiveChartSnapshot() },
                    onDismissed = {
                        activeAiNewsDialog = null
                        setBottomNavActive("")
                    }
                )
            }
        }
    }

    private fun showTimeframeSheet() {
        if (activeTimeframeDialog?.isShowing == true) return
        activeTimeframeDialog = UnifiedBottomSheet.show(
            activity = this,
            title = "Timeframe",
            subtitle = "Select chart timeframe",
            onDismiss = {
                activeTimeframeDialog = null
                setBottomNavActive("")
            }
        ) { content ->
            // Vertically scrollable timeframe list (like watchlist menu)
            val scroll = ScrollView(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                isFillViewport = true
                isNestedScrollingEnabled = true
                overScrollMode = View.OVER_SCROLL_NEVER
            }
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            timeframes.forEachIndexed { index, tf ->
                val selected = tf == currentTf
                val chip = TextView(this@MainActivity).apply {
                    text = tf
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(if (selected) UiTheme.ACCENT_DARK else UiTheme.TEXT_PRIMARY))
                    gravity = Gravity.CENTER
                    setPadding(UiTheme.dp(this@MainActivity, 16), UiTheme.dp(this@MainActivity, 10), UiTheme.dp(this@MainActivity, 16), UiTheme.dp(this@MainActivity, 10))
                    background = UiTheme.ripplePill(
                        this@MainActivity,
                        if (selected) UiTheme.ACCENT else UiTheme.SURFACE_SUBTLE,
                        UiTheme.RADIUS_MD,
                        if (selected) UiTheme.ACCENT else UiTheme.BORDER_BRIGHT
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        UiTheme.dp(this@MainActivity, 44)
                    ).apply {
                        if (index > 0) topMargin = UiTheme.dp(this@MainActivity, 6)
                        bottomMargin = UiTheme.dp(this@MainActivity, 6)
                        leftMargin = UiTheme.dp(this@MainActivity, 12)
                        rightMargin = UiTheme.dp(this@MainActivity, 12)
                    }
                    setOnClickListener {
                        it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        selectTimeframe(tf)
                        activeTimeframeDialog?.dismiss()
                    }
                }
                row.addView(chip)
            }
            scroll.addView(row)
            content.addView(scroll)
        }

    }



    private fun js(code: String) {
        if (pageReady && !isFinishing && !isDestroyed && ::webView.isInitialized) {
            webView.evaluateJavascript(code, null)
        }
    }

    // ---------------- Markets ----------------

    private fun loadMarkets() {
        markets.clear()
        markets.addAll(viewModel.marketRepoLoadMarkets())
        if (markets.isEmpty()) markets.addAll(viewModel.marketRepoDefaultMarkets())
    }

    private fun saveMarkets() {
        viewModel.marketRepoSaveMarkets(markets)
    }

    private fun setSymbolButtonTitle(name: String, animate: Boolean = false) {
        if (!::symbolNameTv.isInitialized) return
        val label = "$name \u25BE"
        if (animate) animateButtonText(symbolNameTv, label)
        else symbolNameTv.text = label
        if (::symbolBtn.isInitialized) {
            symbolBtn.contentDescription = "Select market and watchlist, current $name"
        }
    }

    private fun updateSymbolButtonHud(
        o: String,
        h: String,
        l: String,
        c: String,
        dayText: String,
        dayDir: Int
    ) {
        if (!::symbolOhlcTv.isInitialized || !::symbolDayTv.isInitialized) return
        if (o.isBlank() || h.isBlank() || l.isBlank() || c.isBlank()) {
            symbolOhlcTv.visibility = View.GONE
            symbolOhlcTv.text = ""
        } else {
            val ssb = android.text.SpannableStringBuilder()
            val labelColor = Color.parseColor(UiTheme.TEXT_MUTED)
            val valColor = Color.parseColor(UiTheme.TEXT_PRIMARY)
            fun appendPair(prefix: String, label: String, value: String) {
                if (prefix.isNotEmpty()) ssb.append(prefix)
                val lStart = ssb.length
                ssb.append(label).append(' ')
                ssb.setSpan(
                    android.text.style.ForegroundColorSpan(labelColor),
                    lStart,
                    ssb.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                val vStart = ssb.length
                ssb.append(value)
                ssb.setSpan(
                    android.text.style.ForegroundColorSpan(valColor),
                    vStart,
                    ssb.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            appendPair("", "O", o)
            appendPair("  ", "H", h)
            appendPair("  ", "L", l)
            appendPair("  ", "C", c)
            symbolOhlcTv.text = ssb
            symbolOhlcTv.visibility = View.VISIBLE
        }

        if (dayText.isBlank()) {
            symbolDayTv.visibility = View.GONE
            symbolDayTv.text = ""
        } else {
            symbolDayTv.text = "DAY $dayText"
            symbolDayTv.setTextColor(
                when {
                    dayDir > 0 -> Color.parseColor(UiTheme.BULLISH)
                    dayDir < 0 -> Color.parseColor(UiTheme.BEARISH)
                    else -> Color.parseColor(UiTheme.TEXT_MUTED)
                }
            )
            symbolDayTv.visibility = View.VISIBLE
        }
        if (::symbolBtn.isInitialized && ::symbolNameTv.isInitialized) {
            val sym = symbolNameTv.text?.toString()?.replace("\u25BE", "")?.trim().orEmpty()
            val parts = mutableListOf("Select market and watchlist")
            if (sym.isNotEmpty()) parts.add(sym)
            if (dayText.isNotBlank()) parts.add("DAY $dayText")
            if (o.isNotBlank() && c.isNotBlank()) parts.add("Open $o High $h Low $l Close $c")
            symbolBtn.contentDescription = parts.joinToString(", ")
        }
    }

    private fun selectMarket(idx: Int, forceReload: Boolean = false) {
        if (idx < 0 || idx >= markets.size) return
        val prevSym = markets.getOrNull(currentMarketIdx)?.symbol
        currentMarketIdx = idx
        val m = markets[idx]
        if (m.symbol != prevSym) {
            val cachedQuote = oanda.getCachedWatchlistQuote(isLiveAccount(), m.symbol)
            latestKnownPrice = cachedQuote?.price ?: 0.0
            latestSpread = -1.0
            latestTickAtMs = cachedQuote?.updatedAtMs ?: 0L
            updateSymbolButtonHud("", "", "", "", "", 0)
        }
        viewModel.marketRepoSaveLastSymbol(m.symbol)
        setSymbolButtonTitle(m.name, animate = true)
        updateAlertBadge()
        reloadFeed(forceReload)
    }

    private fun selectTimeframe(tf: String) {
        currentTf = tf
        viewModel.selectTimeframe(tf)
        if (::bottomTfBadgeTv.isInitialized) {
            animateButtonText(bottomTfBadgeTv, tf)
            navButtons["timeframe"]?.contentDescription = "Timeframe $tf — tap to switch"
        }
        reloadFeed(false)
    }

    // ---------------- Swipe-up BottomSheet Symbol Selector ----------------

    private fun showSymbolBottomSheet() {
        if (activeWatchlistDialog?.isShowing == true) return
        prefetchForWatchlistSheet()
        val dialog = BottomSheetDialog(this)
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(UiTheme.SURFACE_ELEVATED))
            setPadding(UiTheme.dp(this@MainActivity, 16), UiTheme.dp(this@MainActivity, 10), UiTheme.dp(this@MainActivity, 16), UiTheme.dp(this@MainActivity, 16))
        }

        val handle = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(UiTheme.dp(this@MainActivity, 40), UiTheme.dp(this@MainActivity, 4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = UiTheme.dp(this@MainActivity, 12)
            }
            background = UiTheme.pill(this@MainActivity, "#3B4252", 2)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiTheme.dp(this@MainActivity, 10))
        }
        val title = TextView(this).apply {
            text = "Watchlist & Symbols"
            setTextColor(Color.parseColor(UiTheme.TEXT_PRIMARY))
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val addBtn = TextView(this).apply {
            text = "+ Add"
            setTextColor(Color.parseColor(UiTheme.ACCENT_DARK))
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            background = UiTheme.ripplePill(this@MainActivity, UiTheme.ACCENT, 8, rippleColor = "#33171A20")
            setPadding(UiTheme.dp(this@MainActivity, 12), UiTheme.dp(this@MainActivity, 6), UiTheme.dp(this@MainActivity, 12), UiTheme.dp(this@MainActivity, 6))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                dialog.dismiss()
                showAddDialog()
            }
        }
        header.addView(title)
        header.addView(addBtn)

        val searchInput = EditText(this).apply {
            hint = "Search symbol (e.g. XAU, BTC, EUR)..."
            setHintTextColor(Color.parseColor(UiTheme.TEXT_MUTED))
            setTextColor(Color.parseColor(UiTheme.TEXT_PRIMARY))
            textSize = 13.5f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            background = UiTheme.pill(this@MainActivity, "#222631", 10, "#323846")
            setPadding(UiTheme.dp(this@MainActivity, 12), UiTheme.dp(this@MainActivity, 10), UiTheme.dp(this@MainActivity, 12), UiTheme.dp(this@MainActivity, 10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiTheme.dp(this@MainActivity, 10) }
        }

        val listHeight = (resources.displayMetrics.heightPixels * 0.52f).toInt().coerceIn(UiTheme.dp(this@MainActivity, 180), UiTheme.dp(this@MainActivity, 340))
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, listHeight)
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
            val quoteFresh = quote != null && quote.updatedAtMs > latestTickAtMs
            val price = if (isSelected && latestKnownPrice > 0.0 && !quoteFresh) {
                latestKnownPrice
            } else {
                quote?.price ?: if (isSelected && latestKnownPrice > 0.0) latestKnownPrice else null
            }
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
                val absFormatted = formatPriceForSymbol(symbol, kotlin.math.abs(changeAbs))
                val pctFormatted = String.format(java.util.Locale.US, "%.2f%%", kotlin.math.abs(pct))
                val absIsZero = absFormatted.toDoubleOrNull() == 0.0
                val pctIsZero = pctFormatted == "0.00%"
                val absSign = if (absIsZero) "" else if (changeAbs > 0.0) "+" else "-"
                val pctSign = if (pctIsZero) "" else if (pct > 0.0) "+" else "-"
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

        val rowEntries = mutableListOf<Triple<MarketRepository.Market, View, Int>>()
        var currentFilterText = ""
        val emptyTv = TextView(this).apply {
            setTextColor(Color.parseColor(UiTheme.TEXT_MUTED))
            textSize = 12.5f
            gravity = Gravity.CENTER
            setPadding(UiTheme.dp(this@MainActivity, 16), UiTheme.dp(this@MainActivity, 22), UiTheme.dp(this@MainActivity, 16), UiTheme.dp(this@MainActivity, 22))
            background = UiTheme.pill(this@MainActivity, "#1E222B", 9)
            visibility = View.GONE
        }

        fun applyFilter(filter: String) {
            currentFilterText = filter
            val q = filter.trim().uppercase(java.util.Locale.US)
            var matchCount = 0
            for ((m, row, _) in rowEntries) {
                val matches = q.isEmpty() || m.name.uppercase(java.util.Locale.US).contains(q) || m.symbol.uppercase(java.util.Locale.US).contains(q)
                row.visibility = if (matches) View.VISIBLE else View.GONE
                if (matches) matchCount++
            }
            if (matchCount == 0) {
                emptyTv.text = "No markets match \"${filter.trim()}\""
                emptyTv.visibility = View.VISIBLE
            } else {
                emptyTv.visibility = View.GONE
            }
        }

        fun buildRows() {
            listContainer.removeAllViews()
            quoteViews.clear()
            rowEntries.clear()
            val isLive = isLiveAccount()
            markets.forEachIndexed { idx, m ->
                val isSelected = idx == currentMarketIdx
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(UiTheme.dp(this@MainActivity, 12), UiTheme.dp(this@MainActivity, 11), UiTheme.dp(this@MainActivity, 8), UiTheme.dp(this@MainActivity, 11))
                    background = UiTheme.ripplePill(this@MainActivity, if (isSelected) "#262C3A" else "#1E222B", 9, if (isSelected) UiTheme.ACCENT else null)
                    isClickable = true
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = UiTheme.dp(this@MainActivity, 6) }
                    setOnClickListener {
                        it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        dialog.dismiss()
                        selectMarket(idx)
                    }
                }

                val col = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        rightMargin = UiTheme.dp(this@MainActivity, 4)
                    }
                }
                val nameTv = TextView(this).apply {
                    text = m.name
                    setTextColor(Color.parseColor(if (isSelected) UiTheme.ACCENT else UiTheme.TEXT_PRIMARY))
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                val symTv = TextView(this).apply {
                    text = if (oanda.isCryptoSymbol(m.symbol)) "${m.symbol} · BINANCE" else "${m.symbol} · OANDA"
                    setTextColor(Color.parseColor(UiTheme.TEXT_MUTED))
                    textSize = 11f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                col.addView(nameTv)
                col.addView(symTv)

                val pView = TextView(this@MainActivity).apply {
                    textSize = 12.5f
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                    gravity = Gravity.END
                    maxLines = 1
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    fontFeatureSettings = "tnum"
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { gravity = Gravity.END }
                }
                val pctView = TextView(this@MainActivity).apply {
                    textSize = 10f
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                    gravity = Gravity.END
                    maxLines = 1
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    fontFeatureSettings = "tnum"
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        gravity = Gravity.END
                        topMargin = UiTheme.dp(this@MainActivity, 1)
                    }
                }
                val priceCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                    // Cap the price column width so long prices (e.g. crypto with many decimals)
                    // never push the symbol name off the row on narrow screens.
                    val maxPriceW = (resources.displayMetrics.widthPixels * 0.30f).toInt().coerceAtLeast(UiTheme.dp(this@MainActivity, 80))
                    layoutParams = LinearLayout.LayoutParams(
                        maxPriceW,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    setPadding(UiTheme.dp(this@MainActivity, 8), 0, UiTheme.dp(this@MainActivity, 4), 0)
                    addView(pView)
                    addView(pctView)
                }
                quoteViews[m.symbol] = Pair(pView, pctView)
                applyQuoteToViews(m.symbol, isSelected, oanda.getCachedWatchlistQuote(isLive, m.symbol))

                val moreBtn = TextView(this).apply {
                    text = "\u22EE"
                    contentDescription = "Market options for ${m.name}"
                    setTextColor(Color.parseColor(UiTheme.TEXT_MUTED))
                    textSize = 16f
                    gravity = Gravity.CENTER
                    background = UiTheme.ripplePill(this@MainActivity, "#00000000", 8)
                    isClickable = true
                    minimumHeight = UiTheme.dp(this@MainActivity, 40)
                    layoutParams = LinearLayout.LayoutParams(UiTheme.dp(this@MainActivity, 36), UiTheme.dp(this@MainActivity, 40))
                    setPadding(0, UiTheme.dp(this@MainActivity, 4), 0, UiTheme.dp(this@MainActivity, 4))
                    setOnClickListener {
                        dialog.dismiss()
                        showMarketOptions(idx)
                    }
                }

                row.setOnLongClickListener {
                    if (currentFilterText.trim().isNotEmpty()) return@setOnLongClickListener false
                    val dragData = ClipData.newPlainText("market-index", idx.toString())
                    row.startDragAndDrop(dragData, View.DragShadowBuilder(row), row, 0)
                    true
                }
                row.setOnDragListener { view, event ->
                    when (event.action) {
                        android.view.DragEvent.ACTION_DRAG_STARTED -> {
                            currentFilterText.trim().isEmpty() &&
                                event.localState != null &&
                                event.clipDescription?.label == "market-index"
                        }
                        android.view.DragEvent.ACTION_DRAG_ENTERED -> {
                            view.background = UiTheme.pill(this@MainActivity, "#343B4A", 9, UiTheme.ACCENT)
                            true
                        }
                        android.view.DragEvent.ACTION_DRAG_EXITED -> {
                            view.background = UiTheme.ripplePill(this@MainActivity, if (isSelected) "#262C3A" else "#1E222B", 9, if (isSelected) UiTheme.ACCENT else null)
                            true
                        }
                        android.view.DragEvent.ACTION_DROP -> {
                            val from = event.clipData?.takeIf { it.itemCount > 0 }
                                ?.getItemAt(0)?.text?.toString()?.toIntOrNull()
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
                                setSymbolButtonTitle(markets[currentMarketIdx].name)
                                buildRows()
                            }
                            true
                        }
                        android.view.DragEvent.ACTION_DRAG_ENDED -> {
                            view.background = UiTheme.ripplePill(this@MainActivity, if (isSelected) "#262C3A" else "#1E222B", 9, if (isSelected) UiTheme.ACCENT else null)
                            true
                        }
                        else -> true
                    }
                }
                row.addView(col)
                row.addView(priceCol)
                row.addView(moreBtn)
                listContainer.addView(row)
                rowEntries.add(Triple(m, row, idx))
            }
            listContainer.addView(emptyTv)
            applyFilter(currentFilterText)
        }

        val startPolling: () -> Unit = {
            watchlistQuoteJob?.cancel()
            watchlistQuoteJob = lifecycleScope.launch {
                while (isActive && dialog.isShowing && !isFinishing && !isDestroyed) {
                    val symbols = markets.map { it.symbol }
                    val isLive = isLiveAccount()
                    val fresh = oanda.fetchWatchlistQuotes(getToken(), isLive, symbols)
                    if (isActive && dialog.isShowing && !isFinishing && !isDestroyed && fresh.isNotEmpty()) {
                        val activeSym = markets.getOrNull(currentMarketIdx)?.symbol
                        for ((sym, quote) in fresh) {
                            applyQuoteToViews(sym, sym == activeSym, quote)
                        }
                    }
                    delay(3000L)
                }
            }
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                applyFilter(s?.toString() ?: "")
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        buildRows()
        sheet.addView(handle)
        sheet.addView(header)
        sheet.addView(searchInput)
        sheet.addView(scroll)
        dialog.setContentView(sheet)
        dialog.setOnDismissListener {
            watchlistQuoteJob?.cancel()
            watchlistQuoteJob = null
            if (activeWatchlistDialog === dialog) {
                activeWatchlistDialog = null
                activeWatchlistPollingStarter = null
                setBottomNavActive("")
            }
        }
        dialog.setOnShowListener {
            activeWatchlistPollingStarter = startPolling
            val bottomSheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            bottomSheet?.let {
                val behavior = com.google.android.material.bottomsheet.BottomSheetBehavior.from(it)
                behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
                behavior.skipCollapsed = true
                // Keep native sheet dragging disabled; only the selector header owns drag-to-dismiss.
                behavior.isDraggable = false
                it.translationY = 0f
                installSheetHeaderDrag(dialog, handle, it)
                installSheetHeaderDrag(dialog, header, it)
                installSheetHeaderDrag(dialog, title, it)
                androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(it) { v, insets ->
                    val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
                    v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, nav)
                    insets
                }
                androidx.core.view.ViewCompat.requestApplyInsets(it)
            }
            startPolling()
        }
        activeWatchlistDialog = dialog
        dialog.show()
    }

    private fun validateSymbol(sym: String): String? = NetworkUtils.validateSymbolFormat(sym)

    private fun showMarketOptions(idx: Int) {
        if (activePopupDialog?.isShowing == true) return
        val m = markets[idx]
        val opts = arrayOf<CharSequence>("Rename", "Delete")
        val d = AlertDialog.Builder(this)
            .setTitle("${m.name} (${m.symbol})")
            .setItems(opts) { _, which ->
                if (which == 0) showRenameDialog(idx) else showDeleteConfirm(idx)
            }
            .setNegativeButton("Cancel", null)
            .create()
        d.setOnDismissListener { if (activePopupDialog === d) activePopupDialog = null }
        activePopupDialog = d
        d.show()
    }

    private fun showRenameDialog(idx: Int) {
        try { if (activePopupDialog?.isShowing == true) activePopupDialog?.dismiss() } catch (_: Exception) {}
        val m = markets[idx]
        val input = EditText(this).apply {
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            setText(m.name)
            setSelectAllOnFocus(true)
            setSelection(text.length)
        }
        val d = AlertDialog.Builder(this)
            .setTitle("Rename market")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val nm = input.text.toString().trim()
                if (nm.isNotEmpty()) {
                    m.name = nm
                    saveMarkets()
                    if (idx == currentMarketIdx) setSymbolButtonTitle(m.name)
                }
            }
            .setNegativeButton("Cancel", null)
            .create()
        d.setOnDismissListener { if (activePopupDialog === d) activePopupDialog = null }
        activePopupDialog = d
        d.show()
    }

    private fun showDeleteConfirm(idx: Int) {
        try { if (activePopupDialog?.isShowing == true) activePopupDialog?.dismiss() } catch (_: Exception) {}
        if (markets.size <= 1) {
            Toast.makeText(this, "Keep at least one market", Toast.LENGTH_SHORT).show()
            return
        }
        val m = markets[idx]
        val d = AlertDialog.Builder(this)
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
                    latestKnownPrice = 0.0
                    latestSpread = -1.0
                    latestTickAtMs = 0L
                    selectMarket(currentMarketIdx, false)
                } else {
                    setSymbolButtonTitle(markets[currentMarketIdx].name)
                }
            }
            .setNegativeButton("Cancel", null)
            .create()
        d.setOnDismissListener { if (activePopupDialog === d) activePopupDialog = null }
        activePopupDialog = d
        d.show()
    }

    private fun showAddDialog() {
        if (activePopupDialog?.isShowing == true) return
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
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_NEXT
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        val nameInput = EditText(this).apply {
            hint = "Display name (optional)"
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
        }
        box.addView(info)
        box.addView(symInput)
        box.addView(nameInput)

        val d = AlertDialog.Builder(this)
            .setTitle("Add market")
            .setView(box)
            .setPositiveButton("Add") { _, _ ->
                val sym = symInput.text.toString().trim().uppercase(java.util.Locale.US).replace(" ", "")
                val nm = nameInput.text.toString().trim()
                val err = validateSymbol(sym)
                if (err != null) {
                    Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                } else {
                    val existing = markets.indexOfFirst { it.symbol == sym }
                    if (existing >= 0) {
                        selectMarket(existing)
                    } else {
                        markets.add(MarketRepository.Market(sym, if (nm.isEmpty()) sym else nm))
                        saveMarkets()
                        selectMarket(markets.size - 1)
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .create()
        d.setOnDismissListener { if (activePopupDialog === d) activePopupDialog = null }
        activePopupDialog = d
        d.show()
    }

    // ---------------- Price Alerts ----------------

    private fun loadAlerts(): JSONArray = AlertStore.load(this)

    private fun ensureAlertServiceRunning(resetAuthBackoff: Boolean = false) {
        // P3: Alert polling is handled by WorkManager (AlertPollWorker).
        if (AlertStore.hasActiveAlerts(this)) {
            AlertWorkerController.enqueueAlertPolling(this)
        } else {
            AlertWorkerController.cancelAlertPolling(this)
            // Also stop the legacy foreground service if it was running
            val intent = Intent(this, PriceAlertService::class.java)
            try { stopService(intent) } catch (_: Exception) {}
        }
    }

    private fun updateAlertBadge() {
        if (!::alertBadgeTv.isInitialized || markets.isEmpty()) return
        val curSym = markets[currentMarketIdx].symbol
        val arr = loadAlerts()
        var count = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("symbol", "") == curSym) count++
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
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("symbol", "") == curSym) {
                filtered.put(o)
            }
        }
        js("if(window.setChartAlerts) window.setChartAlerts(${filtered});")
    }

    private fun showAlertDialog(prefillPrice: String? = null) {
        if (markets.isEmpty()) return
        if (activeAlertDialog?.isShowing == true) {
            if (!prefillPrice.isNullOrBlank()) {
                try { activeAlertDialog?.dismiss() } catch (_: Exception) {}
            } else {
                return
            }
        }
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
            setBackgroundColor(Color.parseColor(UiTheme.SURFACE_ELEVATED))
            setPadding(UiTheme.dp(this@MainActivity, 16), UiTheme.dp(this@MainActivity, 12), UiTheme.dp(this@MainActivity, 16), UiTheme.dp(this@MainActivity, 18))
        }

        val dragHandle = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(UiTheme.dp(this@MainActivity, 40), UiTheme.dp(this@MainActivity, 4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = UiTheme.dp(this@MainActivity, 10)
            }
            background = UiTheme.pill(this@MainActivity, "#3B4252", 2)
        }

        val title = TextView(this).apply {
            text = "Price alerts"
            setTextColor(Color.parseColor(UiTheme.ACCENT))
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, UiTheme.dp(this@MainActivity, 3))
        }
        val symbolSubtitle = TextView(this).apply {
            text = "${m.name} · ${m.symbol}"
            setTextColor(Color.parseColor(UiTheme.TEXT_MUTED))
            textSize = 11f
            setPadding(0, 0, 0, UiTheme.dp(this@MainActivity, 8))
        }

        val alertHeader = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(dragHandle)
            addView(title)
            addView(symbolSubtitle)
        }

        val notifDenied = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        val notifBanner = TextView(this).apply {
            text = "Notifications are blocked. Tap to enable alerts in system settings."
            setTextColor(Color.parseColor("#F5D79B"))
            textSize = 11.5f
            setPadding(UiTheme.dp(this@MainActivity, 10), UiTheme.dp(this@MainActivity, 8), UiTheme.dp(this@MainActivity, 10), UiTheme.dp(this@MainActivity, 8))
            background = UiTheme.ripplePill(this@MainActivity, "#3A2E1B", 8, "#A68346")
            visibility = if (notifDenied) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiTheme.dp(this@MainActivity, 10) }
            setOnClickListener {
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                        putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName)
                    })
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "Enable notifications in App Info", Toast.LENGTH_SHORT).show()
                }
            }
        }
        val refreshNotifBanner: () -> Unit = {
            val denied = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            notifBanner.visibility = if (denied) View.VISIBLE else View.GONE
        }

        val curTv = TextView(this).apply {
            text = if (latestKnownPrice > 0) "Current Price: ${formatPriceForSymbol(m.symbol, latestKnownPrice)}" else "Current price unavailable — pick direction below"
            setTextColor(Color.parseColor(UiTheme.TEXT_MUTED))
            textSize = 12f
            setPadding(0, 0, 0, UiTheme.dp(this@MainActivity, 10))
        }

        var manualDir = "ABOVE"
        val dirRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = if (latestKnownPrice > 0.0) View.GONE else View.VISIBLE
            setPadding(0, 0, 0, UiTheme.dp(this@MainActivity, 10))
        }
        val aboveChip = TextView(this).apply {
            text = "▲ Above"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(UiTheme.dp(this@MainActivity, 12), UiTheme.dp(this@MainActivity, 8), UiTheme.dp(this@MainActivity, 12), UiTheme.dp(this@MainActivity, 8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = UiTheme.dp(this@MainActivity, 6) }
        }
        val belowChip = TextView(this).apply {
            text = "▼ Below"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(UiTheme.dp(this@MainActivity, 12), UiTheme.dp(this@MainActivity, 8), UiTheme.dp(this@MainActivity, 12), UiTheme.dp(this@MainActivity, 8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        fun refreshDirChips() {
            val isAbove = manualDir == "ABOVE"
            aboveChip.setTextColor(Color.parseColor(if (isAbove) UiTheme.ACCENT_DARK else UiTheme.BULLISH))
            aboveChip.background = UiTheme.ripplePill(this@MainActivity, if (isAbove) UiTheme.BULLISH else UiTheme.SURFACE_SUBTLE, 8, UiTheme.BULLISH)
            belowChip.setTextColor(Color.parseColor(if (!isAbove) UiTheme.ACCENT_DARK else UiTheme.BEARISH))
            belowChip.background = UiTheme.ripplePill(this@MainActivity, if (!isAbove) UiTheme.BEARISH else UiTheme.SURFACE_SUBTLE, 8, UiTheme.BEARISH)
        }
        aboveChip.setOnClickListener { manualDir = "ABOVE"; refreshDirChips() }
        belowChip.setOnClickListener { manualDir = "BELOW"; refreshDirChips() }
        refreshDirChips()
        dirRow.addView(aboveChip)
        dirRow.addView(belowChip)

        fun parseAlertPrice(raw: String): Double? {
            val cleaned = raw.trim().replace(" ", "")
            val normalized = when {
                cleaned.contains(',') && cleaned.contains('.') -> cleaned.replace(",", "")
                cleaned.count { it == ',' } == 1 -> cleaned.replace(',', '.')
                else -> cleaned.replace(",", "")
            }
            return normalized.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
        }

        val isCurrentCrypto = oanda.isCryptoSymbol(m.symbol)
        var selectedTriggerMode = "MID"
        val triggerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = if (isCurrentCrypto) View.GONE else View.VISIBLE
            setPadding(0, 0, 0, dp(8))
        }
        val triggerLabel = TextView(this).apply {
            text = "Trigger:"
            setTextColor(Color.parseColor("#9AA6B7"))
            textSize = 11f
            setPadding(0, 0, dp(8), 0)
        }
        triggerRow.addView(triggerLabel)
        val triggerChips = mutableMapOf<String, TextView>()
        fun refreshTriggerChips() {
            listOf("MID", "BID", "ASK").forEach { mode ->
                val chip = triggerChips[mode] ?: return@forEach
                val sel = selectedTriggerMode == mode
                chip.setTextColor(Color.parseColor(if (sel) UiTheme.ACCENT_DARK else UiTheme.TEXT_SECONDARY))
                chip.background = UiTheme.ripplePill(this@MainActivity, if (sel) UiTheme.ACCENT else UiTheme.SURFACE_SUBTLE, 7, if (sel) UiTheme.ACCENT else UiTheme.BORDER_BRIGHT)
            }
        }
        listOf("MID", "BID", "ASK").forEach { mode ->
            val chip = TextView(this).apply {
                text = mode
                textSize = 10.5f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(UiTheme.dp(this@MainActivity, 11), UiTheme.dp(this@MainActivity, 5), UiTheme.dp(this@MainActivity, 11), UiTheme.dp(this@MainActivity, 5))
                // Equal weight so chips share horizontal space and never overflow narrow sheets.
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = UiTheme.dp(this@MainActivity, 6) }
                setOnClickListener { selectedTriggerMode = mode; refreshTriggerChips() }
            }
            triggerChips[mode] = chip
            triggerRow.addView(chip)
        }
        refreshTriggerChips()

        val repeatCheck = CheckBox(this).apply {
            text = "Repeat (auto-rearms when price crosses back)"
            setTextColor(Color.parseColor(UiTheme.TEXT_SECONDARY))
            textSize = 11f
            setPadding(UiTheme.dp(this@MainActivity, 4), 0, 0, UiTheme.dp(this@MainActivity, 8))
        }

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiTheme.dp(this@MainActivity, 8))
        }

        val priceInput = EditText(this).apply {
            hint = "Target Price"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            if (!prefillPrice.isNullOrBlank()) {
                setText(prefillPrice)
                setSelection(prefillPrice.length)
            } else if (latestKnownPrice > 0) {
                setText(formatPriceForSymbol(m.symbol, latestKnownPrice))
            }
            setSelectAllOnFocus(true)
            textSize = 12.5f
            setTextColor(Color.parseColor(UiTheme.TEXT_PRIMARY))
            setHintTextColor(Color.parseColor(UiTheme.TEXT_MUTED))
            background = UiTheme.pill(this@MainActivity, "#222631", 8, "#3B4252")
            setPadding(UiTheme.dp(this@MainActivity, 12), UiTheme.dp(this@MainActivity, 9), UiTheme.dp(this@MainActivity, 12), UiTheme.dp(this@MainActivity, 9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = UiTheme.dp(this@MainActivity, 8)
            }
        }

        val addAlertBtn = TextView(this).apply {
            text = "+ Set Alert"
            setTextColor(Color.parseColor(UiTheme.ACCENT_DARK))
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            background = UiTheme.ripplePill(this@MainActivity, UiTheme.ACCENT, 8, rippleColor = "#33171A20")
            setPadding(UiTheme.dp(this@MainActivity, 14), UiTheme.dp(this@MainActivity, 10), UiTheme.dp(this@MainActivity, 14), UiTheme.dp(this@MainActivity, 10))
        }

        priceInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                addAlertBtn.performClick()
                true
            } else {
                false
            }
        }

        inputRow.addView(priceInput)
        inputRow.addView(addAlertBtn)

        var showAllAlerts = false
        val scopeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiTheme.dp(this@MainActivity, 4), 0, UiTheme.dp(this@MainActivity, 6))
        }
        val tabCurrent = TextView(this).apply {
            text = "This Symbol"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(UiTheme.dp(this@MainActivity, 10), UiTheme.dp(this@MainActivity, 6), UiTheme.dp(this@MainActivity, 10), UiTheme.dp(this@MainActivity, 6))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = UiTheme.dp(this@MainActivity, 6) }
        }
        val tabAll = TextView(this).apply {
            text = "All Alerts"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(UiTheme.dp(this@MainActivity, 10), UiTheme.dp(this@MainActivity, 6), UiTheme.dp(this@MainActivity, 10), UiTheme.dp(this@MainActivity, 6))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        fun refreshScopeTabs() {
            tabCurrent.setTextColor(Color.parseColor(if (!showAllAlerts) UiTheme.ACCENT_DARK else UiTheme.TEXT_SECONDARY))
            tabCurrent.background = UiTheme.ripplePill(this@MainActivity, if (!showAllAlerts) UiTheme.ACCENT else UiTheme.SURFACE_SUBTLE, 8, if (!showAllAlerts) UiTheme.ACCENT else UiTheme.BORDER_BRIGHT)
            tabAll.setTextColor(Color.parseColor(if (showAllAlerts) UiTheme.ACCENT_DARK else UiTheme.TEXT_SECONDARY))
            tabAll.background = UiTheme.ripplePill(this@MainActivity, if (showAllAlerts) UiTheme.ACCENT else UiTheme.SURFACE_SUBTLE, 8, if (showAllAlerts) UiTheme.ACCENT else UiTheme.BORDER_BRIGHT)
        }
        refreshScopeTabs()
        scopeRow.addView(tabCurrent)
        scopeRow.addView(tabAll)

        val listHeader = TextView(this).apply {
            text = "ACTIVE ALERTS"
            setTextColor(Color.parseColor(UiTheme.TEXT_MUTED))
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, UiTheme.dp(this@MainActivity, 4), 0, UiTheme.dp(this@MainActivity, 6))
        }
        val listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val alertListHeight = (resources.displayMetrics.heightPixels * 0.28f).toInt().coerceIn(UiTheme.dp(this@MainActivity, 120), UiTheme.dp(this@MainActivity, 200))
        val alertScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, alertListHeight)
            isFillViewport = true
            isNestedScrollingEnabled = true
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(listContainer)
        }

        fun updateCurrentPriceHeader() {
            curTv.text = if (latestKnownPrice > 0) "Current Price: ${formatPriceForSymbol(m.symbol, latestKnownPrice)}" else "Current price unavailable — pick direction below"
            dirRow.visibility = if (latestKnownPrice > 0.0) View.GONE else View.VISIBLE
        }

        fun showEditAlertPopup(alertId: Long, alertSym: String, oldTarget: Double, oldDir: String, oldMode: String, oldRepeat: Boolean, onSaved: () -> Unit) {
            if (activePopupDialog?.isShowing == true) return
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(14), dp(20), dp(4))
            }
            val editPrice = EditText(this).apply {
                hint = "Target Price"
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                isSingleLine = true
                setText(formatPriceForSymbol(alertSym, oldTarget))
                setSelectAllOnFocus(true)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiTheme.dp(this@MainActivity, 10) }
            }
            var selectedEditDir = if (oldDir == "BELOW") "BELOW" else "ABOVE"
            val editDirRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiTheme.dp(this@MainActivity, 8) }
            }
            val editAboveChip = TextView(this).apply {
                text = "▲ Above"
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(UiTheme.dp(this@MainActivity, 10), UiTheme.dp(this@MainActivity, 7), UiTheme.dp(this@MainActivity, 10), UiTheme.dp(this@MainActivity, 7))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = UiTheme.dp(this@MainActivity, 6) }
            }
            val editBelowChip = TextView(this).apply {
                text = "▼ Below"
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(UiTheme.dp(this@MainActivity, 10), UiTheme.dp(this@MainActivity, 7), UiTheme.dp(this@MainActivity, 10), UiTheme.dp(this@MainActivity, 7))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            fun refreshEditDirChips() {
                val isAbove = selectedEditDir == "ABOVE"
                editAboveChip.setTextColor(Color.parseColor(if (isAbove) UiTheme.ACCENT_DARK else UiTheme.BULLISH))
                editAboveChip.background = UiTheme.ripplePill(this@MainActivity, if (isAbove) UiTheme.BULLISH else UiTheme.SURFACE_SUBTLE, 8, UiTheme.BULLISH)
                editBelowChip.setTextColor(Color.parseColor(if (!isAbove) UiTheme.ACCENT_DARK else UiTheme.BEARISH))
                editBelowChip.background = UiTheme.ripplePill(this@MainActivity, if (!isAbove) UiTheme.BEARISH else UiTheme.SURFACE_SUBTLE, 8, UiTheme.BEARISH)
            }
            editAboveChip.setOnClickListener { selectedEditDir = "ABOVE"; refreshEditDirChips() }
            editBelowChip.setOnClickListener { selectedEditDir = "BELOW"; refreshEditDirChips() }
            refreshEditDirChips()
            editDirRow.addView(editAboveChip)
            editDirRow.addView(editBelowChip)

            val isSymCrypto = oanda.isCryptoSymbol(alertSym)
            var selectedEditMode = oldMode.uppercase(java.util.Locale.US).takeIf { it == "BID" || it == "ASK" } ?: "MID"
            val editModeRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                visibility = if (isSymCrypto) View.GONE else View.VISIBLE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiTheme.dp(this@MainActivity, 8) }
            }
            val editModeLabel = TextView(this).apply {
                text = "Trigger:"
                setTextColor(Color.parseColor(UiTheme.TEXT_MUTED))
                textSize = 11f
                setPadding(0, 0, UiTheme.dp(this@MainActivity, 8), 0)
            }
            editModeRow.addView(editModeLabel)
            val editModeChips = mutableMapOf<String, TextView>()
            fun refreshEditModeChips() {
                listOf("MID", "BID", "ASK").forEach { mode ->
                    val chip = editModeChips[mode] ?: return@forEach
                    val sel = selectedEditMode == mode
                    chip.setTextColor(Color.parseColor(if (sel) UiTheme.ACCENT_DARK else UiTheme.TEXT_SECONDARY))
                    chip.background = UiTheme.ripplePill(this@MainActivity, if (sel) UiTheme.ACCENT else UiTheme.SURFACE_SUBTLE, 7, if (sel) UiTheme.ACCENT else UiTheme.BORDER_BRIGHT)
                }
            }
            listOf("MID", "BID", "ASK").forEach { mode ->
                val chip = TextView(this).apply {
                    text = mode
                    textSize = 10.5f
                    setTypeface(null, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setPadding(UiTheme.dp(this@MainActivity, 11), UiTheme.dp(this@MainActivity, 5), UiTheme.dp(this@MainActivity, 11), UiTheme.dp(this@MainActivity, 5))
                    // Equal weight so chips share horizontal space and never overflow narrow sheets.
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = UiTheme.dp(this@MainActivity, 6) }
                    setOnClickListener { selectedEditMode = mode; refreshEditModeChips() }
                }
                editModeChips[mode] = chip
                editModeRow.addView(chip)
            }
            refreshEditModeChips()

            val editRepeat = CheckBox(this).apply {
                text = "Repeat (auto-rearms on cross back)"
                isChecked = oldRepeat
                setTextColor(Color.parseColor(UiTheme.TEXT_SECONDARY))
                textSize = 11f
                setPadding(UiTheme.dp(this@MainActivity, 4), 0, 0, UiTheme.dp(this@MainActivity, 8))
            }
            box.addView(editPrice)
            box.addView(editDirRow)
            if (!isSymCrypto) box.addView(editModeRow)
            box.addView(editRepeat)
            val ed = AlertDialog.Builder(this)
                .setTitle("Edit alert · $alertSym")
                .setView(box)
                .setPositiveButton("Save") { _, _ ->
                    val nextTarget = parseAlertPrice(editPrice.text.toString())
                    if (nextTarget == null) {
                        Toast.makeText(this, "Enter a valid price", Toast.LENGTH_SHORT).show()
                        return@setPositiveButton
                    }
                    val nextMode = if (isSymCrypto) "MID" else selectedEditMode
                    val nextDir = selectedEditDir
                    val savedOk = AlertStore.mutate(this) { fresh ->
                        for (j in 0 until fresh.length()) {
                            val item = fresh.optJSONObject(j) ?: continue
                            val itemId = item.optLong("id", Long.MIN_VALUE)
                            val isSelf = (alertId != Long.MIN_VALUE && itemId == alertId) ||
                                (alertId == Long.MIN_VALUE && itemId == Long.MIN_VALUE &&
                                    item.optString("symbol", "") == alertSym &&
                                    item.optString("dir", "") == oldDir &&
                                    kotlin.math.abs(item.optDouble("target", Double.NaN) - oldTarget) < 1e-9)
                            if (isSelf) continue
                            if (item.optString("symbol", "") == alertSym &&
                                item.optString("dir", "") == nextDir &&
                                item.optString("triggerMode", "MID") == nextMode &&
                                kotlin.math.abs(item.optDouble("target", Double.NaN) - nextTarget) < 1e-9
                            ) {
                                return@mutate fresh to false
                            }
                        }
                        val updated = JSONArray()
                        var matchedOnce = false
                        for (j in 0 until fresh.length()) {
                            val item = fresh.optJSONObject(j) ?: continue
                            val itemId = item.optLong("id", Long.MIN_VALUE)
                            val matched = !matchedOnce && (
                                (alertId != Long.MIN_VALUE && itemId == alertId) ||
                                    (alertId == Long.MIN_VALUE && itemId == Long.MIN_VALUE &&
                                        item.optString("symbol", "") == alertSym &&
                                        item.optString("dir", "") == oldDir &&
                                        kotlin.math.abs(item.optDouble("target", Double.NaN) - oldTarget) < 1e-9)
                            )
                            if (matched) {
                                matchedOnce = true
                                item.put("target", nextTarget)
                                item.put("dir", nextDir)
                                item.put("triggerMode", nextMode)
                                item.put("repeat", editRepeat.isChecked)
                                item.put("armed", true)
                            }
                            updated.put(item)
                        }
                        updated to true
                    }
                    if (!savedOk) {
                        Toast.makeText(this, "Another alert already exists at that price and side", Toast.LENGTH_SHORT).show()
                        return@setPositiveButton
                    }
                    updateAlertBadge()
                    syncAlertsToChart()
                    ensureAlertServiceRunning()
                    onSaved()
                }
                .setNegativeButton("Cancel", null)
                .create()
            ed.setOnDismissListener { if (activePopupDialog === ed) activePopupDialog = null }
            activePopupDialog = ed
            ed.show()
        }

        fun renderAlertList() {
            listContainer.removeAllViews()
            updateCurrentPriceHeader()
            val all = loadAlerts()
            var hasAny = false
            var activeCount = 0
            for (i in 0 until all.length()) {
                val o = all.optJSONObject(i) ?: continue
                val alertSym = o.optString("symbol", "").trim().uppercase(java.util.Locale.US)
                if (alertSym.isEmpty()) continue
                if (!showAllAlerts && alertSym != m.symbol) continue
                val target = o.optDouble("target", Double.NaN)
                if (!target.isFinite() || target <= 0.0) continue
                val dir = o.optString("dir", "ABOVE")
                val mode = o.optString("triggerMode", "MID").uppercase(java.util.Locale.US)
                val repeat = o.optBoolean("repeat", false)
                val armed = o.optBoolean("armed", true)
                val alertId = o.optLong("id", Long.MIN_VALUE)
                hasAny = true
                activeCount++
                val targetStr = formatPriceForSymbol(alertSym, target)
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = UiTheme.pill(this@MainActivity, "#222631", 8)
                    setPadding(UiTheme.dp(this@MainActivity, 12), UiTheme.dp(this@MainActivity, 8), UiTheme.dp(this@MainActivity, 6), UiTheme.dp(this@MainActivity, 8))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = UiTheme.dp(this@MainActivity, 6) }
                }
                val infoCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val symPrefix = if (showAllAlerts) "$alertSym · " else ""
                val info = TextView(this).apply {
                    text = "${symPrefix}${if (dir == "ABOVE") "\u25B2 Up" else "\u25BC Down"}  $targetStr"
                    setTextColor(Color.parseColor(if (dir == "ABOVE") UiTheme.BULLISH else UiTheme.BEARISH))
                    textSize = 12.5f
                    setTypeface(null, Typeface.BOLD)
                }
                infoCol.addView(info)
                val tags = mutableListOf<String>()
                if (mode != "MID" && !oanda.isCryptoSymbol(alertSym)) tags.add(mode)
                if (repeat) tags.add(if (armed) "REPEAT" else "RE-ARMING")
                if (tags.isNotEmpty()) {
                    val meta = TextView(this).apply {
                        text = tags.joinToString(" · ")
                        setTextColor(Color.parseColor(if (!armed) UiTheme.STATUS_CONNECTING else UiTheme.TEXT_MUTED))
                        textSize = 9.5f
                        setTypeface(null, Typeface.BOLD)
                    }
                    infoCol.addView(meta)
                }
                val editBtn = TextView(this).apply {
                    text = "\u270E"
                    contentDescription = "Edit alert at $targetStr"
                    setTextColor(Color.parseColor(UiTheme.TEXT_MUTED))
                    textSize = 14f
                    gravity = Gravity.CENTER
                    background = UiTheme.ripplePill(this@MainActivity, "#222631", 8, rippleColor = "#33D4C39E")
                    isClickable = true
                    minimumWidth = UiTheme.dp(this@MainActivity, 36)
                    minimumHeight = UiTheme.dp(this@MainActivity, 36)
                    layoutParams = LinearLayout.LayoutParams(UiTheme.dp(this@MainActivity, 36), UiTheme.dp(this@MainActivity, 36)).apply {
                        rightMargin = UiTheme.dp(this@MainActivity, 6)
                    }
                    setOnClickListener {
                        it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        showEditAlertPopup(alertId, alertSym, target, dir, mode, repeat) { renderAlertList() }
                    }
                }
                val delBtn = TextView(this).apply {
                    text = "✕"
                    contentDescription = "Delete alert at $targetStr"
                    setTextColor(Color.parseColor(UiTheme.BEARISH))
                    textSize = 14f
                    gravity = Gravity.CENTER
                    background = UiTheme.ripplePill(this@MainActivity, "#222631", 8, rippleColor = "#33F87171")
                    isClickable = true
                    minimumWidth = UiTheme.dp(this@MainActivity, 36)
                    minimumHeight = UiTheme.dp(this@MainActivity, 36)
                    layoutParams = LinearLayout.LayoutParams(UiTheme.dp(this@MainActivity, 36), UiTheme.dp(this@MainActivity, 36))
                    setOnClickListener {
                        it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        AlertStore.mutate(this@MainActivity) { fresh ->
                            val updated = JSONArray()
                            var removed = false
                            for (j in 0 until fresh.length()) {
                                val item = fresh.optJSONObject(j) ?: continue
                                val itemId = item.optLong("id", Long.MIN_VALUE)
                                val matchesById = alertId != Long.MIN_VALUE && itemId == alertId
                                val matchesFallback = !removed && alertId == Long.MIN_VALUE &&
                                    item.optString("symbol", "") == alertSym &&
                                    item.optString("dir", "") == dir &&
                                    kotlin.math.abs(item.optDouble("target", Double.NaN) - target) < 1e-9
                                if (!removed && (matchesById || matchesFallback)) {
                                    removed = true
                                    continue
                                }
                                updated.put(item)
                            }
                            updated to removed
                        }
                        updateAlertBadge()
                        syncAlertsToChart()
                        ensureAlertServiceRunning()
                        renderAlertList()
                    }
                }
                row.addView(infoCol)
                row.addView(editBtn)
                row.addView(delBtn)
                listContainer.addView(row)
            }
            if (!hasAny) {
                val emptyTv = TextView(this).apply {
                    text = if (showAllAlerts) "No active alerts across any market." else "No active alerts for ${m.name}. Add a target price above to get notified when price crosses it."
                    setTextColor(Color.parseColor(UiTheme.TEXT_MUTED))
                    textSize = 12f
                    setPadding(UiTheme.dp(this@MainActivity, 12), UiTheme.dp(this@MainActivity, 12), UiTheme.dp(this@MainActivity, 12), UiTheme.dp(this@MainActivity, 12))
                    background = UiTheme.pill(this@MainActivity, "#202631", 9)
                }
                listContainer.addView(emptyTv)
            }
            listHeader.text = (if (showAllAlerts) "ALL ALERTS" else "ACTIVE ALERTS") + "  ·  $activeCount"
        }

        tabCurrent.setOnClickListener { showAllAlerts = false; refreshScopeTabs(); renderAlertList() }
        tabAll.setOnClickListener { showAllAlerts = true; refreshScopeTabs(); renderAlertList() }

        addAlertBtn.setOnClickListener {
            if (!isCurrentCrypto && getToken().isBlank()) {
                Toast.makeText(this, "OANDA API token required for ${m.name} alerts", Toast.LENGTH_SHORT).show()
                showApiDialog(reasonMessage = "Enter your OANDA API token to monitor price alerts on ${m.name}.")
                return@setOnClickListener
            }
            val target = parseAlertPrice(priceInput.text.toString())
            if (target == null) {
                Toast.makeText(this, "Enter a valid price", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val modeToSave = if (isCurrentCrypto) "MID" else selectedTriggerMode
            val snapPrice = latestKnownPrice
            val snapSpread = latestSpread
            val refPrice = if (snapPrice > 0.0 && snapSpread >= 0.0) {
                when (modeToSave) {
                    "BID" -> (snapPrice - snapSpread / 2.0).coerceAtLeast(1e-9)
                    "ASK" -> snapPrice + snapSpread / 2.0
                    else -> snapPrice
                }
            } else snapPrice
            if (refPrice > 0.0 && kotlin.math.abs(target - refPrice) < 1e-9) {
                Toast.makeText(this, "Choose a price above or below the current $modeToSave price", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val dir = if (refPrice > 0.0) {
                if (target < refPrice) "BELOW" else "ABOVE"
            } else {
                manualDir
            }
            val repeatToSave = repeatCheck.isChecked
            val added = AlertStore.mutate(this) { arr ->
                var duplicate = false
                for (i in 0 until arr.length()) {
                    val existing = arr.optJSONObject(i) ?: continue
                    if (existing.optString("symbol", "") == m.symbol &&
                        existing.optString("dir", "") == dir &&
                        existing.optString("triggerMode", "MID") == modeToSave &&
                        kotlin.math.abs(existing.optDouble("target", Double.NaN) - target) < 1e-9
                    ) {
                        duplicate = true
                        break
                    }
                }
                if (duplicate) {
                    arr to false
                } else {
                    var maxId = 0L
                    for (i in 0 until arr.length()) {
                        val existingId = arr.optJSONObject(i)?.optLong("id", 0L) ?: 0L
                        if (existingId > maxId) maxId = existingId
                    }
                    val nextId = maxOf(System.currentTimeMillis(), maxId + 1L)
                    arr.put(JSONObject().apply {
                        put("id", nextId)
                        put("symbol", m.symbol)
                        put("target", target)
                        put("dir", dir)
                        put("triggerMode", modeToSave)
                        put("repeat", repeatToSave)
                        put("armed", true)
                    })
                    arr to true
                }
            }
            if (!added) {
                Toast.makeText(this, "Alert already exists at ${formatPriceForSymbol(m.symbol, target)}", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            updateAlertBadge()
            syncAlertsToChart()
            ensureAlertServiceRunning()
            renderAlertList()
            Toast.makeText(this, "Alert set at ${formatPriceForSymbol(m.symbol, target)}", Toast.LENGTH_SHORT).show()
        }

        renderAlertList()
        val hint = TextView(this).apply {
            text = "Alerts trigger when this market crosses your target price. Direction is auto-selected when live price is known."
            setTextColor(Color.parseColor("#8B95A5"))
            textSize = 10.5f
            setPadding(0, 0, 0, dp(6))
        }
        sheet.addView(alertHeader)
        sheet.addView(notifBanner)
        sheet.addView(curTv)
        sheet.addView(dirRow)
        sheet.addView(inputRow)
        if (!isCurrentCrypto) sheet.addView(triggerRow)
        sheet.addView(repeatCheck)
        sheet.addView(hint)
        sheet.addView(scopeRow)
        sheet.addView(listHeader)
        sheet.addView(alertScroll)
        val sheetScroll = ScrollView(this).apply {
            isFillViewport = false
            isNestedScrollingEnabled = true
            overScrollMode = View.OVER_SCROLL_NEVER
            setBackgroundColor(Color.parseColor(UiTheme.SURFACE_ELEVATED))
            addView(sheet)
        }
        dialog.setContentView(sheetScroll)
        dialog.setOnDismissListener {
            activeAlertListRefresh = null
            activeAlertPriceRefresh = null
            activeAlertNotifRefresh = null
            if (activeAlertDialog === dialog) {
                activeAlertDialog = null
                setBottomNavActive("")
            }
        }
        dialog.setOnShowListener {
            activeAlertListRefresh = {
                if (dialog.isShowing && !isFinishing && !isDestroyed) renderAlertList()
            }
            activeAlertPriceRefresh = {
                if (dialog.isShowing && !isFinishing && !isDestroyed) updateCurrentPriceHeader()
            }
            activeAlertNotifRefresh = {
                if (dialog.isShowing && !isFinishing && !isDestroyed) refreshNotifBanner()
            }
            val bottomSheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            bottomSheet?.let {
                val behavior = com.google.android.material.bottomsheet.BottomSheetBehavior.from(it)
                behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
                behavior.skipCollapsed = true
                behavior.isDraggable = false
                it.translationY = 0f
                installSheetHeaderDrag(dialog, dragHandle, it)
                installSheetHeaderDrag(dialog, alertHeader, it)
                installSheetHeaderDrag(dialog, title, it)
                installSheetHeaderDrag(dialog, symbolSubtitle, it)
                androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(it) { v, insets ->
                    val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
                    v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, nav)
                    insets
                }
                androidx.core.view.ViewCompat.requestApplyInsets(it)
            }
        }
        activeAlertDialog = dialog
        dialog.show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            activeAlertNotifRefresh?.invoke()
            if (!granted) {
                Toast.makeText(this, "Notifications disabled — alerts will trigger silently and clear automatically.", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---------------- UI Setup ----------------

    private fun applySystemStatusBarFullscreen(fullscreen: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val lp = window.attributes
            val desiredMode = if (fullscreen) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            }
            if (lp.layoutInDisplayCutoutMode != desiredMode) {
                lp.layoutInDisplayCutoutMode = desiredMode
                window.attributes = lp
            }
        }
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (fullscreen) {
            controller.hide(WindowInsetsCompat.Type.statusBars())
        } else {
            controller.show(WindowInsetsCompat.Type.statusBars())
        }
    }

    private fun resolveHeaderFullHeight(): Int {
        val currentW = resources.displayMetrics.widthPixels
        if (headerMeasuredWidth != currentW) {
            headerMeasuredWidth = currentW
            headerMeasuredHeight = 0
        }
        if (headerMeasuredHeight > 0) return headerMeasuredHeight
        if (headerContent.height > 0) {
            headerMeasuredHeight = headerContent.height
            return headerMeasuredHeight
        }
        val widthSpec = View.MeasureSpec.makeMeasureSpec(
            currentW,
            View.MeasureSpec.EXACTLY
        )
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        headerContent.measure(widthSpec, heightSpec)
        headerMeasuredHeight = headerContent.measuredHeight.coerceAtLeast(dp(34))
        return headerMeasuredHeight
    }

    private fun setFullscreen(fullscreen: Boolean, animate: Boolean = true) {
        if (!::headerContainer.isInitialized || !::headerContent.isInitialized) return
        if (isFullscreen == fullscreen && headerAnimator == null) {
            applySystemStatusBarFullscreen(fullscreen)
            return
        }
        isFullscreen = fullscreen
        applySystemStatusBarFullscreen(fullscreen)
        headerAnimator?.cancel()
        headerAnimator = null

        val fullH = resolveHeaderFullHeight()
        if (!animate) {
            val lp = headerContainer.layoutParams
            if (fullscreen) {
                lp.height = 0
                headerContainer.layoutParams = lp
                headerContent.translationY = -fullH.toFloat()
                headerContainer.visibility = View.GONE
            } else {
                headerContainer.visibility = View.VISIBLE
                lp.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                headerContainer.layoutParams = lp
                headerContent.translationY = 0f
            }
            if (pageReady) js("window.refreshChartLayout && window.refreshChartLayout();")
            return
        }

        val startH = if (headerContainer.visibility == View.VISIBLE && headerContainer.height > 0) {
            headerContainer.height
        } else if (fullscreen) {
            fullH
        } else {
            0
        }
        val endH = if (fullscreen) 0 else fullH
        if (!fullscreen) {
            headerContainer.visibility = View.VISIBLE
            val lp = headerContainer.layoutParams
            lp.height = startH
            headerContainer.layoutParams = lp
            headerContent.translationY = (startH - fullH).toFloat()
        }

        headerAnimator = ValueAnimator.ofInt(startH, endH).apply {
            duration = 200L
            interpolator = DecelerateInterpolator(1.8f)
            addUpdateListener { anim ->
                val curH = anim.animatedValue as Int
                val lp = headerContainer.layoutParams
                lp.height = curH
                headerContainer.layoutParams = lp
                headerContent.translationY = (curH - fullH).toFloat()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (cancelled) return
                    headerAnimator = null
                    val lp = headerContainer.layoutParams
                    if (isFullscreen) {
                        lp.height = 0
                        headerContainer.layoutParams = lp
                        headerContent.translationY = -fullH.toFloat()
                        headerContainer.visibility = View.GONE
                    } else {
                        lp.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                        headerContainer.layoutParams = lp
                        headerContent.translationY = 0f
                    }
                    if (pageReady) js("window.refreshChartLayout && window.refreshChartLayout();")
                }
            })
            start()
        }
    }

    private fun updateDrawHiddenIndicator(hidden: Boolean) {
        drawingsHidden = hidden
        val btn = navButtons["draw"] ?: return
        if (isFinishing || isDestroyed) return
        val colorHex = if (hidden) "#D67A80" else UiTheme.TEXT_MUTED
        if (btn.childCount >= 2) {
            (btn.getChildAt(0) as? ImageView)?.setImageTintList(ColorStateList.valueOf(Color.parseColor(colorHex)))
            (btn.getChildAt(1) as? TextView)?.setTextColor(Color.parseColor(colorHex))
        }
        btn.contentDescription = if (hidden) {
            "Drawing tools — drawings hidden (double-tap to show)"
        } else {
            "Drawing tools (tap: menu, double-tap: hide/show, double-tap & hold: clear chart)"
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // --- Crash logger: write uncaught exceptions to a file readable from Termux ---
        Thread.setDefaultUncaughtExceptionHandler { _, throwable ->
            val writer = StringWriter()
            val printWriter = PrintWriter(writer)
            throwable.printStackTrace(printWriter)
            try {
                val docDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "DCC Lite Chart")
                docDir.mkdirs()
                val file = File(docDir, "dcc_crash_log.txt")
                file.writeText("CRASH: ${throwable.message}\n\n${writer.toString()}\n")
            } catch (_: Exception) {}
        }



        loadMarkets()

        // Sync current market/timeframe from ViewModel state
        currentMarketIdx = viewModel.currentMarketIdx.value
        currentTf = viewModel.currentTf.value

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(UiTheme.SURFACE))
            fitsSystemWindows = true
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiTheme.dp(this@MainActivity, 6), UiTheme.dp(this@MainActivity, 4), UiTheme.dp(this@MainActivity, 6), UiTheme.dp(this@MainActivity, 4))
            setBackgroundColor(Color.parseColor(UiTheme.SURFACE_ELEVATED))
        }

        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(UiTheme.dp(this@MainActivity, 6), UiTheme.dp(this@MainActivity, 6)).apply {
                rightMargin = UiTheme.dp(this@MainActivity, 5)
                leftMargin = UiTheme.dp(this@MainActivity, 1)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(UiTheme.STATUS_CONNECTING))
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

        val hBtn = UiTheme.dp(this@MainActivity, UiTheme.HEADER_BTN_SIZE)
        val pillMinH = UiTheme.dp(this@MainActivity, UiTheme.HEADER_HEIGHT)
        symbolNameTv = TextView(this).apply {
            UiTheme.styleTextView(this, 11.5f, UiTheme.TEXT_PRIMARY, true, Gravity.CENTER_VERTICAL or Gravity.START)
            includeFontPadding = false
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        symbolDayTv = TextView(this).apply {
            UiTheme.styleTextView(this, 9.5f, UiTheme.TEXT_MUTED, true, Gravity.CENTER_VERTICAL or Gravity.END)
            includeFontPadding = false
            fontFeatureSettings = "tnum"
            maxLines = 1
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = UiTheme.dp(this@MainActivity, 6)
            }
        }
        val symbolTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(symbolNameTv)
            addView(symbolDayTv)
        }
        symbolOhlcTv = TextView(this).apply {
            UiTheme.styleTextView(this, 9f, UiTheme.TEXT_PRIMARY, false, Gravity.CENTER_VERTICAL or Gravity.START)
            includeFontPadding = false
            fontFeatureSettings = "tnum"
            maxLines = 1
            androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                this, 7, 9, 1, android.util.TypedValue.COMPLEX_UNIT_DIP
            )
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                UiTheme.dp(this@MainActivity, 14)
            ).apply {
                topMargin = UiTheme.dp(this@MainActivity, 1)
            }
        }
        symbolBtn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiTheme.ripplePill(this@MainActivity, UiTheme.SURFACE_SUBTLE, UiTheme.RADIUS_MD, UiTheme.BORDER_BRIGHT)
            setPadding(UiTheme.dp(this@MainActivity, 8), UiTheme.dp(this@MainActivity, 3), UiTheme.dp(this@MainActivity, 8), UiTheme.dp(this@MainActivity, 3))
            minimumHeight = pillMinH
            minimumWidth = UiTheme.dp(this@MainActivity, 72)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            contentDescription = "Select market and watchlist"
            isFocusable = true
            isClickable = true
            addView(symbolTopRow)
            addView(symbolOhlcTv)
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                showSymbolBottomSheet()
            }
        }

        val reloadPad = UiTheme.dp(this@MainActivity, 6)
        reloadIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_reload)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(reloadPad, reloadPad, reloadPad, reloadPad)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        reloadBtn = FrameLayout(this).apply {
            background = UiTheme.ripplePill(this@MainActivity, UiTheme.SURFACE_SUBTLE, UiTheme.RADIUS_MD, UiTheme.BORDER_BRIGHT)
            isFocusable = true
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(hBtn, hBtn).apply {
                leftMargin = UiTheme.dp(this@MainActivity, 6)
                rightMargin = UiTheme.dp(this@MainActivity, 4)
            }
            contentDescription = "Reload chart data"
            addView(reloadIcon)
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                reloadIcon.animate().cancel()
                reloadIcon.rotation = reloadIcon.rotation % 360f
                reloadIcon.animate().rotation(360f).setDuration(420L).setInterpolator(DecelerateInterpolator()).start()
                if (pageReady) {
                    reloadFeed(true)
                }
            }
        }

        alertBadgeTv = TextView(this).apply {
            textSize = 8f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(UiTheme.ACCENT_DARK))
            background = UiTheme.pill(this@MainActivity, UiTheme.ACCENT, UiTheme.RADIUS_PILL)
            gravity = Gravity.CENTER
            minWidth = UiTheme.dp(this@MainActivity, 13)
            setPadding(UiTheme.dp(this@MainActivity, 3), 0, UiTheme.dp(this@MainActivity, 3), 0)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                UiTheme.dp(this@MainActivity, 13),
                Gravity.TOP or Gravity.END
            )
        }

        val settingsBtn = UiTheme.styledIconButton(this, R.drawable.ic_settings).apply {
            layoutParams = LinearLayout.LayoutParams(hBtn, hBtn)
            contentDescription = "Chart settings"
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                js("window.toggleSettingsPanel();")
            }
        }

        topBar.addView(statusDot)
        topBar.addView(symbolBtn)
        topBar.addView(reloadBtn)
        topBar.addView(settingsBtn)

        val topDivider = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, UiTheme.dp(this@MainActivity, 1))
            setBackgroundColor(Color.parseColor(UiTheme.BORDER))
        }

        val intentSym = intent?.getStringExtra("open_symbol")
        intent?.removeExtra("open_symbol")
        val lastSym = intentSym ?: (prefs().getString("last_symbol", "") ?: "")
        val lastTf = prefs().getString("last_tf", "M5") ?: "M5"
        var symPos = markets.indexOfFirst { it.symbol == lastSym }
        if (symPos < 0) symPos = 0
        currentMarketIdx = symPos
        setSymbolButtonTitle(markets[symPos].name)
        val initialQuote = oanda.getCachedWatchlistQuote(isLiveAccount(), markets[symPos].symbol)
        latestKnownPrice = initialQuote?.price ?: 0.0
        latestTickAtMs = initialQuote?.updatedAtMs ?: 0L

        currentTf = if (timeframes.contains(lastTf)) lastTf else "M5"
        viewModel.selectTimeframe(currentTf)

        val isDebuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        WebView.setWebContentsDebuggingEnabled(isDebuggable)

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (backDispatchInFlight) return
                if (pageReady && ::webView.isInitialized) {
                    backDispatchInFlight = true
                    var timeoutRef: Runnable? = null
                    val timeout = Runnable {
                        if (backTimeoutRunnable === timeoutRef) backTimeoutRunnable = null
                        if (backDispatchInFlight) {
                            backDispatchInFlight = false
                            if (!isFinishing && !isDestroyed) {
                                if (isFullscreen) {
                                    setFullscreen(false)
                                } else {
                                    isEnabled = false
                                    onBackPressedDispatcher.onBackPressed()
                                    isEnabled = true
                                }
                            }
                        }
                    }
                    timeoutRef = timeout
                    backTimeoutRunnable = timeout
                    mainHandler.postDelayed(timeout, 600L)
                    webView.evaluateJavascript("window.closeTopOverlay ? window.closeTopOverlay() : 'none'") { result ->
                        mainHandler.removeCallbacks(timeout)
                        if (backTimeoutRunnable === timeout) backTimeoutRunnable = null
                        if (!backDispatchInFlight) return@evaluateJavascript
                        backDispatchInFlight = false
                        if (isFinishing || isDestroyed) return@evaluateJavascript
                        val cleaned = result?.trim()?.trim('"') ?: "none"
                        if (cleaned != "closed") {
                            if (isFullscreen) {
                                setFullscreen(false)
                            } else {
                                isEnabled = false
                                onBackPressedDispatcher.onBackPressed()
                                isEnabled = true
                            }
                        }
                    }
                } else {
                    if (isFullscreen) {
                        setFullscreen(false)
                    } else {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#121417"))
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.setSupportZoom(false)
            settings.builtInZoomControls = false
            settings.textZoom = 100
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                    if (isDebuggable || msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                        val line = "${msg.message()} -- Line ${msg.lineNumber()}"
                        when (msg.messageLevel()) {
                            ConsoleMessage.MessageLevel.ERROR -> Log.e("LiteChartJS", line)
                            ConsoleMessage.MessageLevel.WARNING -> Log.w("LiteChartJS", line)
                            else -> Log.d("LiteChartJS", line)
                        }
                    }
                    if (isDebuggable && msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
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
                fun toggleFullscreen() {
                    runOnUiThread { setFullscreen(!isFullscreen) }
                }

                @JavascriptInterface
                fun setKeepScreenAwake(enabled: Boolean) {
                    runOnUiThread {
                        if (enabled) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }

                @JavascriptInterface
                fun showApiSettings() {
                    runOnUiThread { showApiDialog() }
                }

                @JavascriptInterface
                fun setDrawingsHiddenState(hidden: Boolean) {
                    runOnUiThread { updateDrawHiddenIndicator(hidden) }
                }

                @JavascriptInterface
                fun onChartHudUpdate(
                    o: String,
                    h: String,
                    l: String,
                    c: String,
                    dayText: String,
                    dayDir: Int
                ) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            updateSymbolButtonHud(o, h, l, c, dayText, dayDir)
                        }
                    }
                }

                @JavascriptInterface
                fun openAlertDialogWithPrice(price: String) {
                    val safe = price.trim()
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) showAlertDialog(safe.ifEmpty { null })
                    }
                }

                @JavascriptInterface
                fun getWatchlistAndAlertsJson(): String {
                    val obj = JSONObject()
                    val marketsList = viewModel.marketRepoLoadMarkets()
                    val mArr = JSONArray()
                    for (m in marketsList) {
                        mArr.put(JSONObject().apply {
                            put("s", m.symbol)
                            put("n", m.name)
                        })
                    }
                    obj.put("markets", mArr)
                    obj.put("priceAlerts", AlertStore.load(this@MainActivity))
                    return obj.toString()
                }

                @JavascriptInterface
                fun restoreWatchlistAndAlertsJson(json: String) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        try {
                            val obj = JSONObject(json)
                            val mArr = obj.optJSONArray("markets")
                            if (mArr != null && mArr.length() > 0) {
                                val nextMarkets = mutableListOf<MarketRepository.Market>()
                                val seen = mutableSetOf<String>()
                                for (i in 0 until mArr.length().coerceAtMost(100)) {
                                    val item = mArr.optJSONObject(i) ?: continue
                                    val sym = item.optString("s", "").trim().uppercase(java.util.Locale.US)
                                    val nm = item.optString("n", "").trim().ifEmpty { sym }
                                    if (sym.isNotEmpty() && validateSymbol(sym) == null && seen.add(sym)) nextMarkets.add(MarketRepository.Market(sym, nm))
                                }
                                if (nextMarkets.isNotEmpty()) {
                                    val activeSym = markets.getOrNull(currentMarketIdx)?.symbol
                                    markets.clear()
                                    markets.addAll(nextMarkets)
                                    val matchedIdx = markets.indexOfFirst { it.symbol == activeSym }
                                    saveMarkets()
                                    if (matchedIdx >= 0) {
                                        currentMarketIdx = matchedIdx
                                        setSymbolButtonTitle(markets[currentMarketIdx].name)
                                    } else {
                                        currentMarketIdx = 0
                                        latestKnownPrice = 0.0
                                        latestSpread = -1.0
                                        latestTickAtMs = 0L
                                        selectMarket(0)
                                    }
                                }
                            }
                            val aArr = obj.optJSONArray("priceAlerts")
                            if (aArr != null) {
                                val cleaned = JSONArray()
                                val seenAlertIds = mutableSetOf<Long>()
                                for (i in 0 until aArr.length().coerceAtMost(200)) {
                                    val item = aArr.optJSONObject(i) ?: continue
                                    val sym = item.optString("symbol", "").trim().uppercase(java.util.Locale.US)
                                    val target = item.optDouble("target", Double.NaN)
                                    val dir = item.optString("dir", "")
                                    if (sym.isEmpty() || validateSymbol(sym) != null || !target.isFinite() || target <= 0.0 || (dir != "ABOVE" && dir != "BELOW")) continue
                                    val mode = item.optString("triggerMode", "MID").uppercase(java.util.Locale.US).takeIf { it == "BID" || it == "ASK" } ?: "MID"
                                    val safeId = NetworkUtils.sanitizeAlertId(
                                        item.optLong("id", -1L),
                                        System.currentTimeMillis() + i,
                                        seenAlertIds
                                    )
                                    cleaned.put(JSONObject().apply {
                                        put("id", safeId)
                                        put("symbol", sym)
                                        put("target", target)
                                        put("dir", dir)
                                        put("triggerMode", mode)
                                        put("repeat", item.optBoolean("repeat", false))
                                        put("armed", item.optBoolean("armed", true))
                                    })
                                }
                                AlertStore.save(this@MainActivity, cleaned)
                                updateAlertBadge()
                                syncAlertsToChart()
                                ensureAlertServiceRunning()
                            }
                        } catch (_: Exception) {}
                    }
                }

                @JavascriptInterface
                fun exportChartBackup(json: String) {
                    runOnUiThread {
                        pendingBackupJson = json
                        val prevJob = backupExportJob
                        backupExportJob = lifecycleScope.launch(Dispatchers.IO) {
                            try { prevJob?.join() } catch (_: Exception) {}
                            try {
                                val target = pendingBackupFile()
                                val tmp = java.io.File(cacheDir, "pending_backup_export.json.tmp")
                                tmp.writeText(json, Charsets.UTF_8)
                                if (!tmp.renameTo(target)) {
                                    target.writeText(json, Charsets.UTF_8)
                                    tmp.delete()
                                }
                            } catch (_: Exception) {}
                        }
                        try {
                            exportBackupLauncher.launch("DCC-Lite-Chart-Backup.json")
                        } catch (_: ActivityNotFoundException) {
                            pendingBackupJson = null
                            lifecycleScope.launch(Dispatchers.IO) {
                                try { pendingBackupFile().delete() } catch (_: Exception) {}
                            }
                            Toast.makeText(this@MainActivity, "No file picker available to save backup", Toast.LENGTH_LONG).show()
                        }
                    }
                }

                @JavascriptInterface
                fun importChartBackup() {
                    runOnUiThread {
                        try {
                            importBackupLauncher.launch(arrayOf("application/json", "text/plain"))
                        } catch (_: ActivityNotFoundException) {
                            Toast.makeText(this@MainActivity, "No file picker available to open backup", Toast.LENGTH_LONG).show()
                        }
                    }
                }

                @JavascriptInterface
                fun setHistoryLength(count: Int) {
                    val safeCount = count.coerceIn(1, 100000)
                    runOnUiThread {
                        if (safeCount == currentHistoryCount) return@runOnUiThread
                        currentHistoryCount = safeCount
                        reloadFeed(true, safeCount)
                    }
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
                        val clip = clipboard.primaryClip
                        val pasted = if (clip != null && clip.itemCount > 0) {
                            clip.getItemAt(0)?.coerceToText(this@MainActivity)?.toString()?.trim() ?: ""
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
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val url = request?.url?.toString() ?: return true
                    return !url.startsWith("file:///android_asset/")
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (isFinishing || isDestroyed) return
                    webView.evaluateJavascript("window.getHistoryLength ? window.getHistoryLength() : 10000") { value ->
                        if (isFinishing || isDestroyed) return@evaluateJavascript
                        pageReady = true
                        val count = value?.trim('\"')?.toIntOrNull()?.coerceIn(1, 100000) ?: 10000
                        currentHistoryCount = count
                        reloadFeed(false, count)
                        syncAlertsToChart()
                        val queuedImport = pendingImportBackupJson
                        if (queuedImport != null) {
                            pendingImportBackupJson = null
                            webView.evaluateJavascript("window.importChartBackup ? window.importChartBackup(" + JSONObject.quote(queuedImport) + ") : false") { result ->
                                if (isFinishing || isDestroyed) return@evaluateJavascript
                                val ok = result?.trim() == "true"
                                Toast.makeText(
                                    this@MainActivity,
                                    if (ok) "Chart backup restored" else "Backup restore failed. Check Settings status.",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: android.webkit.WebResourceError?
                ) {
                    if (request?.isForMainFrame == true && !isFinishing && !isDestroyed) {
                        pageReady = false
                        Toast.makeText(
                            this@MainActivity,
                            "Chart failed to load: ${error?.description ?: "unknown error"}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: android.webkit.RenderProcessGoneDetail?
                ): Boolean {
                    pageReady = false
                    loadedKey = ""
                    streamGen.incrementAndGet()
                    streamJob?.cancel()
                    streamJob = null
                    streamKey = ""
                    dataJob?.cancel()
                    mtfJob?.cancel()
                    vpJob?.cancel()
                    prefetchJob?.cancel()
                    watchlistQuoteJob?.cancel()
                    try {
                        (view?.parent as? android.view.ViewGroup)?.removeView(view)
                        view?.destroy()
                    } catch (_: Exception) {}
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this@MainActivity, "Chart renderer restarted — reopening…", Toast.LENGTH_SHORT).show()
                        recreate()
                    }
                    return true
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
        syncBarContainer.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            val newW = right - left
            val oldW = oldRight - oldLeft
            if (newW > 0 && newW != oldW && newW != syncBarLastWidth) {
                val wasRunning = syncBarAnimator?.isRunning == true
                syncBarAnimator?.cancel()
                syncBarAnimator = null
                syncBarLastWidth = 0
                if (wasRunning) syncBarContainer.post { setSyncingIndicator(true) }
            }
        }

        headerContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
            addView(topBar)
            addView(topDivider)
        }
        headerContent.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (v.height > 0 && headerAnimator == null && !isFullscreen) {
                headerMeasuredHeight = v.height
            }
        }
        headerContainer = FrameLayout(this).apply {
            clipChildren = true
            clipToPadding = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(headerContent)
        }

        root.addView(headerContainer)
        root.addView(syncBarContainer)
        root.addView(webView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        
        // ── Bottom Navigation Bar ──
        val bottomDivider = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, UiTheme.dp(this@MainActivity, 1))
            setBackgroundColor(Color.parseColor(UiTheme.BORDER))
        }
        root.addView(bottomDivider)

        // root has fitsSystemWindows = true, so avoid adding a hardcoded 28dp inset gap below the bar.
        bottomNav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor(UiTheme.SURFACE_ELEVATED))
            setPadding(UiTheme.dp(this@MainActivity, 6), UiTheme.dp(this@MainActivity, 4), UiTheme.dp(this@MainActivity, 6), UiTheme.dp(this@MainActivity, 4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            elevation = UiTheme.dp(this@MainActivity, 6).toFloat()
        }
        
        val navItems = listOf(
            Triple("timeframe", 0, "Timeframe"),
            Triple("draw", R.drawable.ic_draw, "Drawing"),
            Triple("alert", R.drawable.ic_bell, "Alerts"),
            Triple("ai", R.drawable.ic_ai_news, "AI News")
        )

        bottomTfBadgeTv = TextView(this).apply {
            text = currentTf
            UiTheme.styleTextView(this, 10.5f, UiTheme.ACCENT, true, Gravity.CENTER)
            background = UiTheme.pill(this@MainActivity, "#1A2332", UiTheme.RADIUS_SM, UiTheme.BORDER_BRIGHT)
            minWidth = UiTheme.dp(this@MainActivity, 36)
            setPadding(UiTheme.dp(this@MainActivity, 6), 0, UiTheme.dp(this@MainActivity, 6), 0)
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                UiTheme.dp(this@MainActivity, 21)
            )
        }

        for ((key, iconRes, label) in navItems) {
            val btn = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setMinimumHeight(UiTheme.dp(this@MainActivity, UiTheme.TOUCH_TARGET_MIN))
                setMinimumWidth(UiTheme.dp(this@MainActivity, UiTheme.TOUCH_TARGET_MIN))
                layoutParams = LinearLayout.LayoutParams(0, UiTheme.dp(this@MainActivity, UiTheme.BOTTOM_NAV_HEIGHT), 1f).apply {
                    leftMargin = UiTheme.dp(this@MainActivity, 2)
                    rightMargin = UiTheme.dp(this@MainActivity, 2)
                }
                setPadding(UiTheme.dp(this@MainActivity, 4), UiTheme.dp(this@MainActivity, 5), UiTheme.dp(this@MainActivity, 4), UiTheme.dp(this@MainActivity, 5))
            }

            val topSlot: View = when (key) {
                "timeframe" -> bottomTfBadgeTv
                "alert" -> FrameLayout(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        UiTheme.dp(this@MainActivity, 28),
                        UiTheme.dp(this@MainActivity, 21)
                    )
                    val bell = ImageView(this@MainActivity).apply {
                        setImageResource(iconRes)
                        scaleType = ImageView.ScaleType.CENTER_INSIDE
                        layoutParams = FrameLayout.LayoutParams(
                            UiTheme.dp(this@MainActivity, UiTheme.BOTTOM_NAV_ICON_SIZE),
                            UiTheme.dp(this@MainActivity, UiTheme.BOTTOM_NAV_ICON_SIZE),
                            Gravity.CENTER
                        )
                        setImageTintList(ColorStateList.valueOf(Color.parseColor(UiTheme.TEXT_MUTED)))
                    }
                    addView(bell)
                    addView(alertBadgeTv)
                }
                else -> ImageView(this).apply {
                    setImageResource(iconRes)
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    layoutParams = LinearLayout.LayoutParams(
                        UiTheme.dp(this@MainActivity, UiTheme.BOTTOM_NAV_ICON_SIZE),
                        UiTheme.dp(this@MainActivity, UiTheme.BOTTOM_NAV_ICON_SIZE)
                    )
                    setImageTintList(ColorStateList.valueOf(Color.parseColor(UiTheme.TEXT_MUTED)))
                }
            }

            val labelTv = TextView(this).apply {
                text = label
                UiTheme.styleTextView(this, UiTheme.SIZE_CAPTION, UiTheme.TEXT_MUTED, false, Gravity.CENTER)
                setPadding(0, UiTheme.dp(this@MainActivity, 3), 0, 0)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            btn.addView(topSlot)
            btn.addView(labelTv)
            btn.isClickable = true
            btn.isFocusable = true
            btn.background = UiTheme.ripplePill(this@MainActivity, "#00000000", UiTheme.RADIUS_MD)

            if (key == "draw") {
                btn.contentDescription = "Drawing tools (tap: menu, double-tap: hide/show, double-tap & hold: clear chart)"
                btn.setOnTouchListener { v, ev ->
                    val touchSlop = UiTheme.dp(this@MainActivity, 10).toFloat()
                    val inBounds = ev.x >= -touchSlop && ev.x <= v.width + touchSlop &&
                        ev.y >= -touchSlop && ev.y <= v.height + touchSlop
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            v.isPressed = true
                            v.background?.setHotspot(ev.x, ev.y)
                            v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(120L).start()
                            drawGestureConsumed = false
                            val nowMs = System.currentTimeMillis()
                            val isSecondTap = (nowMs - lastDrawTapUpMs) in 1L..300L
                            drawDoubleTapCandidate = isSecondTap
                            drawSingleTapRunnable?.let { mainHandler.removeCallbacks(it) }
                            drawSingleTapRunnable = null
                            if (isSecondTap) {
                                lastDrawTapUpMs = 0L
                                val holdRunnable = Runnable {
                                    drawDoubleHoldRunnable = null
                                    if (!isFinishing && !isDestroyed && drawDoubleTapCandidate) {
                                        drawGestureConsumed = true
                                        drawDoubleTapCandidate = false
                                        v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                        js("window.openClearCurrentChartConfirm && window.openClearCurrentChartConfirm();")
                                    }
                                }
                                drawDoubleHoldRunnable = holdRunnable
                                mainHandler.postDelayed(holdRunnable, 400L)
                            }
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (!inBounds) {
                                v.isPressed = false
                                drawDoubleHoldRunnable?.let { mainHandler.removeCallbacks(it) }
                                drawDoubleHoldRunnable = null
                                drawDoubleTapCandidate = false
                                lastDrawTapUpMs = 0L
                            }
                        }
                        MotionEvent.ACTION_UP -> {
                            v.isPressed = false
                            v.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                            drawDoubleHoldRunnable?.let { mainHandler.removeCallbacks(it) }
                            drawDoubleHoldRunnable = null
                            val wasDouble = drawDoubleTapCandidate
                            val wasConsumed = drawGestureConsumed
                            drawDoubleTapCandidate = false
                            if (!inBounds || wasConsumed) {
                                if (!inBounds) lastDrawTapUpMs = 0L
                                return@setOnTouchListener true
                            }
                            if (wasDouble) {
                                lastDrawTapUpMs = 0L
                                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                if (pageReady) {
                                    webView.evaluateJavascript("window.toggleDrawingsHidden ? window.toggleDrawingsHidden() : false") { result ->
                                        if (isFinishing || isDestroyed) return@evaluateJavascript
                                        val hidden = result?.trim() == "true"
                                        updateDrawHiddenIndicator(hidden)
                                        Toast.makeText(this@MainActivity, if (hidden) "Drawings hidden" else "Drawings visible", Toast.LENGTH_SHORT).show()
                                    }
                                }
                                return@setOnTouchListener true
                            }
                            lastDrawTapUpMs = System.currentTimeMillis()
                            val tapRunnable = Runnable {
                                drawSingleTapRunnable = null
                                lastDrawTapUpMs = 0L
                                if (!isFinishing && !isDestroyed) {
                                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                    onBottomNavItemSelected("draw")
                                }
                            }
                            drawSingleTapRunnable = tapRunnable
                            mainHandler.postDelayed(tapRunnable, 260L)
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            v.isPressed = false
                            v.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                            drawDoubleHoldRunnable?.let { mainHandler.removeCallbacks(it) }
                            drawDoubleHoldRunnable = null
                            drawDoubleTapCandidate = false
                            lastDrawTapUpMs = 0L
                        }
                    }
                    true
                }
            } else {
                btn.addPressFeedback()
                btn.setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    onBottomNavItemSelected(key)
                }
            }
            bottomNav.addView(btn)
            navButtons[key] = btn
        }
        updateAlertBadge()
        navButtons["timeframe"]?.contentDescription = "Timeframe $currentTf — tap to switch"
        root.addView(bottomNav)
        
        setContentView(root)

        webView.loadUrl("file:///android_asset/chart.html")

        ContextCompat.registerReceiver(
            this,
            alertReceiver,
            IntentFilter(PriceAlertService.ACTION_REFRESH),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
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
        if (!pageReady || markets.isEmpty() || loadedKey.isEmpty()) return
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
        vpSyncPending = true
        vpJob = lifecycleScope.launch {
            var completedOk = false
            try {
                val res = oanda.fetchVpOnly(token, isLive, instrument, tf, vpSourceTf, safeVpLookback)
                if (!isActive || loadedKey != activeKey) return@launch
                res.onSuccess { patch ->
                    completedOk = true
                    webView.evaluateJavascript(
                        "window.patchVpSource && window.patchVpSource(${patch.json}, ${JSONObject.quote(patch.vpAutoTf)});",
                        null
                    )
                }
            } finally {
                if (completedOk && loadedKey == activeKey) vpSyncPending = false
            }
        }
    }

    private fun reloadFeed(force: Boolean, historyCount: Int = currentHistoryCount) {
        if (!pageReady || markets.isEmpty()) return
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
            mtfSyncPending = false
            vpSyncPending = false
            streamJob?.cancel()
            streamKey = ""
            loadedKey = ""
            streamGen.incrementAndGet()
            setSyncingIndicator(false)
            runOnUiThread {
                updateConnectionUi("offline", "#D39B58", "OANDA API token required")
            }
            val missingKey = "$instrument|$tf|$isLive"
            dataJob = lifecycleScope.launch {
                val warm = oanda.loadWarmBundle(isLive, instrument, tf, safeHistoryCount, vpSourceTf, safeVpLookback)
                if (!isActive) return@launch
                if (warm != null) {
                    if (latestTickAtMs == 0L && warm.lastClose.isFinite() && warm.lastClose > 0.0) {
                        latestKnownPrice = warm.lastClose
                    }
                    lastConnectionState = "offline"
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

        if (force) {
            lastStreamAuthWarnKey = ""
            oanda.invalidateSeries(isLive, instrument, tf)
            if (vpSourceTf != tf) oanda.invalidateSeries(isLive, instrument, vpSourceTf)
        }

        val key = "$instrument|$tf|$isLive|${tokenKey(token)}|$safeHistoryCount"
        val recentlySynced = (System.currentTimeMillis() - lastFeedSyncAtMs) < 10_000L
        if (!force && key == loadedKey && recentlySynced && !mtfSyncPending && !vpSyncPending) return
        loadedKey = key
        lastPromptedMarketKey = ""

        val sourceTag = if (isCrypto) "BINANCE" else "OANDA"
        val label = "${market.name} \u00B7 $tf"

        dataJob?.cancel()
        mtfJob?.cancel()
        vpJob?.cancel()
        prefetchJob?.cancel()
        mtfSyncPending = false
        vpSyncPending = false

        dataJob = lifecycleScope.launch {
            var hasWarmBundle = false

            // Step 1: Zero-network warm-start from RAM LRU or persisted disk cache.
            val warm = oanda.loadWarmBundle(isLive, instrument, tf, safeHistoryCount, vpSourceTf, safeVpLookback)
            if (warm != null && isActive && loadedKey == key) {
                hasWarmBundle = true
                val warmFresh = (System.currentTimeMillis() - latestTickAtMs) < 60_000L
                if (!warmFresh && warm.lastClose.isFinite() && warm.lastClose > 0.0) {
                    latestKnownPrice = warm.lastClose
                }
                setSyncingIndicator(true)
                val warmCall = "window.loadDccBundle(${warm.json}, ${JSONObject.quote(market.symbol)}, ${JSONObject.quote(tf)}, ${JSONObject.quote(sourceTag)}, true, true, ${JSONObject.quote(market.name)});"
                webView.evaluateJavascript(warmCall, null)
                syncAlertsToChart()
            } else if (isActive && loadedKey == key) {
                setSyncingIndicator(false)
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
                val liveTickFresh = (System.currentTimeMillis() - latestTickAtMs) < 60_000L
                if (!liveTickFresh && primary.lastClose.isFinite() && primary.lastClose > 0.0) {
                    latestKnownPrice = primary.lastClose
                }
                lastFeedSyncAtMs = System.currentTimeMillis()
                if (!hasWarmBundle || primary.changed) {
                    val prefix = if (!hasWarmBundle) {
                        "window.prepareChartLoading && window.prepareChartLoading('Computing candles, VWAPs and Volume Profile…');"
                    } else ""
                    val call = "$prefix window.loadDccBundle(${primary.json}, ${JSONObject.quote(market.symbol)}, ${JSONObject.quote(tf)}, ${JSONObject.quote(sourceTag)}, true, false, ${JSONObject.quote(market.name)});"
                    webView.evaluateJavascript(call, null)
                    syncAlertsToChart()
                } else {
                    // Always dismiss any leftover loading overlay and sync VP requirement on unchanged warm hits.
                    webView.evaluateJavascript(
                        "window.completeChartLoading && window.completeChartLoading(); window.syncVolumeProfileSourceRequirement && window.syncVolumeProfileSourceRequirement();",
                        null
                    )
                }

                // Step 3 (Stage B): Refresh secondary MTF series in the background without blocking candles.
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    mtfSyncPending = true
                    setSyncingIndicator(false)
                    return@launch
                }
                mtfSyncPending = true
                mtfJob = lifecycleScope.launch {
                    var mtfDone = false
                    try {
                        val mtfRes = oanda.fetchMtfStage(
                            token, isLive, instrument, tf,
                            forceRefresh = force,
                            includeUnchanged = !primary.hasAllMtf
                        )
                        if (!isActive || loadedKey != key) return@launch
                        mtfRes.onSuccess { patch ->
                            mtfDone = true
                            if (patch.updatedCount > 0) {
                                webView.evaluateJavascript(
                                    "window.patchMtfBundle && window.patchMtfBundle(${patch.json});",
                                    null
                                )
                            }
                        }
                    } finally {
                        if (loadedKey == key) {
                            if (mtfDone) mtfSyncPending = false
                            setSyncingIndicator(false)
                            if (isActive && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                                scheduleIdlePrefetch(key, instrument, tf, token, isLive, safeHistoryCount, vpSourceTf, safeVpLookback)
                            }
                        }
                    }
                }
            }.onFailure { err ->
                setSyncingIndicator(false)
                if (!hasWarmBundle) {
                    if (loadedKey == key) loadedKey = ""
                    streamJob?.cancel()
                    streamJob = null
                    streamKey = ""
                    streamGen.incrementAndGet()
                    runOnUiThread {
                        updateConnectionUi("offline", "#D65B5B", "Market data offline")
                    }
                    webView.evaluateJavascript("window.feedError && window.feedError(${JSONObject.quote(err.message ?: "Unable to load market data")});", null)
                    Toast.makeText(this@MainActivity, "Chart data could not be loaded. Check connection or API settings.", Toast.LENGTH_LONG).show()
                } else {
                    runOnUiThread {
                        updateConnectionUi("offline", "#D39B58", "Market data offline (showing cached data)")
                    }
                }
            }
        }

        ensureStream(instrument, token, isLive)
    }

    private fun ensureStream(instrument: String, token: String, isLive: Boolean) {
        if (!oanda.isCryptoSymbol(instrument) && token.isBlank()) {
            streamJob?.cancel()
            streamKey = ""
            streamGen.incrementAndGet()
            runOnUiThread {
                updateConnectionUi("offline", "#D39B58", "OANDA API token required")
            }
            return
        }
        if (!oanda.isCryptoSymbol(instrument) && token.isNotBlank() && lastStreamAuthWarnKey == "$token|$isLive") {
            streamJob?.cancel()
            streamKey = ""
            streamGen.incrementAndGet()
            runOnUiThread {
                updateConnectionUi("offline", "#D65B5B", "OANDA API token rejected")
            }
            return
        }
        val key = "$instrument|$isLive|${tokenKey(token)}"
        val running = streamJob?.isActive == true
        if (running && key == streamKey) return
        streamKey = key
        val gen = streamGen.incrementAndGet()
        streamJob?.cancel()
        streamJob = lifecycleScope.launch {
            val tickLock = Any()
            var lastFlush = 0L
            var tkHi = 0.0
            var tkLo = 0.0
            var tkVolume = 0.0
            var tkHas = false
            var tkLastPrice = 0.0
            var tkLastEpoch = 0L
            var tkLastSpread = 0.0
            var flushJob: Job? = null

            fun dispatchPending() {
                val p: Double
                val ep: Long
                val hi: Double
                val lo: Double
                val vol: Double
                val sp: Double
                synchronized(tickLock) {
                    if (!tkHas) return
                    p = tkLastPrice
                    ep = tkLastEpoch
                    hi = tkHi
                    lo = tkLo
                    vol = tkVolume
                    sp = tkLastSpread
                    tkHas = false
                    tkVolume = 0.0
                    lastFlush = System.currentTimeMillis()
                }
                if (gen == streamGen.get()) {
                    runOnUiThread {
                        if (gen == streamGen.get() && !isFinishing && !isDestroyed && pageReady) {
                            webView.evaluateJavascript(
                                "if (typeof window.onLiveTick === 'function') { window.onLiveTick($p, $ep, $hi, $lo, $vol, $sp); } else { console.error('DCC live-tick handler unavailable'); }",
                                null
                            )
                        }
                    }
                }
            }

            try {
                val authRejected = java.util.concurrent.atomic.AtomicBoolean(false)
                while (isActive && !authRejected.get()) {
                    val retryDelayMs = oanda.streamPrices(
                        token = token,
                        isLive = isLive,
                        instrument = instrument,
                        onStatus = { connected ->
                            if (gen == streamGen.get() && !authRejected.get()) {
                                runOnUiThread {
                                    if (gen == streamGen.get() && !authRejected.get()) {
                                        val st = if (connected) "live" else "connecting"
                                        val col = if (connected) "#4F9B75" else "#D39B58"
                                        val desc = if (connected) "Market data live" else "Market data connecting or retrying"
                                        updateConnectionUi(st, col, desc)
                                    }
                                }
                            }
                        },
                        onAuthError = { code ->
                            authRejected.set(true)
                            val warnKey = "$token|$isLive"
                            if (gen == streamGen.get()) {
                                runOnUiThread {
                                    if (gen == streamGen.get() && !isFinishing && !isDestroyed) {
                                        updateConnectionUi("offline", "#D65B5B", "OANDA API token rejected (HTTP $code)")
                                        if (lastStreamAuthWarnKey != warnKey) {
                                            lastStreamAuthWarnKey = warnKey
                                            Toast.makeText(
                                                this@MainActivity,
                                                "OANDA API token rejected (HTTP $code). Open API Settings to update it.",
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                    }
                                }
                            }
                        },
                        onTick = { price, epochSec, volumeDelta, spread ->
                            if (gen == streamGen.get() && price.isFinite() && price > 0.0) {
                                latestKnownPrice = price
                                if (spread.isFinite() && spread >= 0.0) latestSpread = spread
                                val tickNowMs = System.currentTimeMillis()
                                latestTickAtMs = tickNowMs
                                if (activeAlertPriceRefresh != null && (tickNowMs - lastAlertPriceUiPushMs) >= 500L) {
                                    lastAlertPriceUiPushMs = tickNowMs
                                    runOnUiThread { activeAlertPriceRefresh?.invoke() }
                                }
                                val safeVol = if (volumeDelta.isFinite() && volumeDelta >= 0.0) volumeDelta else 0.0
                                val safeSpread = if (spread.isFinite() && spread >= 0.0) spread else -1.0
                                var shouldFlushNow = false
                                synchronized(tickLock) {
                                    tkLastPrice = price
                                    tkLastEpoch = epochSec
                                    tkLastSpread = safeSpread
                                    tkVolume += safeVol
                                    if (!tkHas) {
                                        tkHi = price
                                        tkLo = price
                                        tkHas = true
                                    } else {
                                        if (price > tkHi) tkHi = price
                                        if (price < tkLo) tkLo = price
                                    }
                                    val now = System.currentTimeMillis()
                                    if ((now - lastFlush) >= 120L) {
                                        shouldFlushNow = true
                                    } else if (flushJob?.isActive != true) {
                                        flushJob = launch {
                                            delay(125L)
                                            if (gen == streamGen.get()) dispatchPending()
                                        }
                                    }
                                }
                                if (shouldFlushNow) {
                                    dispatchPending()
                                }
                            }
                        }
                    )
                    if (authRejected.get()) break
                    delay(retryDelayMs.coerceAtLeast(2_000L))
                }
            } finally {
                synchronized(tickLock) {
                    flushJob?.cancel()
                    flushJob = null
                }
            }
        }
    }

    // ---------------- API Dialog ----------------

    private fun showApiDialog(prefillToken: String? = null, reasonMessage: String? = null) {
        if (isFinishing || isDestroyed || apiDialogShowing) return
        val p = prefs()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiTheme.dp(this@MainActivity, 20), UiTheme.dp(this@MainActivity, 16), UiTheme.dp(this@MainActivity, 20), UiTheme.dp(this@MainActivity, 8))
        }
        if (!reasonMessage.isNullOrBlank()) {
            val msgView = TextView(this).apply {
                text = reasonMessage
                textSize = 12.5f
                setTextColor(Color.parseColor(UiTheme.TEXT_PRIMARY))
                setPadding(0, 0, 0, UiTheme.dp(this@MainActivity, 10))
            }
            layout.addView(msgView)
        }
        val tokenInput = EditText(this).apply {
            hint = "OANDA API Token (optional for Crypto)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            // Intentionally keep token visible in plain text so the user can inspect/copy it.
            setText(prefillToken ?: getToken())
            setTextColor(Color.parseColor(UiTheme.TEXT_PRIMARY))
            setHintTextColor(Color.parseColor(UiTheme.TEXT_MUTED))
            textSize = 12f
            background = UiTheme.pill(this@MainActivity, "#222631", 8, "#3B4252")
            setPadding(UiTheme.dp(this@MainActivity, 12), UiTheme.dp(this@MainActivity, 10), UiTheme.dp(this@MainActivity, 12), UiTheme.dp(this@MainActivity, 10))
        }
        val liveCheck = CheckBox(this).apply {
            text = "Live Account (unchecked = Practice)"
            isChecked = p.getBoolean("is_live", false)
            setTextColor(Color.parseColor(UiTheme.TEXT_PRIMARY))
            textSize = 12f
        }
        layout.addView(tokenInput)
        layout.addView(liveCheck)

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (reasonMessage != null) "OANDA API Token Required" else "Oanda Account and API Key")
            .setView(layout)
            .setPositiveButton("Save & Connect") { _, _ ->
                val newToken = tokenInput.text.toString().trim()
                val oldToken = getToken()
                val oldLive = isLiveAccount()
                val saved = OandaTokenStore.saveToken(this@MainActivity, newToken)
                if (!saved && newToken.isNotBlank()) {
                    Toast.makeText(this@MainActivity, "Android Keystore error: could not encrypt OANDA token safely.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                p.edit()
                    .putBoolean("is_live", liveCheck.isChecked)
                    .apply()
                if (newToken != oldToken || liveCheck.isChecked != oldLive) {
                    tokenEpoch++
                    oanda.clearCache()
                }
                if (newToken.isNotBlank()) {
                    lastPromptedMarketKey = ""
                    lastStreamAuthWarnKey = ""
                    ensureAlertServiceRunning(resetAuthBackoff = true)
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
            if (activeApiDialog === dialog) activeApiDialog = null
        }
        dialog.setOnShowListener {
            val copyBtn = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            fun syncCopyEnabled() {
                copyBtn.isEnabled = tokenInput.text.toString().trim().isNotBlank() || getToken().isNotBlank()
            }
            syncCopyEnabled()
            tokenInput.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { syncCopyEnabled() }
                override fun afterTextChanged(s: Editable?) {}
            })
            copyBtn.setOnClickListener {
                val visible = tokenInput.text.toString().trim()
                val toCopy = visible.ifBlank { getToken() }
                if (toCopy.isBlank()) {
                    Toast.makeText(this, "No API key to copy", Toast.LENGTH_SHORT).show()
                } else {
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    val clip = ClipData.newPlainText("OANDA API Key", toCopy)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        clip.description.extras = PersistableBundle().apply {
                            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                        }
                    }
                    clipboard.setPrimaryClip(clip)
                    Toast.makeText(this, "API key copied", Toast.LENGTH_SHORT).show()
                }
            }
        }
        activeApiDialog = dialog
        apiDialogShowing = true
        dialog.show()
    }

    private fun getToken(): String = OandaTokenStore.getToken(this)

    private fun isLiveAccount(): Boolean = prefs().getBoolean("is_live", false)

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && isFullscreen) {
            applySystemStatusBarFullscreen(true)
        }
    }

    override fun onResume() {
        super.onResume()
        if (isFullscreen) applySystemStatusBarFullscreen(true)
        if (::webView.isInitialized) webView.onResume()
        if (lastConnectionState == "connecting") {
            statusPulseAnimator?.let { anim ->
                if (anim.isPaused) anim.resume() else if (!anim.isStarted) anim.start()
            }
        } else {
            statusPulseAnimator?.pause()
            if (::statusDot.isInitialized) statusDot.alpha = 1f
        }
        if (activeWatchlistDialog?.isShowing == true) {
            activeWatchlistPollingStarter?.invoke()
        }
        activeAlertNotifRefresh?.invoke()
        if (hasResumedOnce && pageReady) {
            js("window.refreshChartLayout && window.refreshChartLayout();")
            if (markets.isNotEmpty()) {
                val curSym = markets[currentMarketIdx].symbol
                val tok = getToken()
                val live = isLiveAccount()
                ensureStream(curSym, tok, live)
                val key = "$curSym|$currentTf|$live|${tokenKey(tok)}|${currentHistoryCount.coerceIn(1, 100000)}"
                val recentlySynced = (System.currentTimeMillis() - lastFeedSyncAtMs) < 10_000L
                if (key != loadedKey || !recentlySynced || mtfSyncPending || vpSyncPending) {
                    reloadFeed(false)
                }
            }
        }
        hasResumedOnce = true
    }

    override fun onPause() {
        statusPulseAnimator?.pause()
        if (dataJob?.isActive == true) {
            lastFeedSyncAtMs = 0L
        }
        dataJob?.cancel()
        setSyncingIndicator(false)
        prefetchJob?.cancel()
        watchlistQuoteJob?.cancel()
        mtfJob?.cancel()
        vpJob?.cancel()
        streamGen.incrementAndGet()
        streamJob?.cancel()
        streamJob = null
        streamKey = ""
        if (::webView.isInitialized) webView.onPause()
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val sym = intent.getStringExtra("open_symbol") ?: return
        intent.removeExtra("open_symbol")
        val idx = markets.indexOfFirst { it.symbol.equals(sym, ignoreCase = true) }
        if (idx >= 0 && idx != currentMarketIdx) {
            listOf(activeWatchlistDialog, activeAiNewsDialog, activeAlertDialog, activeTimeframeDialog, activeApiDialog, activePopupDialog).forEach { d ->
                try { if (d?.isShowing == true) d.dismiss() } catch (_: Exception) {}
            }
            selectMarket(idx)
        }
    }

    override fun onDestroy() {
        pageReady = false
        backTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        backTimeoutRunnable = null

        activeAlertListRefresh = null
        activeAlertPriceRefresh = null
        activeAlertNotifRefresh = null
        activeWatchlistPollingStarter = null
        if (::syncBar.isInitialized) syncBar.animate().cancel()
        if (::symbolNameTv.isInitialized) symbolNameTv.animate().cancel()
        drawSingleTapRunnable?.let { mainHandler.removeCallbacks(it) }
        drawSingleTapRunnable = null
        drawDoubleHoldRunnable?.let { mainHandler.removeCallbacks(it) }
        drawDoubleHoldRunnable = null
        if (::bottomTfBadgeTv.isInitialized) bottomTfBadgeTv.animate().cancel()
        if (::reloadIcon.isInitialized) reloadIcon.animate().cancel()
        if (::reloadBtn.isInitialized) reloadBtn.animate().cancel()
        listOf(activeWatchlistDialog, activeAiNewsDialog, activeAlertDialog, activeTimeframeDialog, activeApiDialog, activePopupDialog).forEach { d ->
            try { if (d?.isShowing == true) d.dismiss() } catch (_: Exception) {}
        }
        activeWatchlistDialog = null
        activeAiNewsDialog = null
        activeAlertDialog = null
        activeTimeframeDialog = null
        activeApiDialog = null
        activePopupDialog = null
        statusPulseAnimator?.cancel()
        statusPulseAnimator = null
        headerAnimator?.cancel()
        headerAnimator = null
        syncBarAnimator?.cancel()
        syncBarAnimator = null
        try { unregisterReceiver(alertReceiver) } catch (_: Exception) {}
        streamGen.incrementAndGet()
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
