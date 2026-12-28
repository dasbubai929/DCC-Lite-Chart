package com.oanda.litechart

import android.content.Context
import com.oanda.litechart.ainews.AndroidKeystoreCipher

/**
 * Encrypted storage helper for the OANDA API token using Android Keystore AES-256-GCM.
 * Automatically migrates any legacy plaintext "token" value in oanda_prefs on first read.
 */
internal object OandaTokenStore {
    private const val PREFS_NAME = "oanda_prefs"
    private const val KEY_LEGACY_PLAINTEXT = "token"
    private const val KEY_ENCRYPTED = "token_enc"
    private val cipher by lazy { AndroidKeystoreCipher("dcc_oanda_token_key_v1") }
    private val lock = Any()

    fun getToken(context: Context): String = synchronized(lock) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val enc = prefs.getString(KEY_ENCRYPTED, null)
        if (!enc.isNullOrBlank()) {
            val dec = cipher.decrypt(enc)?.trim()
            if (!dec.isNullOrEmpty()) return dec
        }
        val legacy = prefs.getString(KEY_LEGACY_PLAINTEXT, null)?.trim().orEmpty()
        if (legacy.isNotEmpty()) {
            try {
                val encrypted = cipher.encrypt(legacy)
                prefs.edit()
                    .putString(KEY_ENCRYPTED, encrypted)
                    .remove(KEY_LEGACY_PLAINTEXT)
                    .apply()
            } catch (_: Exception) {
                // Keep returning legacy token if Keystore is temporarily unavailable.
            }
            return legacy
        }
        return ""
    }

    fun saveToken(context: Context, rawToken: String) = synchronized(lock) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val clean = rawToken.trim()
        if (clean.isEmpty()) {
            prefs.edit()
                .remove(KEY_ENCRYPTED)
                .remove(KEY_LEGACY_PLAINTEXT)
                .apply()
            return
        }
        try {
            val encrypted = cipher.encrypt(clean)
            prefs.edit()
                .putString(KEY_ENCRYPTED, encrypted)
                .remove(KEY_LEGACY_PLAINTEXT)
                .apply()
        } catch (_: Exception) {
            // Safe fallback so user is never locked out on rare broken-keystore devices.
            prefs.edit()
                .putString(KEY_LEGACY_PLAINTEXT, clean)
                .remove(KEY_ENCRYPTED)
                .apply()
        }
    }
}
