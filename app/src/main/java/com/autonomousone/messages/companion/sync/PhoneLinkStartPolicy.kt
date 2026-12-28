package com.autonomousone.messages.companion.sync

/**
 * Starting the link's foreground service (type `remoteMessaging`: no runtime prerequisite, no time
 * limit, and allowed from a boot receiver).
 *
 * Android 12+ refuses a start from the background unless an exemption applies (boot, app update, a
 * visible activity, no battery optimisation); a worker has none of its own. A refusal is normal:
 * the periodic worker does the work instead.
 */
object PhoneLinkStartPolicy {
    /** The platform knows the `remoteMessaging` type from Android 14; before it no type is named. */
    fun namesType(apiLevel: Int): Boolean = apiLevel >= 34

    /** False when the system refused [start]. `ForegroundServiceStartNotAllowedException` is one. */
    inline fun attempt(start: () -> Unit): Boolean = try {
        start()
        true
    } catch (e: IllegalStateException) {
        false
    } catch (e: SecurityException) {
        false
    }
}
