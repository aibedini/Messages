package com.autonomousone.messages.companion.send

import android.content.Context
import com.autonomousone.messages.companion.CompanionBarrier
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.CompanionUnlinker
import com.autonomousone.messages.companion.LinkEndedException
import com.autonomousone.messages.companion.crypto.CommandEncryptionException
import com.autonomousone.messages.companion.crypto.CommandEncryptor
import com.autonomousone.messages.companion.data.MirrorMeta
import com.autonomousone.messages.companion.data.MirrorOutbox
import com.autonomousone.messages.companion.data.OutboxStore
import com.autonomousone.messages.companion.data.PhoneMirrorDatabase
import com.autonomousone.messages.companion.net.ApiResult
import com.autonomousone.messages.companion.net.CompanionApi
import com.autonomousone.messages.sync.SenderIdentity
import com.autonomousone.messages.sync.SenderKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID

sealed interface SendAdmission {
    data class Queued(val clientMessageId: String) : SendAdmission
    data class Rejected(val reason: SendRejection) : SendAdmission
}

/** The command routes of [CompanionApi]. */
interface SendApi {
    suspend fun commandKey(): ApiResult<JSONObject>
    suspend fun createCommand(body: JSONObject): ApiResult<JSONObject>
    suspend fun command(id: String): ApiResult<JSONObject>
}

class SendSession(val deviceId: String, val api: SendApi, val canSend: Boolean, val canMarkRead: Boolean)

/**
 * Sends through the phone (port of the send path of `App.tsx` and `commandOutbox.ts`).
 *
 * One press is one SMS:
 * - [send] only writes the outbox row; [flush] does the network work, one pass at a time.
 * - The encrypted payload and its idempotency key are saved before the first POST and reused for
 *   every attempt, so the server and the phone see one command. A row is never encrypted again.
 * - A row not accepted within a day of the press is not sent any more.
 * - [retry] makes a new message only when the phone surely did not send the old one.
 */
class PhoneLineSender(
    private val barrier: CompanionBarrier,
    private val store: OutboxStore,
    /** The phone's lines; [refresh] asks for current ones. */
    private val lines: suspend (refresh: Boolean) -> PhoneLinesState,
    private val openSession: () -> SendSession?,
    private val onRevoked: suspend (deviceId: String) -> Unit,
    /** Arranges a [flush] for a new row. */
    private val onQueued: () -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    private val flushing = Mutex()
    /** The end of the server's last 429 window. */
    private var blockedUntil = 0L

    private class Revoked : Exception()

    private class CommandKey(val deviceId: String, val key: String, val format: String?)

    private class Pass(var posting: Boolean, var key: CommandKey? = null)

    // ── admission ────────────────────────────────────────────────────────

    suspend fun send(conversationId: String, body: String, line: LineChoice): SendAdmission =
        withContext(Dispatchers.IO) {
            try {
                admit(conversationId, body, line)
            } catch (e: CancellationException) {
                throw e
            } catch (e: LinkEndedException) {
                SendAdmission.Rejected(SendRejection.NOT_LINKED)
            } catch (e: Exception) {
                SendAdmission.Rejected(SendRejection.STORAGE)
            }
        }

    private suspend fun admit(conversationId: String, body: String, line: LineChoice): SendAdmission {
        fun no(reason: SendRejection) = SendAdmission.Rejected(reason)
        val session = openSession() ?: return no(SendRejection.NOT_LINKED)
        if (body.isBlank()) return no(SendRejection.EMPTY_BODY)
        val conversation = store.conversation(conversationId)?.takeUnless { it.tombstone }
        val recipient = conversation?.address?.trim().orEmpty()
        if (conversation == null || recipient.isEmpty()) return no(SendRejection.NO_RECIPIENT)
        val kind = SenderIdentity.classify(recipient, null)
        if (kind == SenderKind.ALPHANUMERIC || kind == SenderKind.UNKNOWN) return no(SendRejection.NOT_REPLYABLE)
        if (!session.canSend) return no(SendRejection.SEND_NOT_ALLOWED)
        val pinned = conversation.preferredSimRef
        val phone = lines(pinned != null || line is LineChoice.Sim)
        val simRef = when (val route = LineRouting.route(phone, pinned, line)) {
            is LineRouting.Route.Blocked -> return no(route.reason)
            is LineRouting.Route.Send -> route.simRef
        }
        val threadId = conversation.androidThreadId?.takeIf { it > 0 }
            ?: return no(SendRejection.THREAD_UNAVAILABLE)
        if (phone.presence == Presence.NEVER_SEEN) return no(SendRejection.PHONE_NEVER_SEEN)

        val now = clock()
        val row = MirrorOutbox(
            clientMessageId = newId(), conversationId = conversationId, recipient = recipient, body = body,
            simRef = simRef, androidThreadId = threadId, idempotencyKey = null, payload = null,
            targetAgentId = null, commandId = null, state = OutboxState.QUEUED, errorCode = null,
            createdAt = now, updatedAt = now,
        )
        barrier.commit(session.deviceId) { store.putOutbox(row) }
        onQueued()
        return SendAdmission.Queued(row.clientMessageId)
    }

    // ── what the user does with a row ────────────────────────────────────

    /**
     * Sends a failed message again under a new id. Refused (false) unless the phone surely did not
     * send it; a row still waiting is left to [flush].
     */
    suspend fun retry(clientMessageId: String): Boolean = onRow(clientMessageId) { row ->
        if (!SendStatus.of(row, store.messageByClientId(clientMessageId)).canRetry) return@onRow false
        val now = clock()
        store.replaceOutbox(
            clientMessageId,
            row.copy(
                clientMessageId = newId(), idempotencyKey = null, payload = null, targetAgentId = null,
                commandId = null, state = OutboxState.QUEUED, errorCode = null, createdAt = now, updatedAt = now,
            ),
        )
        true
    }.also { if (it) onQueued() }

    /** Removes a row, unless it could still be sent after being removed (false then). */
    suspend fun discard(clientMessageId: String): Boolean = onRow(clientMessageId) { row ->
        if (row.state in OutboxState.PENDING && row.state != OutboxState.QUEUED) return@onRow false
        store.deleteOutbox(clientMessageId)
        true
    }

    private suspend fun onRow(clientMessageId: String, change: suspend (MirrorOutbox) -> Boolean): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val session = openSession() ?: return@withContext false
                barrier.commit(session.deviceId) { store.outbox(clientMessageId)?.let { change(it) } ?: false }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
        }

    // ── the network ──────────────────────────────────────────────────────

    /**
     * Posts what waits and asks what became of what was posted.
     *
     * @return false while something still waits for the server or the phone.
     */
    suspend fun flush(): Boolean {
        var revoked: String? = null
        val done = try {
            flushing.withLock {
                withContext(Dispatchers.IO) {
                    val session = openSession() ?: return@withContext true
                    barrier.cancellable {
                        try {
                            drain(session)
                        } catch (e: Revoked) {
                            revoked = session.deviceId
                            true
                        } catch (e: LinkEndedException) {
                            true
                        }
                    } ?: true
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        revoked?.let { runCatching { onRevoked(it) } }
        return done
    }

    private suspend fun drain(session: SendSession): Boolean {
        val pass = Pass(posting = clock() >= blockedUntil)
        for (row in store.allOutbox()) {
            val message = store.messageByClientId(row.clientMessageId)?.takeIf { it.direction == "out" }
            when {
                // The synced message takes the row's place; a failed one keeps it for retry.
                message != null && message.status != SendStatus.FAILED_STATUS ->
                    barrier.commit(session.deviceId) { store.deleteOutbox(row.clientMessageId) }
                message != null -> if (row.state != OutboxState.FAILED) {
                    fail(session, row, "MESSAGE_FAILED")
                }
                row.state == OutboxState.ACCEPTED || row.state == OutboxState.SENDING -> poll(session, row)
                row.state == OutboxState.QUEUED || row.state == OutboxState.POSTING -> submit(session, pass, row)
            }
        }
        return store.allOutbox().none { it.state in OutboxState.PENDING }
    }

    private suspend fun submit(session: SendSession, pass: Pass, row: MirrorOutbox) {
        val expired = clock() - row.createdAt >= TTL_MS
        if (expired && row.state == OutboxState.QUEUED) return fail(session, row, EXPIRED)
        // Later messages never overtake one that has to wait.
        if (!pass.posting) return
        val sealed = if (row.payload != null) row else encrypt(session, pass, row) ?: return
        val mayExist = sealed.state == OutboxState.POSTING
        // Null: discarded meanwhile.
        val posting = update(session, row) { it.copy(state = OutboxState.POSTING) } ?: return
        // An expired row is posted only to learn whether the server has it: if not, the command it
        // creates has already expired and the phone never gets it.
        val result = session.api.createCommand(
            commandBody(
                "SEND_SMS", posting.payload!!, posting.idempotencyKey!!, posting.targetAgentId!!,
            ).put("expiresAt", if (expired) 1L else posting.createdAt + TTL_MS),
        )
        when (result) {
            is ApiResult.Ok -> {
                val commandId = result.value.opt("commandId") as? String
                if (commandId.isNullOrEmpty()) {
                    pass.posting = false
                } else if (expired && result.value.opt("created") == true) {
                    fail(session, posting, EXPIRED)
                } else {
                    val accepted = update(session, posting) {
                        it.copy(commandId = commandId, state = OutboxState.ACCEPTED, errorCode = null)
                    } ?: return
                    // A replay can find a command that is already further on.
                    if (result.value.opt("state") != "QUEUED") poll(session, accepted)
                }
            }
            ApiResult.Revoked -> throw Revoked()
            is ApiResult.Http -> if (isRefusal(result)) {
                // A refusal says nothing about an earlier attempt whose reply was lost.
                val unsure = mayExist || result.code?.startsWith("idempotency") == true
                update(session, posting) {
                    it.copy(
                        state = if (unsure) OutboxState.UNCONFIRMED else OutboxState.FAILED,
                        errorCode = result.code ?: "REFUSED",
                    )
                }
            } else {
                if (result.status == 429) blockedUntil = clock() + (result.retryAfterMs ?: RATE_WINDOW_MS)
                pass.posting = false
            }
            ApiResult.SnapshotRequired, is ApiResult.Network -> pass.posting = false
        }
    }

    /** Saves the payload and key before anything is posted. */
    private suspend fun encrypt(session: SendSession, pass: Pass, row: MirrorOutbox): MirrorOutbox? {
        val key = pass.key ?: when (val result = session.api.commandKey()) {
            is ApiResult.Ok -> commandKey(result.value)
            ApiResult.Revoked -> throw Revoked()
            is ApiResult.Http -> {
                if (isRefusal(result)) {
                    fail(session, row, result.code ?: "COMMAND_KEY_UNAVAILABLE")
                    return null
                }
                null
            }
            else -> null
        }
        if (key == null) {
            pass.posting = false
            return null
        }
        pass.key = key
        val idempotencyKey = newId()
        val payload = JSONObject().put("type", "SEND_SMS").put("phone", row.recipient).put("body", row.body)
            .put("clientMessageId", row.clientMessageId).put("androidThreadId", row.androidThreadId)
        if (row.simRef != null) payload.put("simRef", row.simRef)
        val sealed = try {
            CommandEncryptor.encrypt(key.key, key.format, "SEND_SMS", idempotencyKey, payload)
        } catch (e: CommandEncryptionException) {
            fail(session, row, e.code)
            return null
        }
        return update(session, row) {
            if (it.payload != null) it
            else it.copy(payload = sealed, idempotencyKey = idempotencyKey, targetAgentId = key.deviceId)
        }
    }

    private suspend fun poll(session: SendSession, row: MirrorOutbox) {
        val commandId = row.commandId ?: return
        when (val result = session.api.command(commandId)) {
            is ApiResult.Ok -> {
                val (state, error) = outcome(result.value) ?: return
                if (state != row.state) update(session, row) { it.copy(state = state, errorCode = error) }
            }
            ApiResult.Revoked -> throw Revoked()
            is ApiResult.Http -> if (result.status == 404 && result.code == "command_not_found") {
                update(session, row) { it.copy(state = OutboxState.UNCONFIRMED, errorCode = result.code) }
            }
            ApiResult.SnapshotRequired, is ApiResult.Network -> Unit
        }
    }

    /** The outbox state and error for a command row; null for a state this build does not know. */
    private fun outcome(command: JSONObject): Pair<String, String?>? = when (command.opt("state")) {
        "QUEUED", "DELIVERED_TO_AGENT" -> OutboxState.ACCEPTED to null
        "ACCEPTED_BY_AGENT", "EXECUTING" -> OutboxState.SENDING to null
        "COMPLETED" -> OutboxState.SENT to null
        "FAILED" -> {
            // Only results the phone gives before or instead of a send. An interrupted one is not.
            val reason = command.opt("result") as? String
            val unsent = reason != null &&
                (reason in UNSENT_RESULTS || UNSENT_PREFIXES.any(reason::startsWith))
            if (unsent) OutboxState.FAILED to reason!!.substringBefore(':')
            else OutboxState.UNCONFIRMED to "PHONE_UNCONFIRMED"
        }
        // Never claimed by the phone means never sent.
        "EXPIRED" -> {
            val unclaimed = (command.opt("claimGeneration") as? Number)?.toInt() == 0
            (if (unclaimed) OutboxState.FAILED else OutboxState.UNCONFIRMED) to EXPIRED
        }
        else -> null
    }

    private suspend fun update(
        session: SendSession,
        row: MirrorOutbox,
        change: (MirrorOutbox) -> MirrorOutbox,
    ): MirrorOutbox? = barrier.commit(session.deviceId) {
        store.outbox(row.clientMessageId)?.let { current ->
            change(current).copy(updatedAt = clock()).also { store.putOutbox(it) }
        }
    }

    private suspend fun fail(session: SendSession, row: MirrorOutbox, code: String) {
        update(session, row) { it.copy(state = OutboxState.FAILED, errorCode = code) }
    }

    private fun commandKey(json: JSONObject): CommandKey? {
        val deviceId = (json.opt("deviceId") as? String)?.takeIf { it.isNotEmpty() } ?: return null
        val key = (json.opt("encryptionPublicKey") as? String)?.takeIf { it.isNotEmpty() } ?: return null
        return CommandKey(deviceId, key, json.opt("encryptionPublicKeyFormat") as? String)
    }

    private fun commandBody(type: String, payload: String, idempotencyKey: String, target: String) =
        JSONObject().put("type", type).put("payload", payload).put("idempotencyKey", idempotencyKey)
            .put("targetAgentId", target).put("encoding", "envelope.v1")
            .put("schemaVersion", 1).put("cryptoVersion", 1)

    private fun isRefusal(result: ApiResult.Http) =
        result.status in 400..499 && result.status != 408 && result.status != 425 && result.status != 429

    // ── mark read ────────────────────────────────────────────────────────

    /**
     * Clears the badge here and asks the phone to mark the thread read. An ask that does not reach
     * the server is made again the next time.
     */
    suspend fun markRead(conversationId: String) {
        var revoked: String? = null
        try {
            withContext(Dispatchers.IO) {
                val session = openSession()?.takeIf { it.canMarkRead } ?: return@withContext
                barrier.cancellable {
                    try {
                        tellRead(session, conversationId)
                    } catch (e: Revoked) {
                        revoked = session.deviceId
                    }
                }
            }
            revoked?.let { onRevoked(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Nothing is owed that the next visit does not redo.
        }
    }

    private suspend fun tellRead(session: SendSession, conversationId: String) {
        val owedKey = READ_PENDING_PREFIX + conversationId
        val owed = barrier.commit(session.deviceId) {
            val conversation = store.conversation(conversationId) ?: return@commit false
            if (conversation.unreadCount == 0) return@commit store.meta(owedKey) != null
            store.putConversation(
                conversation.copy(unreadCount = 0, readAtMs = maxOf(conversation.readAtMs, conversation.lastAt)),
            )
            store.putMeta(MirrorMeta(owedKey, "1"))
            true
        }
        if (!owed) return
        val key = when (val result = session.api.commandKey()) {
            is ApiResult.Ok -> commandKey(result.value)
            ApiResult.Revoked -> throw Revoked()
            else -> null
        } ?: return
        val idempotencyKey = newId()
        val sealed = CommandEncryptor.encrypt(
            key.key, key.format, "MARK_THREAD_READ", idempotencyKey,
            JSONObject().put("type", "MARK_THREAD_READ").put("conversationId", conversationId),
        )
        val body = commandBody("MARK_THREAD_READ", sealed, idempotencyKey, key.deviceId)
        when (session.api.createCommand(body)) {
            is ApiResult.Ok -> barrier.commit(session.deviceId) { store.deleteMeta(owedKey) }
            ApiResult.Revoked -> throw Revoked()
            else -> Unit
        }
    }

    companion object {
        /** The server's and the phone's life of a command; here counted from the press. */
        private const val TTL_MS = 24 * 3_600_000L
        private const val RATE_WINDOW_MS = 60_000L
        private const val LINES_TIMEOUT_MS = 5_000L
        private const val EXPIRED = "EXPIRED"
        private const val READ_PENDING_PREFIX = "read.pending:"
        private val UNSENT_RESULTS = setOf("SMS_SEND_FAILED", "SIM_NOT_AVAILABLE", "UNSUPPORTED_COMMAND_TYPE")
        private val UNSENT_PREFIXES = listOf("deferred:", "protocol_error:")

        @Volatile private var instance: PhoneLineSender? = null

        fun get(context: Context): PhoneLineSender = instance ?: synchronized(this) {
            val app = context.applicationContext
            instance ?: run {
                val phoneLines = PhoneLines.get(app)
                PhoneLineSender(
                    barrier = CompanionBarrier.get(app),
                    store = PhoneMirrorDatabase.get(app).dao(),
                    lines = { refresh ->
                        (if (refresh) withTimeoutOrNull(LINES_TIMEOUT_MS) { phoneLines.refresh() } else null)
                            ?: phoneLines.current()
                    },
                    openSession = { open(CompanionState.get(app)) },
                    onRevoked = { CompanionUnlinker.get(app).unlink(it, notifyServer = false) },
                    onQueued = { OutboxWorker.enqueue(app) },
                ).also { instance = it }
            }
        }

        /** Null unless linked. Blocking: reads the Keystore. */
        private fun open(state: CompanionState): SendSession? {
            if (!state.isLinked) return null
            val api = CompanionApi(checkNotNull(state.serverOrigin) { "The link cannot be read" }, state::token)
            return SendSession(
                deviceId = checkNotNull(state.deviceId) { "The link cannot be read" },
                api = object : SendApi {
                    override suspend fun commandKey() = api.commandKey()
                    override suspend fun createCommand(body: JSONObject) = api.createCommand(body)
                    override suspend fun command(id: String) = api.command(id)
                },
                canSend = "SEND_MESSAGES" in state.capabilities,
                canMarkRead = "MARK_READ" in state.capabilities,
            )
        }
    }
}
