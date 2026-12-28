package com.autonomousone.messages.companion.crypto

import android.content.Context
import com.autonomousone.messages.companion.LinkRows
import com.autonomousone.messages.utils.SecureStore

/**
 * [SoftwareCompanionKeys] kept through [SecureStore], in a preferences file of their own, apart from
 * the gateway's `DeviceIdentity` keys. One instance per process ([get]), so there is one identity and
 * [wipe] holds everywhere. Touches the Keystore: call off the main thread.
 */
class AndroidCompanionKeys private constructor(context: Context) :
    SoftwareCompanionKeys(PreferencesRows(context, "companion_keys")) {

    companion object {
        @Volatile private var instance: AndroidCompanionKeys? = null

        fun get(context: Context): AndroidCompanionKeys = instance ?: synchronized(this) {
            instance ?: AndroidCompanionKeys(context.applicationContext).also { instance = it }
        }
    }
}

/** Rows sealed with [SecureStore] in one preferences file, replaced in a single commit. */
internal class PreferencesRows(private val context: Context, private val file: String) : LinkRows {
    private val prefs by lazy { context.getSharedPreferences(file, Context.MODE_PRIVATE) }

    override fun present(): Boolean = prefs.all.isNotEmpty()

    override fun unlinking(): Boolean = prefs.getBoolean(UNLINKING, false)

    override fun markUnlinking() {
        check(prefs.edit().putBoolean(UNLINKING, true).commit()) { "Unlink could not be recorded" }
    }

    override fun load(): Map<String, String>? {
        val all = prefs.all.filterKeys { it != UNLINKING }
        if (all.isEmpty()) return null
        return all.mapValues { (_, sealed) ->
            checkNotNull(SecureStore.decrypt(sealed as String)) { "Stored secrets cannot be read" }
        }
    }

    override fun save(rows: Map<String, String>) {
        val editor = prefs.edit().clear()
        rows.forEach { (name, value) ->
            editor.putString(name, checkNotNull(SecureStore.encrypt(value)) { "Secrets cannot be protected" })
        }
        check(editor.commit()) { "Secrets could not be saved" }
    }

    override fun clear() {
        prefs.all.values.filterIsInstance<String>().forEach(SecureStore::forget)
        check(prefs.edit().clear().commit()) { "Secrets could not be removed" }
    }

    private companion object {
        /** A plain flag beside the sealed rows: it must be readable when the Keystore is not. */
        const val UNLINKING = "unlinking"
    }
}
