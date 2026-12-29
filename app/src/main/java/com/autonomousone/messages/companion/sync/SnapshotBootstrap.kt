package com.autonomousone.messages.companion.sync

import com.autonomousone.messages.companion.crypto.ContentKeyLookup
import com.autonomousone.messages.companion.crypto.SyncEvent
import com.autonomousone.messages.companion.crypto.envelopeEventId
import com.autonomousone.messages.companion.data.MirrorEvent
import org.json.JSONObject
import java.util.Base64

/**
 * Loads the server's immutable snapshot (port of `snapshot-sync.ts`). Each page commits with the
 * token and cursor that continue it, so an interrupted load resumes.
 */
internal class SnapshotBootstrap(
    private val api: SyncApi,
    private val mirror: Mirror,
    private val keys: ContentKeyLookup,
    /** Asked while rows come in locked, for keys the phone granted after the load began. */
    private val refreshKeys: suspend () -> Unit,
    /** What of a page is stored, for what this tablet may read. */
    private val kept: (List<MirrorEvent>) -> List<MirrorEvent>,
    /**
     * When this is not null, rows from before it that cannot be opened are never going to be, and
     * are not stored. Null while the keys could not be read, and for a full-history link.
     */
    private val unreadableBefore: () -> Long?,
    private val onProgress: (rows: Long) -> Unit,
) {
    suspend fun run() {
        val store = mirror.store
        var token = store.meta(TOKEN)
        var cursor = store.meta(CURSOR)
        var pagesSinceRefresh = 0
        // Since this load began, so that a key granted just before it is not missed.
        var refreshed = false
        while (true) {
            val first = token == null || cursor == null
            val result = if (first) api.snapshotStart(PAGE) else api.snapshotNext(token!!, cursor!!, PAGE)
            // Also an expired or replaced token: the engine starts over, a limited number of times.
            val page = result.value()
            val hasMore = page.opt("hasMore") as? Boolean
            val next = SyncWire.text(page, "nextCursor")
            val generation = SyncWire.required(page, "replicaGeneration")
            val version = SyncWire.integer(page, "snapshotVersion")
            val baseline = SyncWire.integer(page, "baselineSequence")
            val pageToken = SyncWire.required(page, "token")
            SyncWire.integer(page, "expiresAt")
            val rows = SyncWire.objects(page, "rows")
            requireValid(rows.size <= PAGE && hasMore == (next != null) && (hasMore != true || rows.isNotEmpty()))
            if (!first) {
                requireValid(
                    pageToken == token && generation == store.meta(GENERATION) &&
                        version.toString() == store.meta(VERSION) && baseline.toString() == store.meta(BASELINE),
                )
            }
            val previous = if (first) 0 else position(cursor)
            rows.forEachIndexed { index, row -> requireValid(SyncWire.integer(row, "position") == previous + index + 1) }
            if (next != null) requireValid(position(next) == previous + rows.size)

            val contacts = if (page.has("contactEvents")) SyncWire.events(page, "contactEvents") else emptyList()
            requireValid(contacts.all { it.type == "CONTACTS_SNAPSHOT" || it.type == "CONTACTS_CHANGED" })
            val history = rows.map(::event)
            val events = contacts + history
            SyncWire.requireSupported(events)

            val meta = mutableMapOf(
                GENERATION to generation, VERSION to version.toString(), BASELINE to baseline.toString(),
                TOKEN to pageToken,
            )
            if (next != null) meta[CURSOR] = next
            else {
                meta[COMPLETE] = TRUE
                // A snapshot carries only the last chunk of the phone book.
                meta[ContactsBootstrap.PENDING] = "1"
                meta[DELTA_CURSOR] = baseline.toString()
            }
            var decoded = SyncWire.decrypt(keys, events)
            if (++pagesSinceRefresh >= KEY_REFRESH_PAGES && decoded.any { it.payload == null }) {
                pagesSinceRefresh = 0
                refreshKeys()
                refreshed = true
                decoded = SyncWire.decrypt(keys, events)
            }
            var since = unreadableBefore()
            fun neverOpens(row: MirrorEvent) = since?.let {
                row.payload == null && row.event in history && (row.event.sortKey ?: 0) < it
            } == true
            if (!refreshed && decoded.any(::neverOpens)) {
                refreshKeys()
                refreshed = true
                decoded = SyncWire.decrypt(keys, events)
                since = unreadableBefore()
            }
            // A conversation with nothing else left is then not stored either: its own row is one of
            // these, and only a stored message would create it.
            val stored = kept(decoded).filterNot(::neverOpens)
            mirror.write {
                if (first) replaceWithSnapshot(stored, meta) else applyPage(stored, meta, null)
            }
            onProgress(previous + rows.size)
            if (next == null) return
            token = pageToken
            cursor = next
        }
    }

    /**
     * Rows keep the phone's envelope. A conversation row has no type and the envelope binds one: a
     * tombstone was sealed as a deletion.
     */
    private fun event(row: JSONObject): SyncEvent {
        val kind = row.opt("kind")
        requireValid(kind == "conversation" || kind == "message")
        val message = kind == "message"
        val messageId = if (message) SyncWire.required(row, "messageId") else null
        val conversationId = SyncWire.required(row, "conversationId")
        val tombstone = row.opt("tombstone") == true
        val envelope = SyncWire.required(row, "envelope")
        val type = if (message) {
            SyncWire.text(row, "type") ?: if (tombstone) "MESSAGE_DELETED" else "MESSAGE_CREATED"
        } else {
            if (tombstone) "CONVERSATION_DELETED" else "CONVERSATION_UPSERTED"
        }
        val sortKey = SyncWire.integer(row, "sortKey")
        return SyncEvent(
            sequence = SyncWire.integer(row, "lastServerSequence"),
            eventId = envelopeEventId(envelope, "snapshot:$conversationId:${messageId.orEmpty()}"),
            type = type,
            aggregateId = conversationId,
            messageId = messageId,
            ciphertext = envelope,
            encoding = SyncWire.required(row, "encoding"),
            schemaVersion = SyncWire.integer(row, "schemaVersion").toInt(),
            cryptoVersion = SyncWire.integer(row, "cryptoVersion").toInt(),
            createdAt = sortKey,
            revision = SyncWire.number(row, "revision"),
            sortKey = sortKey,
            sourceOrder = SyncWire.number(row, "sourceOrder") ?: 0,
        )
    }

    /** A cursor is the base64url of the last position served. */
    private fun position(cursor: String?): Long {
        val text = runCatching { String(Base64.getUrlDecoder().decode(cursor)) }.getOrNull()
        val value = text?.toLongOrNull()
        requireValid(value != null && value >= 0 && value.toString() == text)
        return value!!
    }

    companion object {
        private const val PAGE = 100
        private const val KEY_REFRESH_PAGES = 5
        private const val TOKEN = "snapshot.token"
        private const val CURSOR = "snapshot.cursor"
        internal const val COMPLETE = "snapshot.complete"
        private const val TRUE = "true"

        const val GENERATION = "sync.generation"
        const val VERSION = "sync.version"
        const val BASELINE = "sync.baseline"
        const val DELTA_CURSOR = "sync.cursor"

        suspend fun isComplete(mirror: Mirror): Boolean = mirror.store.meta(COMPLETE) == TRUE

        /** The next [run] starts from a new snapshot; what is shown stays until its first page. */
        suspend fun invalidate(mirror: Mirror) = mirror.write {
            deleteMeta(COMPLETE)
            deleteMeta(TOKEN)
            deleteMeta(CURSOR)
        }
    }
}
