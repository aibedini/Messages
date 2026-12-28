package com.autonomousone.messages.companion.sync

import com.autonomousone.messages.companion.crypto.ContentKeyLookup
import com.autonomousone.messages.companion.data.MirrorEvent
import com.autonomousone.messages.companion.data.MirrorMeta

/**
 * Loads the whole phone book (port of `loadContactsOnDemand` in sync.ts). The phone sends it in
 * chunks and a snapshot carries only the last one, so the event log is paged back to the newest
 * snapshot that is complete, which is applied with the later changes in one commit.
 *
 * It runs once per request. While the newest book is incomplete, the newest sequence seen is kept
 * under [WAITING_AFTER], and only a newer contacts event or a contacts key asks again.
 */
internal class ContactsBootstrap(
    private val api: SyncApi,
    private val mirror: Mirror,
    private val keys: ContentKeyLookup,
) {
    private class Book(val id: String, val count: Long) {
        val chunks = sortedMapOf<Long, MirrorEvent>()
        var latest = 0L
        val complete get() = chunks.size.toLong() == count
    }

    /** The newest book not yet given up on; only its chunks are held. */
    private var candidate: Book? = null

    /** Newer books that turned out incomplete. */
    private val abandoned = HashSet<String>()

    suspend fun run() {
        if (mirror.store.meta(PENDING) == null) return
        val changes = mutableListOf<MirrorEvent>()
        var examined = 0L
        var before: Long? = null
        for (number in 0 until MAX_PAGES) {
            val page = api.contactsEvents(before, PAGE).value()
            val events = SyncWire.events(page)
            requireValid(events.all { it.type == SNAPSHOT || it.type == CHANGED })
            SyncWire.requireSupported(events)
            examined = maxOf(examined, events.maxOfOrNull { it.sequence } ?: 0)
            SyncWire.decrypt(keys, events)
                .filter { it.payload != null }
                .sortedByDescending { it.event.sequence }
                .forEach { if (it.event.type == CHANGED) changes += it else collect(it) }
            val next = SyncWire.number(page, "nextBeforeSequence")
            if (candidate?.complete == true || page.opt("hasMore") != true || next == null) break
            requireValid(before.let { it == null || next < it })
            before = next
        }
        val selected = candidate?.takeIf { it.complete }
        mirror.write {
            if (selected != null) {
                // The chunks replace the book together, whatever order they were stored in.
                val first = selected.chunks.values.minOf { it.event.sequence }
                val chunks = selected.chunks.values.map { it.copy(event = it.event.copy(sequence = first)) }
                val later = changes.filter { it.event.sequence > selected.latest }.sortedBy { it.event.sequence }
                // The abandoned one's first chunk already replaced the stored book with part of its own.
                if (abandoned.isNotEmpty()) resetContacts()
                applyPage(chunks + later, emptyMap(), null)
            }
            if (selected == null || abandoned.isNotEmpty()) putMeta(MirrorMeta(WAITING_AFTER, examined.toString()))
            else deleteMeta(WAITING_AFTER)
            deleteMeta(PENDING)
        }
    }

    /** Called newest first. */
    private fun collect(item: MirrorEvent) {
        val payload = item.payload ?: return
        val id = payload.opt("snapshotId") as? String ?: return
        val index = SyncWire.number(payload, "chunkIndex") ?: return
        val count = SyncWire.number(payload, "chunkCount") ?: return
        if (index < 0 || index >= count || id in abandoned) return
        var book = candidate
        if (book?.id != id) {
            if (book?.complete == true) return
            if (book != null) abandoned += book.id
            book = Book(id, count).also { candidate = it }
        }
        if (book.count != count) return
        book.chunks[index] = item
        book.latest = maxOf(book.latest, item.event.sequence)
    }

    companion object {
        private const val SNAPSHOT = "CONTACTS_SNAPSHOT"
        private const val CHANGED = "CONTACTS_CHANGED"
        private const val PAGE = 100
        private const val MAX_PAGES = 20

        /** Set by a completed snapshot, by a new contacts key and by news for [WAITING_AFTER]. */
        const val PENDING = "contacts.load"

        /** Present while the newest phone book is incomplete: the newest sequence seen then. */
        const val WAITING_AFTER = "contacts.waitingAfter"
    }
}
