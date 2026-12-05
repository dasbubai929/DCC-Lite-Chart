package com.oanda.litechart

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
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
    private lateinit var symbolSpinner: Spinner
    private lateinit var tfSpinner: Spinner
    private lateinit var symbolAdapter: ArrayAdapter<String>
    private val oanda = OandaClient()

    private var streamJob: Job? = null
    private var dataJob: Job? = null
    private var streamKey = ""
    private var streamGen = 0
    private var loadedKey = ""
    private var pageReady = false
    private var lastSelectedPos = 0

    private val markets = mutableListOf<Market>()
    private val timeframes = listOf("M1", "M5", "M15", "M30", "H1", "H4", "D")

    // tick batching (keeps the WebView smooth)
    private var lastFlush = 0L
    private var tkHi = 0.0
    private var tkLo = 0.0
    private var tkHas = false

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun prefs() = getSharedPreferences("oanda_prefs", Context.MODE_PRIVATE)

    private fun pill(color: String, radiusDp: Int, strokeColor: String?): GradientDrawable {
        val g = GradientDrawable()
        g.cornerRadius = dp(radiusDp).toFloat()
        g.setColor(Color.parseColor(color))
        if (strokeColor != null) g.setStroke(dp(1), Color.parseColor(strokeColor))
        return g
    }

    private fun js(code: String) {
        webView.evaluateJavascript(code, null)
    }

    // ---------------- markets ----------------

    private fun defaultMarkets(): MutableList<Market> {
        val syms = listOf(
            "XAU_USD", "XAG_USD", "EUR_USD", "GBP_USD", "USD_JPY", "AUD_USD", "USD_CAD", "GBP_JPY",
            "NAS100_USD", "US30_USD", "SPX500_USD", "BTC_USD", "ETH_USD"
        )
        val out = mutableListOf<Market>()
        for (s in syms) out.add(Market(s, s))
        return out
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
            val o = JSONObject()
            o.put("s", m.symbol)
            o.put("n", m.name)
            arr.put(o)
        }
        prefs().edit().putString("markets_v1", arr.toString()).apply()
    }

    private fun spinnerItems(): MutableList<String> {
        val out = mutableListOf<String>()
        for (m in markets) out.add(m.name)
        out.add("\u2699 Manage markets...")
        return out
    }

    private fun rebuildSpinner(select: Int) {
        symbolAdapter.clear()
        symbolAdapter.addAll(spinnerItems())
        symbolAdapter.notifyDataSetChanged()
        val pos = if (select >= 0 && select < markets.size) select else 0
        lastSelectedPos = pos
        symbolSpinner.setSelection(pos)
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

    private fun showManageDialog() {
        val n = markets.size
        val items = Array<CharSequence>(n + 1) { i ->
            if (i < n) markets[i].name + "   (" + markets[i].symbol + ")" else "+ Add market"
        }
        AlertDialog.Builder(this)
            .setTitle("Markets")
            .setItems(items) { _, which ->
                if (which == markets.size) showAddDialog() else showMarketOptions(which)
            }
            .setNegativeButton("Close") { _, _ -> symbolSpinner.setSelection(lastSelectedPos) }
            .setOnCancelListener { symbolSpinner.setSelection(lastSelectedPos) }
            .show()
    }

    private fun showMarketOptions(idx: Int) {
        val m = markets[idx]
        val opts = arrayOf<CharSequence>("Switch to this market", "Rename", "Delete")
        AlertDialog.Builder(this)
            .setTitle(m.name + " (" + m.symbol + ")")
            .setItems(opts) { _, which ->
                if (which == 0) {
                    lastSelectedPos = idx
                    symbolSpinner.setSelection(idx)
                } else if (which == 1) {
                    showRenameDialog(idx)
                } else {
                    showDeleteConfirm(idx)
                }
            }
            .setNegativeButton("Back") { _, _ -> showManageDialog() }
            .show()
    }

    private fun showRenameDialog(idx: Int) {
        val m = markets[idx]
        val input = EditText(this)
        input.setText(m.name)
        input.setSelection(input.text.length)
        AlertDialog.Builder(this)
            .setTitle("Rename market")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val nm = input.text.toString().trim()
                if (nm.isNotEmpty()) {
                    m.name = nm
                    saveMarkets()
                    rebuildSpinner(lastSelectedPos)
                }
                showManageDialog()
            }
            .setNegativeButton("Cancel") { _, _ -> showManageDialog() }
            .show()
    }

    private fun showDeleteConfirm(idx: Int) {
        if (markets.size <= 1) {
            Toast.makeText(this, "Keep at least one market", Toast.LENGTH_SHORT).show()
            showManageDialog()
            return
        }
        val m = markets[idx]
        AlertDialog.Builder(this)
            .setTitle("Delete " + m.name + "?")
            .setPositiveButton("Delete") { _, _ ->
                val cur = lastSelectedPos
                markets.removeAt(idx)
                saveMarkets()
                var sel = cur
                if (idx < cur) sel = cur - 1
                if (idx == cur) sel = 0
                rebuildSpinner(sel)
                showManageDialog()
            }
            .setNegativeButton("Cancel") { _, _ -> showManageDialog() }
            .show()
    }

    private fun showAddDialog() {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(20), dp(12), dp(20), dp(4))

        val info = TextView(this)
        info.text = "OANDA: BASE_QUOTE, e.g. EUR_USD, XAU_USD, NAS100_USD, US30_USD, DE30_EUR, UK100_GBP, WTICO_USD\n" +
            "Binance: coin + USDT, e.g. SOLUSDT, BNBUSDT, XRPUSDT"
        info.textSize = 12f

        val symInput = EditText(this)
        symInput.hint = "Symbol (required)"
        symInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS

        val nameInput = EditText(this)
        nameInput.hint = "Display name (optional)"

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
                    showManageDialog()
                } else {
                    var existing = -1
                    for (i in markets.indices) {
                        if (markets[i].symbol == sym) existing = i
                    }
                    if (existing >= 0) {
                        lastSelectedPos = existing
                        symbolSpinner.setSelection(existing)
                    } else {
                        markets.add(Market(sym, if (nm.isEmpty()) sym else nm))
                        saveMarkets()
                        rebuildSpinner(markets.size - 1)
                    }
                }
            }
            .setNegativeButton("Cancel") { _, _ -> showManageDialog() }
            .show()
    }

    // ---------------- UI ----------------

    private fun compactAdapter(items: MutableList<String>, withArrow: Boolean): ArrayAdapter<String> {
        return object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getView(position, convertView, parent) as TextView
                tv.setTextColor(Color.parseColor("#F3F4F7"))
                tv.textSize = 12.5f
                tv.setPadding(dp(8), dp(6), dp(4), dp(6))
                tv.maxLines = 1
                if (withArrow) tv.text = tv.text.toString() + "  \u25BE"
                return tv
            }
            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getDropDownView(position, convertView, parent) as TextView
                tv.setTextColor(Color.parseColor("#F3F4F6"))
                tv.setBackgroundColor(Color.parseColor("#1E222B"))
                tv.textSize = 14f
                tv.setPadding(dp(16), dp(12), dp(16), dp(12))
                return tv
            }
        }
    }

    private fun styledButton(label: String, bg: String, fg: String): Button {
        val b = Button(this)
        b.text = label
        b.textSize = 11.5f
        b.minWidth = 0
        b.minimumWidth = 0
        b.minHeight = 0
        b.minimumHeight = 0
        b.setAllCaps(false)
        b.stateListAnimator = null
        b.setTextColor(Color.parseColor(fg))
        b.background = pill(bg, 9, null)
        b.setPadding(dp(12), dp(7), dp(12), dp(7))
        return b
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        loadMarkets()

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Color.parseColor("#121417"))
        root.fitsSystemWindows = true

        val topBar = LinearLayout(this)
        topBar.orientation = LinearLayout.HORIZONTAL
        topBar.gravity = Gravity.CENTER_VERTICAL
        topBar.setPadding(dp(8), dp(6), dp(8), dp(6))
        topBar.setBackgroundColor(Color.parseColor("#171A20"))

        statusDot = View(this)
        statusDot.layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply { rightMargin = dp(8) }
        val dotBg = GradientDrawable()
        dotBg.shape = GradientDrawable.OVAL
        dotBg.setColor(Color.parseColor("#A35C62"))
        statusDot.background = dotBg

        symbolAdapter = compactAdapter(spinnerItems(), true)
        symbolSpinner = Spinner(this)
        symbolSpinner.adapter = symbolAdapter
        symbolSpinner.background = pill("#222730", 9, "#2D3340")

        tfSpinner = Spinner(this)
        tfSpinner.adapter = compactAdapter(ArrayList<String>(timeframes), true)
        tfSpinner.background = pill("#222730", 9, "#2D3340")

        // restore last used market / timeframe
        val lastSym = prefs().getString("last_symbol", "") ?: ""
        val lastTf = prefs().getString("last_tf", "M5") ?: "M5"
        var symPos = 0
        for (i in markets.indices) {
            if (markets[i].symbol == lastSym) symPos = i
        }
        var tfPos = timeframes.indexOf(lastTf)
        if (tfPos < 0) tfPos = 1
        lastSelectedPos = symPos
        symbolSpinner.setSelection(symPos)
        tfSpinner.setSelection(tfPos)

        val dccBtn = styledButton("DCC", "#E0D2B8", "#2F3D46")
        dccBtn.setOnClickListener { js("window.toggleSettingsPanel();") }

        val apiBtn = styledButton("API", "#2A2E39", "#FFFFFF")
        apiBtn.setOnClickListener { showApiDialog() }

        val symLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.5f)
        val tfLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f)
        tfLp.leftMargin = dp(6)
        val dccLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
        dccLp.leftMargin = dp(6)
        val apiLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
        apiLp.leftMargin = dp(6)

        topBar.addView(statusDot)
        topBar.addView(symbolSpinner, symLp)
        topBar.addView(tfSpinner, tfLp)
        topBar.addView(dccBtn, dccLp)
        topBar.addView(apiBtn, apiLp)

        webView = WebView(this)
        webView.setBackgroundColor(Color.parseColor("#121417"))
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        webView.overScrollMode = View.OVER_SCROLL_NEVER
        webView.isVerticalScrollBarEnabled = false
        webView.isHorizontalScrollBarEnabled = false
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.allowFileAccess = true
        webView.settings.setSupportZoom(false)
        webView.settings.builtInZoomControls = false
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                pageReady = true
                reloadFeed(true)
            }
        }

        root.addView(topBar)
        root.addView(webView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(root)

        webView.loadUrl("file:///android_asset/chart.html")

        symbolSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (pos >= markets.size) {
                    showManageDialog()
                    return
                }
                lastSelectedPos = pos
                prefs().edit().putString("last_symbol", markets[pos].symbol).apply()
                reloadFeed(false)
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        tfSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                prefs().edit().putString("last_tf", timeframes[pos]).apply()
                reloadFeed(false)
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        val asked = prefs().getBoolean("api_asked", false)
        if (!asked && (getToken().isBlank() || getAccountId().isBlank())) {
            prefs().edit().putBoolean("api_asked", true).apply()
            showApiDialog()
        }
    }

    // ---------------- data feed ----------------

    private fun reloadFeed(force: Boolean) {
        if (!pageReady) return
        val pos = symbolSpinner.selectedItemPosition
        if (pos < 0 || pos >= markets.size) return
        val market = markets[pos]
        val instrument = market.symbol

        val token = getToken()
        val accountId = getAccountId()
        val isCrypto = oanda.isCryptoSymbol(instrument)
        if (!isCrypto && (token.isBlank() || accountId.isBlank())) {
            js("window.endLoading();")
            return
        }

        val tf = tfSpinner.selectedItem.toString()
        val isLive = isLiveAccount()
        val key = instrument + "|" + tf + "|" + isLive + "|" + token + "|" + accountId
        if (!force && key == loadedKey) return
        loadedKey = key

        val sourceTag = if (isCrypto) "BINANCE" else "OANDA"
        val label = market.name + " \u00B7 " + tf
        js("window.beginLoading(" + JSONObject.quote(label) + ");")

        dataJob?.cancel()
        dataJob = lifecycleScope.launch {
            delay(40)
            val res = oanda.fetchBundle(token, isLive, instrument, tf)
            res.onSuccess { json ->
                val call = "window.loadDccBundle(" + json + ", " + JSONObject.quote(market.name) +
                    ", " + JSONObject.quote(tf) + ", " + JSONObject.quote(sourceTag) + ");"
                webView.evaluateJavascript(call, null)
            }.onFailure { err ->
                loadedKey = ""
                webView.evaluateJavascript("window.endLoading();", null)
                Toast.makeText(this@MainActivity, "Feed Error: " + err.message, Toast.LENGTH_LONG).show()
            }
        }

        ensureStream(instrument, accountId, token, isLive)
    }

    private fun ensureStream(instrument: String, accountId: String, token: String, isLive: Boolean) {
        val key = instrument + "|" + isLive + "|" + token + "|" + accountId
        val running = streamJob?.isActive == true
        if (running && key == streamKey) return
        streamKey = key
        streamGen += 1
        val gen = streamGen
        tkHas = false
        streamJob?.cancel()
        streamJob = lifecycleScope.launch {
            while (isActive) {
                oanda.streamPrices(
                    token = token,
                    accountId = accountId,
                    isLive = isLive,
                    instrument = instrument,
                    onStatus = { connected ->
                        if (gen == streamGen) {
                            runOnUiThread {
                                (statusDot.background as GradientDrawable).setColor(
                                    Color.parseColor(if (connected) "#4F7965" else "#A35C62")
                                )
                            }
                        }
                    },
                    onTick = { price, epochSec ->
                        if (gen == streamGen) {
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
                                tkHas = false
                                runOnUiThread {
                                    if (gen == streamGen) {
                                        webView.evaluateJavascript(
                                            "window.onLiveTick($price, $epochSec, $hi, $lo);", null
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

    // ---------------- API dialog ----------------

    private fun showApiDialog() {
        val p = prefs()
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(dp(20), dp(16), dp(20), dp(8))

        val tokenInput = EditText(this)
        tokenInput.hint = "OANDA API Token (optional for Crypto)"
        tokenInput.setText(p.getString("token", ""))

        val accountInput = EditText(this)
        accountInput.hint = "OANDA Account ID"
        accountInput.setText(p.getString("account_id", ""))

        val liveCheck = CheckBox(this)
        liveCheck.text = "Live Account (unchecked = Practice)"
        liveCheck.isChecked = p.getBoolean("is_live", false)

        layout.addView(tokenInput)
        layout.addView(accountInput)
        layout.addView(liveCheck)

        AlertDialog.Builder(this)
            .setTitle("API Credentials")
            .setView(layout)
            .setPositiveButton("Save & Connect") { _, _ ->
                p.edit()
                    .putString("token", tokenInput.text.toString().trim())
                    .putString("account_id", accountInput.text.toString().trim())
                    .putBoolean("is_live", liveCheck.isChecked)
                    .apply()
                reloadFeed(true)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun getToken(): String = prefs().getString("token", "") ?: ""

    private fun getAccountId(): String = prefs().getString("account_id", "") ?: ""

    private fun isLiveAccount(): Boolean = prefs().getBoolean("is_live", false)

    override fun onDestroy() {
        streamJob?.cancel()
        dataJob?.cancel()
        super.onDestroy()
    }
}
