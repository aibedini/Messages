package com.autonomousone.messages.companion.ui

import java.util.concurrent.ConcurrentHashMap

/** Unsent text to the phone's contacts, in memory only; it ends with the link. */
object PhoneDrafts {
    private val drafts = ConcurrentHashMap<String, String>()

    fun get(conversationId: String): String = drafts[conversationId].orEmpty()

    fun set(conversationId: String, text: String) {
        if (text.isEmpty()) drafts.remove(conversationId) else drafts[conversationId] = text
    }

    fun clear() = drafts.clear()
}
