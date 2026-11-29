package com.autonomousone.messages.messaging

import android.content.Context
import android.content.SharedPreferences
import com.autonomousone.messages.utils.SecureStore

/**
 * Settings for the GOD AI suggestion row (v0.44).
 *
 * - [enabled], [baseUrl] are non-secret and stored in clear;
 * - [token] is encrypted at rest with the Android Keystore ([SecureStore]) using the
 *   same fail-closed pattern as `GatewayPreferences`, and is NEVER logged. Its getter
 *   performs Keystore IPC, so it must be read on a background thread
 *   (see [AiSuggestionsClient]); [isConfigured] and [hasToken] deliberately do NOT
 *   decrypt, so the settings screen can show state on the main thread;
 * - the optional last-suggestion cache is ALSO encrypted, because a suggestion body can
 *   contain a bank-card number filled by the backend. It is keyed by phone + newest
 *   inbound id, so a cached chip can never be shown (and sent) in another conversation.
 *
 * This file stores nothing unless the user configures it; no background component reads
 * or writes it.
 */
class AiSuggestionsPreferences(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var tokenCache: String? = null

    companion object {
        private const val PREF_NAME = "ai_suggestions_prefs"
        private const val KEY_ENABLED = "ai_enabled"
        private const val KEY_BASE_URL = "ai_base_url"
        private const val KEY_TOKEN = "ai_token"
        private const val KEY_CACHE = "ai_last_cache"

        /** Marker prefix identifying values encrypted with the Android Keystore. */
        private const val ENC_PREFIX = "enc:v1:"
    }

    /** Master switch. Default OFF — the feature is opt-in. */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_ENABLED, value).apply()

    /**
     * Server base URL, normalised (no trailing slash). v0.45: there is no compiled-in
     * default — blank means "not configured" and stays blank (the address is typed by
     * the user). A value saved by an older build is returned unchanged, so existing
     * installs keep working.
     */
    var baseUrl: String
        get() = AiSuggestionsProtocol.normalizeBaseUrl(prefs.getString(KEY_BASE_URL, null).orEmpty())
        set(value) = prefs.edit()
            .putString(KEY_BASE_URL, AiSuggestionsProtocol.normalizeBaseUrl(value))
            .apply()

    /** True when a token is stored. Does NOT decrypt, so it is main-thread safe. */
    val hasToken: Boolean
        get() = tokenCache?.isNotBlank() == true || !prefs.getString(KEY_TOKEN, null).isNullOrBlank()

    /**
     * Bearer token issued for this phone. Encrypted at rest; decrypting performs
     * Keystore IPC — read it on an IO thread only. Never log this value.
     */
    var token: String
        get() {
            tokenCache?.let { return it }
            val stored = prefs.getString(KEY_TOKEN, null)
            if (stored.isNullOrBlank()) return ""
            val value = if (stored.startsWith(ENC_PREFIX)) {
                SecureStore.decrypt(stored.removePrefix(ENC_PREFIX)).orEmpty()
            } else {
                // Legacy/plaintext value (or a future import): re-encrypt transparently.
                storeEncrypted(KEY_TOKEN, stored)
                stored
            }
            tokenCache = value
            return value
        }
        set(value) {
            val clean = value.trim().filterNot { it == '\r' || it == '\n' }
            tokenCache = clean
            if (clean.isBlank()) {
                prefs.edit().remove(KEY_TOKEN).apply()
            } else {
                storeEncrypted(KEY_TOKEN, clean)
            }
        }

    fun clearToken() {
        tokenCache = ""
        prefs.edit().remove(KEY_TOKEN).apply()
    }

    /**
     * True when the row is allowed to fetch: enabled + a stored token + an https URL.
     * Safe to call from composition (no Keystore IPC).
     */
    val isConfigured: Boolean
        get() = enabled && hasToken && AiSuggestionsProtocol.isHttpsBaseUrl(baseUrl)

    /**
     * Reads the secret config. Performs Keystore IPC for the token — IO threads only.
     * Used by [AiSuggestionsClient]; kept separate from [isConfigured] on purpose.
     */
    fun readConfig(): AiSuggestionsConfig =
        AiSuggestionsConfig(enabled = enabled, baseUrl = baseUrl, token = token)

    // ── Last-suggestion cache (encrypted, keyed by conversation) ──────────────

    /**
     * Remembers the last fetched list for this exact conversation+inbound so a reopen
     * paints instantly while the live fetch runs. Encrypted: the text may contain a card
     * number. Best-effort — if the Keystore refuses, nothing is cached (fail closed).
     */
    fun saveCached(phone: String, lastInboundId: Long, suggestions: List<AiSuggestion>) {
        if (phone.isBlank() || lastInboundId <= 0L || suggestions.isEmpty()) return
        val payload = AiSuggestionsProtocol.buildCacheBody(phone, lastInboundId, suggestions)
        val encrypted = SecureStore.encrypt(payload) ?: return
        prefs.edit().putString(KEY_CACHE, encrypted).apply()
    }

    /** IO thread only (Keystore decrypt). Empty on mismatch/malformed/unavailable. */
    fun cachedFor(phone: String, lastInboundId: Long): List<AiSuggestion> {
        val encrypted = prefs.getString(KEY_CACHE, null) ?: return emptyList()
        val payload = SecureStore.decrypt(encrypted) ?: return emptyList()
        return AiSuggestionsProtocol.parseCache(payload, phone, lastInboundId)
    }

    fun clearCache() {
        prefs.edit().remove(KEY_CACHE).apply()
    }

    // ── Encryption helper (same dedicated-keystore-thread pattern as GatewayPreferences) ──

    private fun storeEncrypted(key: String, plainValue: String) {
        // Cipher.init performs binder IPC; keep it off the shared Room/dispatcher threads.
        // The in-memory @Volatile cache in the setter makes the value readable at once.
        val future = SecureStore.encryptAsync(plainValue)
        Thread {
            try {
                val encrypted = future.get()
                if (encrypted != null) {
                    prefs.edit().putString(key, ENC_PREFIX + encrypted).apply()
                } else {
                    android.util.Log.e("AiSuggestPrefs", "SecureStore unavailable — token not persisted (fail closed)")
                }
            } catch (e: Exception) {
                android.util.Log.e("AiSuggestPrefs", "Encryption failed")
            }
        }.start()
    }
}