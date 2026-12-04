package com.oanda.litechart

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var statusDot: View
    private lateinit var symbolSpinner: Spinner
    private lateinit var tfSpinner: Spinner
    private lateinit var symbolAdapter: ArrayAdapter<String>
    private val oanda = OandaClient()
    private var streamJob: Job? = null
    private var lastSelectedPos = 0

    private val instruments = mutableListOf(
        "XAU_USD", "XAG_USD",
        "EUR_USD", "GBP_USD", "USD_JPY", "AUD_USD", "USD_CAD", "GBP_JPY",
        "NAS100_USD", "US30_USD", "SPX500_USD",
        "BTC_USD", "ETH_USD",
        "+ Custom..."
    )
    private val timeframes = listOf("M1", "M5", "M15", "M30", "H1", "H4", "D")

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun compactAdapter(items: List<String>): ArrayAdapter<String> {
        return object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getView(position, convertView, parent) as TextView
                tv.setTextColor(Color.parseColor("#F3F4F6"))
                tv.textSize = 12f
                tv.setPadding(dp(4), dp(4), dp(4), dp(4))
                tv.maxLines = 1
                return tv
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getDropDownView(position, convertView, parent) as TextView
                tv.setTextColor(Color.parseColor("#F3F4F6"))
                tv.setBackgroundColor(Color.parseColor("#1E222B"))
                tv.textSize = 13f
                tv.setPadding(dp(14), dp(10), dp(14), dp(10))
                return tv
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#121417"))
            fitsSystemWindows = true
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setBackgroundColor(Color.parseColor("#181B20"))
        }

        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply { rightMargin = dp(6) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#A35C62"))
            }
        }

        symbolAdapter = compactAdapter(instruments)
        symbolSpinner = Spinner(this).apply {
            adapter = symbolAdapter
        }

        tfSpinner = Spinner(this).apply {
            adapter = compactAdapter(timeframes)
            setSelection(1) // M5
        }

        val dccBtn = Button(this).apply {
            text = "DCC"
            textSize = 11f
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setTextColor(Color.parseColor("#2F3D46"))
            setBackgroundColor(Color.parseColor("#E0D2B8"))
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener {
                webView.evaluateJavascript("window.toggleSettingsPanel();", null)
            }
        }

        val apiBtn = Button(this).apply {
            text = "API"
            textSize = 11f
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#2A2E39"))
            setPadding(dp(10), dp(5), dp(10), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(6) }
            setOnClickListener { showApiDialog() }
        }

        topBar.addView(statusDot)
        topBar.addView(symbolSpinner, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f))
        topBar.addView(tfSpinner, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.85f))
        topBar.addView(dccBtn)
        topBar.addView(apiBtn)

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#121417"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            webChromeClient = WebChromeClient()
        }

        root.addView(topBar)
        root.addView(webView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(root)

        webView.loadUrl("file:///android_asset/chart.html")

        symbolSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val chosen = instruments[pos]
                if (chosen.startsWith("+ Custom")) {
                    showCustomSymbolDialog()
                } else {
                    lastSelectedPos = pos
                    reloadFeed()
                }
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        tfSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) = reloadFeed()
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        if (getToken().isBlank() || getAccountId().isBlank()) {
            showApiDialog()
        }
    }

    private fun showCustomSymbolDialog() {
        val input = EditText(this).apply {
            hint = "OANDA or Crypto (e.g. NZD_USD, SOLUSDT)"
        }
        AlertDialog.Builder(this)
            .setTitle("Add Market")
            .setView(input)
            .setPositiveButton("Load") { _, _ ->
                val sym = input.text.toString().trim().uppercase()
                if (sym.isNotBlank()) {
                    val insertIdx = instruments.size - 1
                    instruments.add(insertIdx, sym)
                    symbolAdapter.notifyDataSetChanged()
                    symbolSpinner.setSelection(insertIdx)
                } else {
                    symbolSpinner.setSelection(lastSelectedPos)
                }
            }
            .setNegativeButton("Cancel") { _, _ ->
                symbolSpinner.setSelection(lastSelectedPos)
            }
            .show()
    }

    private fun reloadFeed() {
        val instrument = symbolSpinner.selectedItem.toString()
        if (instrument.startsWith("+ Custom")) return

        val token = getToken()
        val accountId = getAccountId()
        // Crypto works immediately via Binance without OANDA keys; Forex/Indices need OANDA keys
        if (!oanda.isCryptoSymbol(instrument) && (token.isBlank() || accountId.isBlank())) return

        val tf = tfSpinner.selectedItem.toString()
        val isLive = isLiveAccount()
        val sourceTag = if (oanda.isCryptoSymbol(instrument)) "BINANCE" else "OANDA"

        streamJob?.cancel()
        streamJob = lifecycleScope.launch {
            delay(250)
            val res = oanda.fetchBundle(token, isLive, instrument, tf)
            res.onSuccess { json ->
                webView.evaluateJavascript("window.loadDccBundle($json, '$instrument', '$tf', '$sourceTag');", null)
            }.onFailure { err ->
                Toast.makeText(this@MainActivity, "Feed Error: ${err.message}", Toast.LENGTH_LONG).show()
            }

            while (isActive) {
                oanda.streamPrices(
                    token = token,
                    accountId = accountId,
                    isLive = isLive,
                    instrument = instrument,
                    onStatus = { connected ->
                        runOnUiThread {
                            (statusDot.background as GradientDrawable).setColor(
                                Color.parseColor(if (connected) "#4F7965" else "#A35C62")
                            )
                        }
                    },
                    onTick = { price, epochSec ->
                        runOnUiThread {
                            webView.evaluateJavascript("window.onLiveTick($price, $epochSec);", null)
                        }
                    }
                )
                delay(3000)
            }
        }
    }

    private fun showApiDialog() {
        val prefs = getSharedPreferences("oanda_prefs", Context.MODE_PRIVATE)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }
        val tokenInput = EditText(this).apply {
            hint = "OANDA API Token (Forex/Metals/Indices)"
            setText(prefs.getString("token", ""))
        }
        val accountInput = EditText(this).apply {
            hint = "OANDA Account ID (e.g. 101-004-XXXXXXX-001)"
            setText(prefs.getString("account_id", ""))
        }
        val liveCheck = CheckBox(this).apply {
            text = "Live Account (unchecked = Practice)"
            isChecked = prefs.getBoolean("is_live", false)
        }
        layout.addView(tokenInput)
        layout.addView(accountInput)
        layout.addView(liveCheck)

        AlertDialog.Builder(this)
            .setTitle("OANDA v20 Credentials")
            .setView(layout)
            .setPositiveButton("Save & Connect") { _, _ ->
                prefs.edit()
                    .putString("token", tokenInput.text.toString().trim())
                    .putString("account_id", accountInput.text.toString().trim())
                    .putBoolean("is_live", liveCheck.isChecked)
                    .apply()
                reloadFeed()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun getToken(): String =
        getSharedPreferences("oanda_prefs", Context.MODE_PRIVATE).getString("token", "") ?: ""

    private fun getAccountId(): String =
        getSharedPreferences("oanda_prefs", Context.MODE_PRIVATE).getString("account_id", "") ?: ""

    private fun isLiveAccount(): Boolean =
        getSharedPreferences("oanda_prefs", Context.MODE_PRIVATE).getBoolean("is_live", false)

    override fun onDestroy() {
        streamJob?.cancel()
        super.onDestroy()
    }
}
