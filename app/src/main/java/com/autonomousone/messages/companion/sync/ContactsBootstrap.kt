package com.autonomousone.messages.companion.sync

import com.autonomousone.messages.companion.crypto.ContentKeyLookup
import com.autonomousone.messages.companion.data.MirrorEvent

/**
 * Loads the whole phone book (port of `loadContactsOnDemand` in sync.ts). The phone sends it in
 * chunks and a snapshot carries only the last one, so the event log is paged back to the newest
 * snapshot that is complete, which is applied with the later changes in one commit.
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

    suspend fun run() {
        if (mirror.store.meta(PENDING) == null) return
        val found = mutableListOf<MirrorEvent>()
        val books = mutableMapOf<String, Book>()
        var before: Long? = null
        for (number in 0 until MAX_PAGES) {
            val page = api.contactsEvents(before, PAGE).value()
            val events = SyncWire.events(page)
            requireValid(events.all { it.type == SNAPSHOT || it.type == CHANGED })
            SyncWire.requireSupported(events)
            val opened = SyncWire.decrypt(keys, events).filter { it.payload != null }
            found += opened
            opened.forEach { collect(books, it) }
            val next = SyncWire.number(page, "nextBeforeSequence")
            if (books.values.any { it.complete } || page.opt("hasMore") != true || next == null) break
            requireValid(before.let { it == null || next < it })
            before = next
        }
        val selected = books.values.filter { it.complete }.maxByOrNull { it.latest }
        // A newer one the phone is still uploading: look again at the next sync.
        val uploading = books.values.any { !it.complete && it.latest > (selected?.latest ?: 0) }
        mirror.write {
            if (selected != null) {
                // The chunks replace the book together, whatever order they were stored in.
                val first = selected.chunks.values.minOf { it.event.sequence }
                val chunks = selected.chunks.values.map { it.copy(event = it.event.copy(sequence = first)) }
                val changes = found
                    .filter { it.event.type == CHANGED && it.event.sequence > selected.latest }
                    .sortedBy { it.event.sequence }
                applyPage(chunks + changes, emptyMap(), null)
            }
            if (!uploading) deleteMeta(PENDING)
        }
    }

    private fun collect(books: MutableMap<String, Book>, item: MirrorEvent) {
        if (item.event.type != SNAPSHOT) return
        val payload = item.payload ?: return
        val id = payload.opt("snapshotId") as? String ?: return
        val index = SyncWire.number(payload, "chunkIndex") ?: return
        val count = SyncWire.number(payload, "chunkCount") ?: return
        if (index < 0 || index >= count) return
        val book = books.getOrPut(id) { Book(count) }
        if (book.count != count) return
        book.chunks[index] = item
        book.latest = maxOf(book.latest, item.event.sequence)
    }

    companion object {
        private const val SNAPSHOT = "CONTACTS_SNAPSHOT"
        private const val CHANGED = "CONTACTS_CHANGED"
        private const val PAGE = 100
        private const val MAX_PAGES = 20

        /** Set by a completed snapshot and by a new contacts key. */
        const val PENDING = "contacts.load"
    }
}
