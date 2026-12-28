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
    private class Book(val count: Long) {
        val chunks = sortedMapOf<Long, MirrorEvent>()
        var latest = 0L
        val complete get() = chunks.size.toLong() == count
    }

    /** Books still being put together, the one that gave a chunk longest ago first. */
    private val books = LinkedHashMap<String, Book>()

    /** Books not held, with their newest sequence. */
    private val dropped = HashMap<String, Long>()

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
            // As the web does: the first page that completes any book is the last one needed.
            if (books.values.any { it.complete } || page.opt("hasMore") != true || next == null) break
            requireValid(before.let { it == null || next < it })
            before = next
        }
        val selected = books.values.filter { it.complete }.maxByOrNull { it.latest }
        val others = books.values.filter { it !== selected }.map { it.latest } + dropped.values
        val newerIncomplete = selected != null && others.any { it > selected.latest }
        mirror.write {
            if (selected != null) {
                // The chunks replace the book together, whatever order they were stored in.
                val first = selected.chunks.values.minOf { it.event.sequence }
                val chunks = selected.chunks.values.map { it.copy(event = it.event.copy(sequence = first)) }
                val later = changes.filter { it.event.sequence > selected.latest }.sortedBy { it.event.sequence }
                // Another book with chunks after this one began may already have put rows of its
                // own in the stored book, which replacing by sequence would keep.
                applyPage(chunks + later, emptyMap(), null, resetContacts = others.any { it > first })
            }
            if (selected == null || newerIncomplete) putMeta(MirrorMeta(WAITING_AFTER, examined.toString()))
            else deleteMeta(WAITING_AFTER)
            deleteMeta(PENDING)
        }
    }

    /** Called newest first. Two books can interleave: the server orders chunks as they got through. */
    private fun collect(item: MirrorEvent) {
        val payload = item.payload ?: return
        val id = payload.opt("snapshotId") as? String ?: return
        val index = SyncWire.number(payload, "chunkIndex") ?: return
        val count = SyncWire.number(payload, "chunkCount") ?: return
        if (index < 0 || index >= count || id in dropped) return
        // Removed and put back, so that the order is that of the last chunk seen.
        var book = books.remove(id)
        if (book == null) {
            // Newest first: a book first seen after one is complete is older than that one.
            if (books.values.any { it.complete }) {
                dropped[id] = item.event.sequence
                return
            }
            book = Book(count)
        }
        books[id] = book
        if (book.count != count) return
        book.chunks[index] = item
        book.latest = maxOf(book.latest, item.event.sequence)
        if (books.size > MAX_BOOKS) evict(keep = id)
    }

    /** Lets go of the unfinished book silent the longest, never the newest one. */
    private fun evict(keep: String) {
        val newest = books.values.maxByOrNull { it.latest }
        val stale = books.entries.firstOrNull { (id, book) -> id != keep && !book.complete && book !== newest }
            ?: return
        dropped[stale.key] = stale.value.latest
        books.remove(stale.key)
    }

    companion object {
        private const val SNAPSHOT = "CONTACTS_SNAPSHOT"
        private const val CHANGED = "CONTACTS_CHANGED"
        private const val PAGE = 100
        private const val MAX_PAGES = 20
        private const val MAX_BOOKS = 4

        /** Set by a completed snapshot, by a new contacts key and by news for [WAITING_AFTER]. */
        const val PENDING = "contacts.load"

        /** Present while the newest phone book is incomplete: the newest sequence seen then. */
        const val WAITING_AFTER = "contacts.waitingAfter"
    }
}
