package com.oanda.litechart

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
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
        "+ Custom Symbol..."
    )
    private val timeframes = listOf("M1", "M5", "M15", "M30", "H1", "H4", "D")

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#121417"))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(20, 12, 20, 12)
            setBackgroundColor(Color.parseColor("#181B20"))
        }

        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(22, 22).apply { rightMargin = 16 }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#EF5350"))
            }
        }

        symbolAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, instruments)
        symbolSpinner = Spinner(this).apply {
            adapter = symbolAdapter
        }

        tfSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, timeframes)
            setSelection(1)
        }

        val dccBtn = Button(this).apply {
            text = "DCC"
            textSize = 12f
            setTextColor(Color.parseColor("#2F3D46"))
            setBackgroundColor(Color.parseColor("#E0D2B8"))
            setPadding(22, 4, 22, 4)
            setOnClickListener {
                webView.evaluateJavascript("window.toggleSettingsPanel();", null)
            }
        }

        val apiBtn = Button(this).apply {
            text = "API"
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#2A2E39"))
            setPadding(20, 4, 20, 4)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = 12 }
            setOnClickListener { showApiDialog() }
        }

        topBar.addView(statusDot)
        topBar.addView(symbolSpinner, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.35f))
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
            hint = "OANDA Instrument (e.g. NZD_USD, UK100_GBP)"
        }
        AlertDialog.Builder(this)
            .setTitle("Add OANDA Market")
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
        val token = getToken()
        val accountId = getAccountId()
        if (token.isBlank() || accountId.isBlank()) return

        val instrument = symbolSpinner.selectedItem.toString()
        if (instrument.startsWith("+ Custom")) return

        val tf = tfSpinner.selectedItem.toString()
        val isLive = isLiveAccount()

        streamJob?.cancel()
        streamJob = lifecycleScope.launch {
            delay(250)
            val res = oanda.fetchBundle(token, isLive, instrument, tf)
            res.onSuccess { json ->
                webView.evaluateJavascript("window.loadDccBundle($json, '$instrument', '$tf');", null)
            }.onFailure { err ->
                Toast.makeText(this@MainActivity, "OANDA Error: ${err.message}", Toast.LENGTH_LONG).show()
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
            setPadding(48, 32, 48, 16)
        }
        val tokenInput = EditText(this).apply {
            hint = "OANDA API Token"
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
