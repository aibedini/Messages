package com.autonomousone.messages.companion.notify

/** The phone conversation on screen, if any. Locked behind the app lock it is not on screen. */
object OpenPhoneThread {
    @Volatile var id: String? = null
        private set

    fun shown(conversationId: String) {
        id = conversationId
    }

    /** Only the one that is open: during a transition the next thread may already have taken over. */
    fun hidden(conversationId: String) {
        if (id == conversationId) id = null
    }
}
