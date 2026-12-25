package com.oanda.litechart

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONArray

class AlertBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val prefs = context.getSharedPreferences("oanda_prefs", Context.MODE_PRIVATE)
        val raw = prefs.getString("price_alerts_v1", "[]") ?: "[]"
        val count = try {
            JSONArray(raw).length()
        } catch (_: Exception) {
            0
        }
        if (count <= 0) return
        val serviceIntent = Intent(context, PriceAlertService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
        } catch (_: Exception) {
            // Android 12+ may restrict background FGS starts on rare OEM states.
        }
    }
}
