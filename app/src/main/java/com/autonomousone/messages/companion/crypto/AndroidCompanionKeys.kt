package com.autonomousone.messages.companion.crypto

import android.content.Context
import com.autonomousone.messages.utils.SecureStore

/**
 * [SoftwareCompanionKeys] kept through [SecureStore], in a preferences file of their own, apart from
 * the gateway's `DeviceIdentity` keys. Touches the Keystore: call off the main thread.
 */
class AndroidCompanionKeys(context: Context) : SoftwareCompanionKeys(PreferencesRows(context.applicationContext))

private class PreferencesRows(private val context: Context) : KeyStoreRows {
    private val prefs by lazy { context.getSharedPreferences("companion_keys", Context.MODE_PRIVATE) }

    override fun load(): Map<String, String>? {
        val all = prefs.all
        if (all.isEmpty()) return null
        return all.mapValues { (_, sealed) ->
            checkNotNull(SecureStore.decrypt(sealed as String)) { "Stored device keys cannot be read" }
        }
    }

    override fun save(rows: Map<String, String>) {
        val editor = prefs.edit().clear()
        rows.forEach { (name, value) ->
            editor.putString(name, checkNotNull(SecureStore.encrypt(value)) { "Device keys cannot be protected" })
        }
        check(editor.commit()) { "Device keys could not be saved" }
    }

    override fun clear() {
        check(prefs.edit().clear().commit()) { "Device keys could not be removed" }
    }
}
