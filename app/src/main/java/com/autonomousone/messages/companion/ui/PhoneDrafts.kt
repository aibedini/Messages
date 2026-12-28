package com.autonomousone.messages.companion.ui

import com.autonomousone.messages.companion.send.SendRejection
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap

/** What one conversation's composer is doing, whichever screen looks at it. */
data class Composing(
    val draft: String = "",
    /** A send or a hand-off is on its way: its text has left the composer and nothing else starts. */
    val inFlight: Boolean = false,
    val rejection: SendRejection? = null,
    /** A retry, delete or hand-off did not work. */
    val failed: Boolean = false,
    /** A retry named a SIM that has left the phone: another line has to be chosen. */
    val simGone: Boolean = false,
    /** The row of the last message queued, so that the view can show it. */
    val sentId: String? = null,
)

class PhoneCompose {
    val state = MutableStateFlow(Composing())

    /** A finished hand-off, for the screen that is open then; nobody else is taken anywhere later. */
    val routes = MutableSharedFlow<String>(extraBufferCapacity = 1)

    /** Rows with a retry or a delete running. */
    val busyRows: MutableSet<String> = ConcurrentHashMap.newKeySet()
}

/** Unsent text to the phone's contacts, in memory only; it ends with the link. */
object PhoneDrafts {
    private val composers = ConcurrentHashMap<String, PhoneCompose>()

    fun of(conversationId: String): PhoneCompose = composers.getOrPut(conversationId) { PhoneCompose() }

    fun get(conversationId: String): String = composers[conversationId]?.state?.value?.draft.orEmpty()

    fun set(conversationId: String, text: String) {
        of(conversationId).state.update { it.copy(draft = text) }
    }

    /** What is still on its way ends in a composer nobody will see again. */
    fun clear() = composers.clear()
}
