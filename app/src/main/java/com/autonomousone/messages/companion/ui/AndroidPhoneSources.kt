package com.autonomousone.messages.companion.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.data.PhoneMirrorDatabase
import com.autonomousone.messages.companion.send.LineChoice
import com.autonomousone.messages.companion.send.PhoneLineSender
import com.autonomousone.messages.companion.send.PhoneLines
import com.autonomousone.messages.companion.send.PhoneLinesState
import com.autonomousone.messages.companion.sync.PhoneMirrorSync
import com.autonomousone.messages.messaging.SimDiscoveryResult
import com.autonomousone.messages.messaging.SimManager
import com.autonomousone.messages.navigation.ExternalComposeResolver
import com.autonomousone.messages.navigation.ExternalComposeTarget
import com.autonomousone.messages.navigation.Screen
import com.autonomousone.messages.onboarding.DeviceSms
import com.autonomousone.messages.repository.DraftRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/** What this tablet last heard of the phone's lines, then news while collected. */
private fun phoneLines(context: Context): Flow<PhoneLinesState> = flow {
    val lines = PhoneLines.get(context)
    emit(lines.current())
    emitAll(lines.observe())
}.flowOn(Dispatchers.IO)

/**
 * The foreground's use of the existing entry points: sync until a pass has nothing left, then the
 * outbox. Arrivals are left unconfirmed, for whoever notifies.
 */
private suspend fun refreshPhoneSpace(context: Context) = withContext(Dispatchers.IO) {
    try {
        val sync = PhoneMirrorSync.get(context)
        var passes = 0
        while (sync.sync("foreground").moreToDo && ++passes < MAX_PASSES) Unit
        PhoneLineSender.get(context).flush()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // The sync state carries what the screen shows; the next resume tries again.
    }
}

private const val MAX_PASSES = 20

class AndroidPhoneListSource(context: Context) : PhoneListSource {
    private val app = context.applicationContext
    private val dao = PhoneMirrorDatabase.get(app).dao()

    override fun conversations(limit: Int) = dao.observeConversations(limit)
    override fun lockedHeads(limit: Int) = dao.observeLockedHeads(limit)
    override suspend fun search(query: String) = dao.search(query)
    override suspend fun lockedAmong(ids: List<String>) = dao.lockedAmong(ids)
    override val sync = PhoneMirrorSync.get(app).state
    override val lines = phoneLines(app)
    override suspend fun refresh() {
        refreshPhoneSpace(app)
    }
}

class AndroidPhoneThreadSource(context: Context, private val conversationId: String) : PhoneThreadSource {
    private val app = context.applicationContext
    private val dao = PhoneMirrorDatabase.get(app).dao()

    override fun conversation() = dao.observeConversation(conversationId)
    override fun messages(limit: Int) = dao.observeMessages(conversationId, limit)
    override fun outbox() = dao.observeOutbox(conversationId)
    override val lines = phoneLines(app)
    override val sync = PhoneMirrorSync.get(app).state

    override var draft: String
        get() = drafts[conversationId].orEmpty()
        set(value) {
            if (value.isEmpty()) drafts.remove(conversationId) else drafts[conversationId] = value
        }

    override suspend fun canSend(): Boolean = withContext(Dispatchers.IO) {
        "SEND_MESSAGES" in CompanionState.get(app).capabilities
    }

    override suspend fun tabletSms(): TabletSms = withContext(Dispatchers.IO) {
        when {
            !DeviceSms.isCapable(app) -> TabletSms.NO_SMS
            ContextCompat.checkSelfPermission(app, Manifest.permission.SEND_SMS) !=
                PackageManager.PERMISSION_GRANTED -> TabletSms.NOT_ALLOWED
            // An inventory that cannot be read is left to the tablet's own screen to sort out.
            (SimManager(app).discover() as? SimDiscoveryResult.Available)?.sims?.isEmpty() == true ->
                TabletSms.NO_SMS
            else -> TabletSms.READY
        }
    }

    override suspend fun send(body: String, line: LineChoice) =
        PhoneLineSender.get(app).send(conversationId, body, line)

    override suspend fun retry(clientMessageId: String, confirmed: Boolean) =
        PhoneLineSender.get(app).retry(clientMessageId, confirmed)

    override suspend fun discard(clientMessageId: String) = PhoneLineSender.get(app).discard(clientMessageId)

    override suspend fun markRead() = PhoneLineSender.get(app).markRead(conversationId)

    override suspend fun refresh() {
        refreshPhoneSpace(app)
    }

    override suspend fun handOff(address: String, text: String): String {
        val target = ExternalComposeResolver(app).resolve(address, text)
        val existing = target as? ExternalComposeTarget.ExistingConversation
        val threadId = existing?.threadId ?: 0L
        val store = DraftRepository.get(app)
        val key = DraftRepository.keyFor(threadId, address)
        val draft = handoffDraft(store.get(key), text)
        store.set(key, draft)
        PhoneSpaceStore.get(app).select(Space.TABLET)
        // Named by the tablet's own data only; the phone's contact name stays in the phone space.
        return if (existing != null) {
            Screen.Conversation.createRoute(threadId, address, existing.displayName, draft = draft)
        } else {
            Screen.Conversation.createNewRoute(address, address, draft = draft)
        }
    }

    private companion object {
        val drafts = ConcurrentHashMap<String, String>()
    }
}
