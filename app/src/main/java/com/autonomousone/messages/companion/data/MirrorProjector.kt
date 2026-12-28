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
 * decides, as on the server. Without one, messages fall back to revision then sequence, and
 * conversation summaries to sort key then sequence.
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
                createdOrder = current?.createdOrder ?: 0,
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
            createdOrder = known?.createdOrder ?: event.sourceOrder.takeIf { it > 0 } ?: event.sequence,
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

    /** Whether the summary in [event] replaces the stored one, as the server's state table decides. */
    private fun supersedes(event: SyncEvent, row: MirrorConversation): Boolean {
        if (event.sourceOrder > 0) return event.sourceOrder > row.sourceOrder
        if (row.sourceOrder > 0) return false
        val key = event.sortKey ?: 0
        return key > row.metadataSortKey || key == row.metadataSortKey && event.sequence > row.metadataSequence
    }

    /** `CONVERSATION_UPSERTED` / `CONVERSATION_DELETED`; the phone's summary is authoritative. */
    fun applyConversation(event: SyncEvent, payload: JSONObject, current: MirrorConversation?): MirrorConversation? {
        val id = event.aggregateId?.takeIf { it.isNotEmpty() } ?: return null
        val summary = current == null || supersedes(event, current)
        // The preferred SIM has its own order: an older summary that mentions it still counts when
        // every newer one stayed silent.
        val sim = mentionsPreferredSim(payload) && (current == null || newerSim(event, current))
        if (!summary && !sim) return null
        var base = current ?: MirrorConversation(id)
        if (sim) {
            base = base.copy(
                preferredSimRef = payload.optJSONObject("preferredSim")?.text("simRef"),
                simSourceOrder = event.sourceOrder,
                simSequence = event.sequence,
            )
        }
        if (!summary) return base
        base = base.copy(
            metadataSequence = event.sequence,
            sourceOrder = event.sourceOrder,
            metadataSortKey = event.sortKey ?: 0,
            lastSequence = maxOf(base.lastSequence, event.sequence),
        )
        if (event.type == "CONVERSATION_DELETED") return base.copy(tombstone = true, preview = "", unreadCount = 0)
        val summaryAt = payload.long("lastMessageAt")?.takeIf { it > 0 }
        val lastAt = summaryAt ?: base.lastAt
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
            preview = payload.opt("lastMessagePreview") as? String ?: base.preview,
            lastAt = lastAt,
            headOrder = if (lastAt == base.lastAt) base.headOrder else 0,
            summaryLastAt = summaryAt ?: base.summaryLastAt,
            unreadCount = unread ?: base.unreadCount,
            readAtMs = if (unread == 0) maxOf(base.readAtMs, lastAt) else base.readAtMs,
        )
    }

    /** Absent says nothing, explicit null clears, a malformed reference is ignored. */
    private fun mentionsPreferredSim(payload: JSONObject): Boolean = payload.has("preferredSim") &&
        (payload.isNull("preferredSim") ||
            payload.optJSONObject("preferredSim")?.text("simRef")?.let(SIM_REF::matches) == true)

    private fun newerSim(event: SyncEvent, row: MirrorConversation): Boolean =
        if (event.sourceOrder > 0) event.sourceOrder > row.simSourceOrder
        else row.simSourceOrder == 0L && event.sequence > row.simSequence

    fun readAt(event: SyncEvent, payload: JSONObject): Long =
        payload.long("readAtMs")?.takeIf { it > 0 } ?: event.createdAt

    /** True when the change deletes what the conversation shows as its latest message. */
    fun removesHead(conversation: MirrorConversation?, before: MirrorMessage?, after: MirrorMessage): Boolean =
        after.tombstone && before != null && !before.tombstone && before.dateMs >= (conversation?.lastAt ?: 0)

    /**
     * Folds one message change into its conversation.
     *
     * @param newest the newest readable message after the change; needed only when [removesHead].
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
        // Between equal dates the later message stays ahead, whichever of them changed last.
        val head = readable && (after.dateMs > base.lastAt ||
            after.dateMs == base.lastAt && after.createdOrder >= base.headOrder)
        var row = base.copy(lastSequence = maxOf(base.lastSequence, event.sequence))
        if (head) {
            row = row.copy(preview = after.body, lastAt = after.dateMs, headOrder = after.createdOrder)
        } else if (removesHead(conversation, before, after)) {
            row = row.copy(
                preview = newest?.body.orEmpty(), lastAt = newest?.dateMs ?: base.lastAt,
                headOrder = newest?.createdOrder ?: 0,
            )
        } else if (!after.tombstone && after.direction.isEmpty() && after.dateMs > base.lastAt) {
            row = row.copy(lastAt = after.dateMs, headOrder = 0)
        }
        if (readable && (head || base.address.isEmpty())) {
            row = row.copy(
                address = mergeAddress(base.address, after.address),
                contactName = after.contactName ?: base.contactName,
            )
        }
        // A deleted conversation stays deleted until the phone sends its summary again.
        if (!coveredByMetadata(event, base)) {
            val change = countsAsUnread(after, base) - countsAsUnread(before, base)
            row = row.copy(unreadCount = (base.unreadCount + change).coerceAtLeast(0))
        }
        return row
    }

    /**
     * A history backfill queues the summary before its unread messages, so a message no newer than
     * the summary's latest is already in the summary's count.
     */
    private fun countsAsUnread(message: MirrorMessage?, row: MirrorConversation): Int =
        if (message != null && !message.tombstone && message.direction == "in" && !message.read &&
            message.dateMs > maxOf(row.readAtMs, row.summaryLastAt)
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
