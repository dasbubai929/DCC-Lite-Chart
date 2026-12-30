package com.oanda.litechart

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import androidx.lifecycle.viewModelScope
import com.oanda.litechart.ainews.AiNewsRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONArray

/**
 * ViewModel for MainActivity. Holds UI state and business logic for markets,
 * alerts, connection status, and chart feed coordination.
 *
 * The Activity remains the owner of all Android UI (Views, Dialogs, WebView,
 * JavascriptInterface). The ViewModel exposes state via StateFlow and actions
 * as methods. OandaClient calls that need WebView callbacks stay in the Activity.
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val context: Context = application.applicationContext

    // Repositories
    private val marketRepo = MarketRepository(context)
    private val alertRepo = AlertRepository(context)
    private val aiNewsRepo by lazy { AiNewsRepository.getInstance(context) }
    private val oanda by lazy { OandaClient.getInstance(context) }

    // ── UI state ────────────────────────────────────────────────────────

    private val _markets = MutableStateFlow<List<MarketRepository.Market>>(emptyList())
    val markets: StateFlow<List<MarketRepository.Market>> = _markets

    private val _currentMarketIdx = MutableStateFlow(0)
    val currentMarketIdx: StateFlow<Int> = _currentMarketIdx

    private val _currentTf = MutableStateFlow("M5")
    val currentTf: StateFlow<String> = _currentTf

    private val _latestKnownPrice = MutableStateFlow(0.0)
    val latestKnownPrice: StateFlow<Double> = _latestKnownPrice

    private val _latestSpread = MutableStateFlow(-1.0)
    val latestSpread: StateFlow<Double> = _latestSpread

    private val _latestTickAtMs = MutableStateFlow(0L)
    val latestTickAtMs: StateFlow<Long> = _latestTickAtMs

    private val _connectionState = MutableStateFlow("")
    val connectionState: StateFlow<String> = _connectionState

    private val _connectionColor = MutableStateFlow("")
    val connectionColor: StateFlow<String> = _connectionColor

    private val _connectionDescription = MutableStateFlow("")
    val connectionDescription: StateFlow<String> = _connectionDescription

    private val _alertBadgeCount = MutableStateFlow(0)
    val alertBadgeCount: StateFlow<Int> = _alertBadgeCount

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing

    private val _pageReady = MutableStateFlow(false)
    val pageReady: StateFlow<Boolean> = _pageReady

    // ── Feed / stream jobs ──────────────────────────────────────────────

    private var streamJob: Job? = null
    private var dataJob: Job? = null
    private var mtfJob: Job? = null
    private var vpJob: Job? = null
    private var prefetchJob: Job? = null
    private var watchlistQuoteJob: Job? = null
    private var backupExportJob: Job? = null

    @Volatile private var mtfSyncPending: Boolean = false
    @Volatile private var vpSyncPending: Boolean = false

    private var currentHistoryCount: Int = 10000
    private var currentVpLookbackBars: Int = 360
    private var currentVpSourceTf: String = "M1"
    private var lastFeedSyncAtMs: Long = 0L
    private var lastPromptedMarketKey: String = ""
    @Volatile private var loadedKey = ""
    private var tokenEpoch = 0
    private var pageReadyInternal = false
    private val streamGen = java.util.concurrent.atomic.AtomicInteger(0)
    private var streamKey = ""

    private var isLiveAccountInternal: Boolean = false

    // ── Initialization ──────────────────────────────────────────────────

    init {
        viewModelScope.launch {
            val markets = marketRepo.loadMarkets()
            _markets.value = markets
        }
    }

    // ── Markets ─────────────────────────────────────────────────────────

    fun getSymbol(idx: Int): String? = _markets.value.getOrNull(idx)?.symbol
    fun getMarketName(idx: Int): String? = _markets.value.getOrNull(idx)?.name
    fun marketsSize(): Int = _markets.value.size

    fun marketRepoLoadMarkets(): List<MarketRepository.Market> = marketRepo.loadMarkets()
    fun marketRepoDefaultMarkets(): List<MarketRepository.Market> = marketRepo.defaultMarkets()
    fun marketRepoSaveMarkets(markets: List<MarketRepository.Market>) {
        marketRepo.saveMarkets(markets)
        _markets.value = markets.toMutableList()
    }
    fun marketRepoSaveLastSymbol(symbol: String) {
        marketRepo.saveLastSymbol(symbol)
    }

    fun selectMarket(idx: Int, forceReload: Boolean = false) {
        val markets = _markets.value
        if (idx < 0 || idx >= markets.size) return
        val prevSym = markets.getOrNull(_currentMarketIdx.value)?.symbol
        _currentMarketIdx.value = idx
        val m = markets[idx]
        if (m.symbol != prevSym) {
            val cachedQuote = oanda.getCachedWatchlistQuote(isLiveAccountInternal, m.symbol)
            _latestKnownPrice.value = cachedQuote?.price ?: 0.0
            _latestSpread.value = -1.0
            _latestTickAtMs.value = cachedQuote?.updatedAtMs ?: 0L
        }
        marketRepo.saveLastSymbol(m.symbol)
        updateAlertBadge()
    }

    fun selectTimeframe(tf: String) {
        _currentTf.value = tf
        marketRepo.saveLastTimeframe(tf)
    }

    // ── Connection UI ───────────────────────────────────────────────────

    fun updateConnectionUi(state: String, dotColorHex: String, description: String) {
        _connectionState.value = state
        _connectionColor.value = dotColorHex
        _connectionDescription.value = description
    }

    fun setSyncingIndicator(active: Boolean) {
        _isSyncing.value = active
    }

    // ── Alerts ──────────────────────────────────────────────────────────

    fun updateAlertBadge() {
        val markets = _markets.value
        if (markets.isEmpty()) {
            _alertBadgeCount.value = 0
            return
        }
        val curSym = markets[_currentMarketIdx.value].symbol
        _alertBadgeCount.value = alertRepo.alertCountForSymbol(curSym)
    }

    fun loadAlerts(): JSONArray = alertRepo.loadAlerts()

    fun filterAlertsBySymbol(arr: JSONArray, symbol: String): JSONArray =
        alertRepo.filterAlertsBySymbol(arr, symbol)

    fun hasActiveAlerts(): Boolean = alertRepo.hasActiveAlerts()

    fun ensureAlertServiceRunning(resetAuthBackoff: Boolean = false) {
        // P3: Alert polling is handled by WorkManager (AlertPollWorker).
        // This remains as a hook for callers; WorkManager enqueue/cancel is
        // orchestrated by AlertWorkerController in the Activity.
    }

    // ── Data feed ───────────────────────────────────────────────────────

    fun isLiveAccount(): Boolean = isLiveAccountInternal
    fun setIsLiveAccount(live: Boolean) { isLiveAccountInternal = live }

    fun getToken(): String = OandaTokenStore.getToken(context)

    fun resolveVolumeProfileSourceTf(chartTf: String, lookbackBars: Int): String {
        val seconds = mapOf("M1" to 60, "M5" to 300, "M15" to 900, "M30" to 1800, "H1" to 3600, "H4" to 14400, "D" to 86400)
        val chartSeconds = seconds[chartTf] ?: 300
        val totalSeconds = chartSeconds.toDouble() * lookbackBars.coerceIn(1, 100000).toDouble()
        for (candidate in listOf("M1", "M5", "M15", "M30", "H1", "H4", "D")) {
            val candidateSeconds = seconds[candidate] ?: continue
            if (totalSeconds / candidateSeconds.toDouble() < 5000.0) return candidate
        }
        return chartTf
    }

    fun aiNewsRepository() = aiNewsRepo

    // ── Cleared in onCleared ────────────────────────────────────────────

    override fun onCleared() {
        streamJob?.cancel()
        dataJob?.cancel()
        mtfJob?.cancel()
        vpJob?.cancel()
        prefetchJob?.cancel()
        watchlistQuoteJob?.cancel()
        backupExportJob?.cancel()
        super.onCleared()
    }
}
