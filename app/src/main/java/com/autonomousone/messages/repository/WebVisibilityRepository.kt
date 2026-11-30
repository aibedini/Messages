package com.autonomousone.messages.repository

import android.content.Context
import com.autonomousone.messages.data.MessagesDatabase
import com.autonomousone.messages.data.TelephonySyncCoordinator
import com.autonomousone.messages.gateway.WebhookEngine
import com.autonomousone.messages.messaging.MessagingPreferences

/**
 * "Hide from web" — the phone-side authority for one conversation/contact's web visibility.
 *
 * The preference is stored here (address aliases + opaque conversation id), and the coordinator
 * performs the durable sync consequences: suppress future events and queue `CONVERSATION_DELETED`
 * for the web replica. Hiding does NOT delete anything from this phone.
 *
 * v0.48: after the durable local decision the repository also fires ONE best-effort signed
 * visibility event (conversation_hidden / conversation_shown) to the configured local webhook, so
 * GOD AI can delete its web copy and gate future live inbound events. That POST is never awaited,
 * never retried and carries no message content; the local decision remains local-first.
 */
class WebVisibilityRepository private constructor(private val context: Context) {

    private val prefs = MessagingPreferences(context.applicationContext)

    companion object {
        @Volatile
        private var instance: WebVisibilityRepository? = null

        fun get(context: Context): WebVisibilityRepository =
            instance ?: synchronized(this) {
                instance ?: WebVisibilityRepository(context.applicationContext).also {
                    instance = it
                }
            }
    }

    /** True when any spelling of [address] is hidden from the web companion. */
    fun isHidden(address: String): Boolean = prefs.isHiddenFromWebAddress(address)

    /**
     * True when [threadId] belongs to a conversation hidden from the web.
     *
     * Used by the live-inbound webhook gate. It reads the already-mapped opaque conversation id
     * only: it never mints a mapping for a thread that never synced, and it takes the prefs fast
     * path (no hidden conversations at all) before touching the database.
     */
    suspend fun isHiddenThread(threadId: Long): Boolean {
        if (threadId <= 0L) return false
        if (prefs.hiddenFromWebConversations().isEmpty()) return false
        val conversationId = MessagesDatabase.get(context)
            .remoteConversationMapDao()
            .getByThreadId(threadId)
            ?.conversationId
            ?: return false
        return prefs.isHiddenFromWebConversation(conversationId)
    }

    /**
     * Hides or shows [threadId] on the web companion.
     *
     * @return true when the local decision and its control event were durably written.
     */
    suspend fun setHidden(threadId: Long, address: String, hidden: Boolean): Boolean {
        val durable = TelephonySyncCoordinator.get(context)
            .setConversationWebVisibility(threadId, address, hidden)
        if (durable) {
            // Local-first: the durable decision + control event are already written, so the
            // notification is fire-and-forget and can never block or fail the user action.
            WebhookEngine.sendVisibilityWebhook(context, address, hidden)
        }
        return durable
    }
}
