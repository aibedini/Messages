package com.autonomousone.messages.companion.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Which tab a linked tablet is on, kept across restarts and seen by every screen at once. */
class PhoneSpaceStore private constructor(private val prefs: SharedPreferences) {

    private val mutable = MutableStateFlow(Space.remembered(prefs.getString(KEY, null)))
    val selected: StateFlow<Space> = mutable.asStateFlow()

    fun select(space: Space) {
        mutable.value = space
        prefs.edit { putString(KEY, space.name) }
    }

    /** A new link opens on the phone's tab, whatever the old one was left on. */
    fun clear() {
        mutable.value = Space.remembered(null)
        prefs.edit().remove(KEY).apply()
    }

    companion object {
        private const val KEY = "space"

        @Volatile private var instance: PhoneSpaceStore? = null

        fun get(context: Context): PhoneSpaceStore = instance ?: synchronized(this) {
            instance ?: PhoneSpaceStore(
                context.applicationContext.getSharedPreferences("companion_ui", Context.MODE_PRIVATE),
            ).also { instance = it }
        }
    }
}
