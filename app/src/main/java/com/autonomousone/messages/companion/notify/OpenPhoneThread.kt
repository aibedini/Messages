package com.autonomousone.messages.companion.notify

/** The phone conversation on screen, if any. Locked behind the app lock it is not on screen. */
object OpenPhoneThread {
    @Volatile var id: String? = null
        private set

    /** False, and nothing is recorded, while the app lock covers it. */
    fun shown(conversationId: String, locked: Boolean): Boolean {
        if (!locked) id = conversationId
        return !locked
    }

    /** Only the one that is open: during a transition the next thread may already have taken over. */
    fun hidden(conversationId: String) {
        if (id == conversationId) id = null
    }
}
