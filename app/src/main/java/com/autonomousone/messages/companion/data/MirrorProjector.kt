package com.autonomousone.messages.companion.data

import com.autonomousone.messages.companion.crypto.SyncEvent
import com.autonomousone.messages.sync.SenderIdentity
import com.autonomousone.messages.sync.SenderKind
import org.json.JSONObject

/**
 * Turns decrypted events into rows (port of `inbox.ts`, `preferred-sim.ts` and the ordering rules of
 * the server's state tables). Every function returns null when there is nothing to write.
 *
 * Order: the phone's `revision` is a hash for most events, so its enqueue order (`sourceOrder`)
 * decides, as on the server. Only events without one fall back to revision, then sequence.
 */
object MirrorProjector {
    val MESSAGE_TYPES = setOf("MESSAGE_CREATED", "MESSAGE_UPDATED", "MESSAGE_STATUS_CHANGED", "MESSAGE_DELETED")
    val CONVERSATION_TYPES = setOf("CONVERSATION_UPSERTED", "CONVERSATION_UPSERT", "CONVERSATION_DELETED")
    val CONTACT_TYPES = setOf("CONTACTS_SNAPSHOT", "CONTACTS_CHANGED")

    private val SIM_REF = Regex("^sim:v1:[0-9a-f]{32}$")

    // ── messages ─────────────────────────────────────────────────────────

    fun apply(event: SyncEvent, payload: JSONObject, current: MirrorMessage?): MirrorMessage? {
        val id = payload.text("messageId") ?: event.messageId ?: event.eventId
        val conversation = event.aggregateId.orEmpty()
        // A deletion is final: the provider row behind a message id never comes back.
        if (current?.tombstone == true) return null
        if (event.type == "MESSAGE_DELETED") {
            return MirrorMessage(
                messageId = id, conversationId = conversation, dateMs = current?.dateMs ?: event.sortKey ?: 0,
                direction = current?.direction.orEmpty(), revision = event.revision ?: 0,
                sequence = event.sequence, sourceOrder = event.sourceOrder, tombstone = true,
            )
        }
        if (current != null && !isNewer(event, current)) return null
        val body = payload.opt("body") as? String
        val known = current?.takeIf { it.direction.isNotEmpty() }
        // A status or read change for a message never seen cannot become a message.
        if (known == null && body == null) return null
        val pending = current?.rawEvent?.takeIf { isNewer(MirrorJson.decode(it), event) }
        return MirrorMessage(
            messageId = id,
            conversationId = conversation,
            direction = when (payload.opt("direction")) {
                "out" -> "out"
                "in" -> "in"
                else -> known?.direction ?: "in"
            },
            body = body ?: known?.body.orEmpty(),
            dateMs = payload.long("dateMs") ?: current?.dateMs?.takeIf { it > 0 } ?: event.createdAt,
            status = payload.long("status")?.toInt() ?: known?.status ?: -1,
            address = payload.text("address") ?: known?.address.orEmpty(),
            contactName = payload.text("contactName") ?: known?.contactName,
            read = payload.opt("read") as? Boolean ?: known?.read ?: false,
            clientMessageId = payload.text("clientMessageId") ?: known?.clientMessageId,
            originCommandId = payload.text("originCommandId") ?: known?.originCommandId,
            simRef = payload.text("simRef") ?: known?.simRef,
            revision = event.revision ?: 0,
            sequence = event.sequence,
            sourceOrder = event.sourceOrder,
            locked = pending != null,
            rawEvent = pending,
        )
    }

    /**
     * Records a message event whose key is not here yet. The readable content and order of [current]
     * stay untouched, so the same event applies once it decrypts.
     */
    fun lock(event: SyncEvent, current: MirrorMessage?): MirrorMessage? {
        if (current?.tombstone == true) return null
        if (current != null && !isNewer(event, current)) return null
        if (current?.rawEvent?.let { !isNewer(event, MirrorJson.decode(it)) } == true) return null
        val base = current ?: MirrorMessage(
            messageId = event.messageId ?: event.eventId,
            conversationId = event.aggregateId.orEmpty(),
            dateMs = event.sortKey?.takeIf { it > 0 } ?: event.createdAt,
        )
        return base.copy(locked = true, rawEvent = MirrorJson.encode(event))
    }

    private fun isNewer(event: SyncEvent, row: MirrorMessage): Boolean =
        // A placeholder that only holds a locked event has no order of its own.
        row.sequence == 0L && row.sourceOrder == 0L ||
            newer(event, row.sourceOrder, row.revision, row.sequence)

    private fun isNewer(event: SyncEvent, other: SyncEvent): Boolean =
        newer(event, other.sourceOrder, other.revision ?: 0, other.sequence)

    private fun newer(event: SyncEvent, order: Long, revision: Long, sequence: Long): Boolean {
        if (event.sourceOrder > 0) return event.sourceOrder > order
        if (order > 0) return false
        val mine = event.revision ?: 0
        return mine > revision || mine == revision && event.sequence > sequence
    }

    // ── conversations ────────────────────────────────────────────────────

    /**
     * True when the conversation's own metadata already accounts for [event]: the phone enqueued the
     * event before the summary that is stored, so its unread count includes it.
     */
    fun coveredByMetadata(event: SyncEvent, row: MirrorConversation): Boolean {
        if (row.sourceOrder > 0) return event.sourceOrder <= row.sourceOrder
        return row.metadataSequence > 0 && event.sourceOrder == 0L && event.sequence <= row.metadataSequence
    }

    /** `CONVERSATION_UPSERTED` / `CONVERSATION_DELETED`; the phone's summary is authoritative. */
    fun applyConversation(event: SyncEvent, payload: JSONObject, current: MirrorConversation?): MirrorConversation? {
        val id = event.aggregateId?.takeIf { it.isNotEmpty() } ?: return null
        if (current != null && coveredByMetadata(event, current)) return null
        val base = (current ?: MirrorConversation(id)).copy(
            metadataSequence = event.sequence,
            sourceOrder = event.sourceOrder,
            lastSequence = maxOf(current?.lastSequence ?: 0, event.sequence),
        )
        if (event.type == "CONVERSATION_DELETED") return base.copy(tombstone = true, preview = "", unreadCount = 0)
        val lastAt = payload.long("lastMessageAt")?.takeIf { it > 0 } ?: base.lastAt
        val unread = payload.long("unreadCount")?.toInt()?.coerceAtLeast(0)
        val source = payload.opt("displayNameSource") as? String
        val address = mergeAddress(base.address, payload.text("address").orEmpty())
        val name = payload.text("displayName")?.takeIf {
            source == "CONTACT" || source == null && it != payload.text("address")
        }
        return base.copy(
            tombstone = false,
            address = address,
            contactName = name ?: base.contactName,
            androidThreadId = payload.long("androidThreadId")?.takeIf { it > 0 } ?: base.androidThreadId,
            preferredSimRef = preferredSim(payload, base.preferredSimRef),
            preview = payload.opt("lastMessagePreview") as? String ?: base.preview,
            lastAt = lastAt,
            unreadCount = unread ?: base.unreadCount,
            readAtMs = if (unread == 0) maxOf(base.readAtMs, lastAt) else base.readAtMs,
        )
    }

    /** Absent keeps, explicit null clears, a malformed reference is ignored. */
    private fun preferredSim(payload: JSONObject, current: String?): String? = when {
        !payload.has("preferredSim") -> current
        payload.isNull("preferredSim") -> null
        else -> payload.optJSONObject("preferredSim")?.text("simRef")?.takeIf(SIM_REF::matches) ?: current
    }

    fun readAt(event: SyncEvent, payload: JSONObject): Long =
        payload.long("readAtMs")?.takeIf { it > 0 } ?: event.createdAt

    /**
     * Folds one message change into its conversation.
     *
     * @param newest the newest readable message after the change, if any.
     */
    fun afterMessage(
        event: SyncEvent,
        conversation: MirrorConversation?,
        before: MirrorMessage?,
        after: MirrorMessage,
        newest: MirrorMessage?,
    ): MirrorConversation {
        val base = conversation ?: MirrorConversation(after.conversationId)
        val readable = after.direction.isNotEmpty() && !after.tombstone
        val covered = coveredByMetadata(event, base)
        var row = base.copy(lastSequence = maxOf(base.lastSequence, event.sequence))
        if (readable && after.dateMs >= base.lastAt) {
            val head = newest ?: after
            row = row.copy(preview = head.body, lastAt = head.dateMs)
        } else if (after.tombstone && before != null && !before.tombstone && before.dateMs >= base.lastAt) {
            row = row.copy(preview = newest?.body.orEmpty(), lastAt = newest?.dateMs ?: base.lastAt)
        } else if (!after.tombstone && after.direction.isEmpty() && after.dateMs > base.lastAt) {
            row = row.copy(lastAt = after.dateMs)
        }
        if (readable && (base.address.isEmpty() || newest?.messageId == after.messageId)) {
            row = row.copy(
                address = mergeAddress(base.address, after.address),
                contactName = after.contactName ?: base.contactName,
            )
        }
        if (!covered) {
            val change = countsAsUnread(after, base.readAtMs) - countsAsUnread(before, base.readAtMs)
            row = row.copy(unreadCount = (base.unreadCount + change).coerceAtLeast(0))
            if (!after.tombstone) row = row.copy(tombstone = false)
        }
        return row
    }

    private fun countsAsUnread(message: MirrorMessage?, readAtMs: Long): Int =
        if (message != null && !message.tombstone && message.direction == "in" && !message.read &&
            message.dateMs > readAtMs
        ) 1 else 0

    /**
     * The phone's read-receipt path publishes a digits-only address, which empties or mangles a
     * branded sender ("Ssh3-652" becomes "3652"); neither may replace the real one.
     */
    private fun mergeAddress(current: String, incoming: String): String = when {
        incoming.isBlank() -> current
        current.any { it.isLetter() } && incoming.none { it.isLetter() } -> current
        else -> incoming
    }

    /** A contact name applies to a real phone number only; other senders keep their own identity. */
    fun title(address: String, contactName: String?, bookName: String?): String =
        if (SenderIdentity.classify(address, null) == SenderKind.PHONE) bookName ?: contactName ?: address
        else address

    private fun JSONObject.text(name: String): String? = (opt(name) as? String)?.takeIf { it.isNotBlank() }

    private fun JSONObject.long(name: String): Long? = (opt(name) as? Number)?.toLong()
}

/** Storage form of an event that waits for a key. Holds ciphertext only. */
object MirrorJson {
    fun encode(event: SyncEvent): String = with(event) {
        JSONObject()
            .put("sequence", sequence).put("eventId", eventId).put("type", type)
            .put("aggregateId", aggregateId).put("messageId", messageId).put("ciphertext", ciphertext)
            .put("encoding", encoding).put("schemaVersion", schemaVersion).put("cryptoVersion", cryptoVersion)
            .put("createdAt", createdAt).put("revision", revision).put("sortKey", sortKey)
            .put("sourceOrder", sourceOrder)
            .toString()
    }

    fun decode(json: String): SyncEvent {
        val o = JSONObject(json)
        fun text(name: String) = if (o.has(name)) o.getString(name) else null
        fun long(name: String) = if (o.has(name)) o.getLong(name) else null
        return SyncEvent(
            sequence = o.getLong("sequence"), eventId = o.getString("eventId"), type = o.getString("type"),
            aggregateId = text("aggregateId"), messageId = text("messageId"),
            ciphertext = o.getString("ciphertext"), encoding = o.getString("encoding"),
            schemaVersion = o.getInt("schemaVersion"), cryptoVersion = o.getInt("cryptoVersion"),
            createdAt = o.getLong("createdAt"), revision = long("revision"), sortKey = long("sortKey"),
            sourceOrder = o.getLong("sourceOrder"),
        )
    }
}
