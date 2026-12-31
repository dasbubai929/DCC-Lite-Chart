package com.oanda.litechart.ainews

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class ProviderKeyType(val prefKey: String, val label: String) {
    APIHUB("apihub_shared_key_enc", "APIHub (Investing.com & TradingView)"),
    APIHUB_INVESTING("apihub_investing_key_enc", "Investing.com (APIHub)"),
    APIHUB_TRADINGVIEW("apihub_tradingview_key_enc", "TradingView (APIHub)"),
    GEMINI("gemini_key_enc", "Google Gemini API"),
    GROQ("groq_key_enc", "Groq API");

    val poolPrefKey: String get() = "${prefKey}_pool"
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
 * Uses only platform-standard crypto.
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
 * Manages encrypted storage of priority-ordered API key pools:
 * 1. Investing.com (APIHub) — priority-ordered key pool
 * 2. TradingView (APIHub)   — priority-ordered key pool
 * 3. Google Gemini API      — priority-ordered key pool (backward-compatible with legacy single key)
 * 4. Groq API               — priority-ordered key pool (shared by GPT-OSS 120B & Qwen 3.8 27B)
 *
 * Keys are never logged, never exposed in exception messages, and excluded from Android backups.
 */
class SecureKeyStore(
    private val store: KeyValueStore,
    private val cipher: KeyCipher
) {
    // ---------------- Single-key API (backward-compat wrapper over key pools) ----------------

    @Synchronized
    fun saveKey(type: ProviderKeyType, rawKey: String): Boolean {
        val cleaned = rawKey.trim()
        if (cleaned.isEmpty()) {
            removeKey(type)
            return true
        }
        return saveKeyList(type, parseKeyBatch(cleaned))
    }

    @Synchronized
    fun getKey(type: ProviderKeyType): String? = getKeyList(type).firstOrNull()

    @Synchronized
    fun hasKey(type: ProviderKeyType): Boolean = getKeyList(type).isNotEmpty()

    /**
     * Returns true when encrypted key data exists in storage but could not be decrypted
     * (e.g., after Keystore key invalidation), so the UI can warn the user instead of
     * silently displaying "NOT SET".
     */
    @Synchronized
    fun hasUnreadableKeyData(type: ProviderKeyType): Boolean {
        val rawPresent = !store.getString(type.poolPrefKey).isNullOrBlank() ||
            !store.getString(type.prefKey).isNullOrBlank() ||
            (type == ProviderKeyType.APIHUB && (
                !store.getString(ProviderKeyType.APIHUB_INVESTING.poolPrefKey).isNullOrBlank() ||
                    !store.getString(ProviderKeyType.APIHUB_INVESTING.prefKey).isNullOrBlank() ||
                    !store.getString(ProviderKeyType.APIHUB_TRADINGVIEW.poolPrefKey).isNullOrBlank() ||
                    !store.getString(ProviderKeyType.APIHUB_TRADINGVIEW.prefKey).isNullOrBlank()
                ))
        return rawPresent && getKeyList(type).isEmpty()
    }

    @Synchronized
    fun removeKey(type: ProviderKeyType) {
        store.remove(type.prefKey)
        store.remove(type.poolPrefKey)
        if (type == ProviderKeyType.APIHUB) {
            store.remove(ProviderKeyType.APIHUB_INVESTING.prefKey)
            store.remove(ProviderKeyType.APIHUB_INVESTING.poolPrefKey)
            store.remove(ProviderKeyType.APIHUB_TRADINGVIEW.prefKey)
            store.remove(ProviderKeyType.APIHUB_TRADINGVIEW.poolPrefKey)
        }
    }

    // ---------------- Priority-ordered Key Pool API (APIHub, Gemini & Groq) ----------------

    @Synchronized
    fun getKeyList(type: ProviderKeyType): List<String> {
        val poolEnc = store.getString(type.poolPrefKey)
        if (!poolEnc.isNullOrBlank()) {
            val dec = cipher.decrypt(poolEnc) ?: return emptyList()
            return try {
                val arr = JSONArray(dec)
                val out = ArrayList<String>(arr.length())
                val seen = LinkedHashSet<String>()
                for (i in 0 until arr.length()) {
                    val k = arr.optString(i, "").trim()
                    if (k.isNotEmpty() && seen.add(k)) out.add(k)
                }
                out
            } catch (_: Exception) {
                emptyList()
            }
        }
        // Backward-compat: single saved key becomes Key #1 cleanly.
        val legacyEnc = store.getString(type.prefKey)
        if (!legacyEnc.isNullOrBlank()) {
            val legacyKey = cipher.decrypt(legacyEnc)?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
            return listOf(legacyKey)
        }
        // Automatic one-time migration from separate Investing/TradingView APIHub pools into unified APIHUB.
        if (type == ProviderKeyType.APIHUB) {
            val merged = LinkedHashSet<String>()
            merged.addAll(getKeyList(ProviderKeyType.APIHUB_INVESTING))
            merged.addAll(getKeyList(ProviderKeyType.APIHUB_TRADINGVIEW))
            if (merged.isNotEmpty()) {
                val list = merged.toList()
                if (saveKeyList(ProviderKeyType.APIHUB, list)) {
                    store.remove(ProviderKeyType.APIHUB_INVESTING.prefKey)
                    store.remove(ProviderKeyType.APIHUB_INVESTING.poolPrefKey)
                    store.remove(ProviderKeyType.APIHUB_TRADINGVIEW.prefKey)
                    store.remove(ProviderKeyType.APIHUB_TRADINGVIEW.poolPrefKey)
                }
                return list
            }
        }
        return emptyList()
    }

    @Synchronized
    fun saveKeyList(type: ProviderKeyType, keys: List<String>): Boolean {
        val deduped = keys.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (deduped.isEmpty()) {
            removeKey(type)
            return true
        }
        return try {
            val arr = JSONArray()
            for (k in deduped) arr.put(k)
            val encrypted = cipher.encrypt(arr.toString())
            store.putString(type.poolPrefKey, encrypted)
            store.remove(type.prefKey)
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Parses a single key OR comma/semicolon/newline-separated batch, appends new unique keys
     * in order, and returns the count of newly added keys.
     */
    @Synchronized
    fun addKeysBatch(type: ProviderKeyType, rawInput: String): Int {
        val incoming = parseKeyBatch(rawInput)
        if (incoming.isEmpty()) return 0
        val current = getKeyList(type)
        val merged = LinkedHashSet<String>(current)
        val before = merged.size
        merged.addAll(incoming)
        val added = merged.size - before
        if (added > 0) {
            if (!saveKeyList(type, merged.toList())) return 0
        }
        return added
    }

    @Synchronized
    fun removeKeyAt(type: ProviderKeyType, index: Int): Boolean {
        val current = getKeyList(type).toMutableList()
        if (index !in current.indices) return false
        current.removeAt(index)
        return saveKeyList(type, current)
    }

    @Synchronized
    fun moveKey(type: ProviderKeyType, fromIndex: Int, toIndex: Int): Boolean {
        val current = getKeyList(type).toMutableList()
        if (fromIndex !in current.indices || toIndex !in current.indices || fromIndex == toIndex) return false
        val item = current.removeAt(fromIndex)
        current.add(toIndex, item)
        return saveKeyList(type, current)
    }

    fun maskKey(raw: String?): String {
        val k = raw?.trim().orEmpty()
        if (k.isEmpty()) return "Not configured"
        if (k.length <= 8) return "•".repeat(k.length.coerceAtLeast(4))
        if (k.length <= 12) return "${k.take(2)}••••••${k.takeLast(2)}"
        return "${k.take(4)}••••••${k.takeLast(4)}"
    }

    companion object {
        const val PREFS_NAME = "dcc_ai_secure_prefs"
        private val BATCH_SPLIT_REGEX = Regex("[,;\\s]+")

        fun parseKeyBatch(rawInput: String): List<String> {
            return rawInput.split(BATCH_SPLIT_REGEX)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
        }

        /**
         * Stable 12-hex-char SHA-256 fingerprint for per-key quota tracking
         * without ever storing raw API keys in quota preferences.
         */
        fun keyFingerprint(rawKey: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            val digest = md.digest(rawKey.trim().toByteArray(Charsets.UTF_8))
            return digest.take(6).joinToString("") { "%02x".format(it) }
        }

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
