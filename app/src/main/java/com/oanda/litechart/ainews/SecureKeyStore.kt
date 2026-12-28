package com.oanda.litechart.ainews

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class ProviderKeyType(val prefKey: String, val label: String) {
    APIHUB_INVESTING("apihub_investing_key_enc", "Investing.com (APIHub)"),
    APIHUB_TRADINGVIEW("apihub_tradingview_key_enc", "TradingView (APIHub)"),
    GEMINI("gemini_key_enc", "Google Gemini API")
}

interface KeyCipher {
    fun encrypt(plainText: String): String
    fun decrypt(encoded: String): String?
}

interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
}

/**
 * Android Keystore-backed AES-256-GCM encryption for API keys.
 * Uses only platform-standard crypto (zero external deprecated security-crypto deps).
 */
class AndroidKeystoreCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) : KeyCipher {

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(keyAlias, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    override fun encrypt(plainText: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val cipherBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        val ctB64 = Base64.encodeToString(cipherBytes, Base64.NO_WRAP)
        return "v1:$ivB64:$ctB64"
    }

    override fun decrypt(encoded: String): String? {
        return try {
            val parts = encoded.split(":")
            if (parts.size != 3 || parts[0] != "v1") return null
            val iv = Base64.decode(parts[1], Base64.NO_WRAP)
            val ct = Base64.decode(parts[2], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val DEFAULT_KEY_ALIAS = "dcc_ai_news_master_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
    }
}

class SharedPrefsKeyValueStore(context: Context, prefsName: String) : KeyValueStore {
    private val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }
    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}

/**
 * Manages encrypted storage of the THREE independent provider API keys:
 * 1. Investing.com (APIHub)
 * 2. TradingView (APIHub)
 * 3. Google Gemini API (Free Tier)
 *
 * Old Forex Factory keys are intentionally never copied into either new provider.
 * Keys are never logged, never exposed in exception messages, and excluded from Android backups.
 */
class SecureKeyStore(
    private val store: KeyValueStore,
    private val cipher: KeyCipher
) {
    @Synchronized
    fun saveKey(type: ProviderKeyType, rawKey: String): Boolean {
        val cleaned = rawKey.trim()
        if (cleaned.isEmpty()) {
            removeKey(type)
            return true
        }
        return try {
            val encrypted = cipher.encrypt(cleaned)
            store.putString(type.prefKey, encrypted)
            true
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun getKey(type: ProviderKeyType): String? {
        val encoded = store.getString(type.prefKey) ?: return null
        if (encoded.isBlank()) return null
        return cipher.decrypt(encoded)?.trim()?.takeIf { it.isNotEmpty() }
    }

    @Synchronized
    fun hasKey(type: ProviderKeyType): Boolean = getKey(type) != null

    @Synchronized
    fun removeKey(type: ProviderKeyType) {
        store.remove(type.prefKey)
    }

    /**
     * Returns a safely masked display version of the key. Never reveals the full secret.
     */
    fun maskKey(raw: String?): String {
        val k = raw?.trim().orEmpty()
        if (k.isEmpty()) return "Not configured"
        if (k.length <= 8) return "•".repeat(k.length.coerceAtLeast(4))
        if (k.length <= 12) return "${k.take(2)}••••••${k.takeLast(2)}"
        val prefix = k.take(4)
        val suffix = k.takeLast(4)
        return "$prefix••••••$suffix"
    }

    companion object {
        const val PREFS_NAME = "dcc_ai_secure_prefs"

        @Volatile
        private var instance: SecureKeyStore? = null

        fun getInstance(context: Context): SecureKeyStore {
            return instance ?: synchronized(this) {
                instance ?: SecureKeyStore(
                    store = SharedPrefsKeyValueStore(context, PREFS_NAME),
                    cipher = AndroidKeystoreCipher()
                ).also { instance = it }
            }
        }
    }
}
