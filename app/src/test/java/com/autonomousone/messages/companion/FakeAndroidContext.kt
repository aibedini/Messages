package com.autonomousone.messages.companion

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences

/** Just enough Context for the gateway's preference-backed entry points; records what they touch. */
class FakeAndroidContext : ContextWrapper(null) {
    val opened = mutableListOf<String>()
    var serviceStarts = 0
    private val files = mutableMapOf<String, MemoryPreferences>()

    override fun getApplicationContext(): Context = this

    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        opened += name
        return files.getOrPut(name) { MemoryPreferences() }
    }

    override fun startService(service: Intent?): ComponentName? {
        serviceStarts++
        return null
    }

    /** The gateway's own file, without recording the access. */
    fun gatewayPrefs(): SharedPreferences = files.getOrPut("sms_gateway_prefs") { MemoryPreferences() }
}

@Suppress("UNCHECKED_CAST")
class MemoryPreferences : SharedPreferences {
    private val values = mutableMapOf<String, Any?>()

    override fun getAll(): Map<String, *> = values
    override fun getString(key: String, defValue: String?) = values[key] as String? ?: defValue
    override fun getStringSet(key: String, defValues: Set<String>?) = values[key] as Set<String>? ?: defValues
    override fun getInt(key: String, defValue: Int) = values[key] as Int? ?: defValue
    override fun getLong(key: String, defValue: Long) = values[key] as Long? ?: defValue
    override fun getFloat(key: String, defValue: Float) = values[key] as Float? ?: defValue
    override fun getBoolean(key: String, defValue: Boolean) = values[key] as Boolean? ?: defValue
    override fun contains(key: String) = key in values
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val changes = mutableListOf<() -> Unit>()
        private fun put(key: String, value: Any?) = apply { changes += { values[key] = value } }
        override fun putString(key: String, value: String?) = put(key, value)
        override fun putStringSet(key: String, value: Set<String>?) = put(key, value)
        override fun putInt(key: String, value: Int) = put(key, value)
        override fun putLong(key: String, value: Long) = put(key, value)
        override fun putFloat(key: String, value: Float) = put(key, value)
        override fun putBoolean(key: String, value: Boolean) = put(key, value)
        override fun remove(key: String) = apply { changes += { values.remove(key) } }
        override fun clear() = apply { changes += { values.clear() } }
        override fun commit(): Boolean {
            changes.forEach { it() }
            changes.clear()
            return true
        }

        override fun apply() {
            commit()
        }
    }
}
