package com.autonomousone.messages.companion.notify

import com.autonomousone.messages.companion.CompanionBarrier
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.LinkRecord
import com.autonomousone.messages.companion.MemoryRows
import com.autonomousone.messages.companion.crypto.CryptoFixtures
import com.autonomousone.messages.companion.crypto.PinnedPrimary
import com.autonomousone.messages.companion.data.MirrorConversation
import com.autonomousone.messages.companion.data.MirrorMessage
import com.autonomousone.messages.companion.data.SqliteMirror
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneAnnouncerTest {
    private val db = SqliteMirror()
    private val state = CompanionState(MemoryRows()).apply {
        link(
            LinkRecord(
                "https://gmweb.example", "token", "{}", emptySet(),
                PinnedPrimary(CryptoFixtures.DEVICE, "root", "https://gmweb.example", 1, "hash", "key"),
            ),
        )
    }
    private var open: String? = null

    /** What the system shows, which outlives the process. */
    private val tray = linkedMapOf<String, PhoneNotice>()
    private val posted = mutableListOf<PhoneNotice>()
    private val surface = object : PhoneNotificationSurface {
        override fun shown() = tray.mapValues { (_, notice) -> notice.lines.map { it.messageId } }
        override fun post(notice: PhoneNotice) {
            posted += notice
            tray[notice.conversationId] = notice
        }
        override fun cancel(conversationId: String) {
            tray.remove(conversationId)
        }
    }

    /** A new one for each process. */
    private fun announcer() = PhoneAnnouncer(
        CompanionBarrier(state), db, db::conversation, surface, { open }, { state.deviceId },
    )

    private fun message(id: String, conversation: String = "c1", at: Long = 100): MirrorMessage = runBlocking {
        if (db.conversation(conversation) == null) db.putConversation(MirrorConversation(conversation, title = "Sara"))
        MirrorMessage(id, conversation, direction = "in", body = "body-$id", dateMs = at)
            .also { db.putMessage(it) }
    }

    private fun read(row: MirrorMessage) = runBlocking { db.putMessage(row.copy(read = true)) }

    private fun ids(notice: PhoneNotice) = notice.lines.map { it.messageId }

    @Test
    fun oneNotificationPerConversationWithItsUnreadArrivals() = runBlocking {
        val first = message("a", at = 1)
        announcer().announce(listOf(first, message("b", "c2", 2)))
        announcer().announce(listOf(message("c", at = 3)))
        assertEquals(listOf("c1", "c2", "c1"), posted.map { it.conversationId })
        assertEquals(listOf("a", "c"), ids(posted.last()))
        assertEquals("Sara", posted.last().title)
        assertTrue(posted.all { it.alert })
    }

    @Test
    fun aMessageIsAnnouncedOnceEvenWhenTheConfirmationWasLost() = runBlocking {
        val row = message("a")
        announcer().announce(listOf(row))
        announcer().announce(listOf(row))
        // Also after the user swiped it away.
        tray.clear()
        announcer().announce(listOf(row))
        assertEquals(1, posted.size)
    }

    @Test
    fun theOpenThreadIsNotAnnouncedNotEvenAfterLeavingIt() = runBlocking {
        open = "c1"
        val row = message("a")
        announcer().announce(listOf(row, message("b", "c2")))
        open = null
        announcer().announce(listOf(row))
        assertEquals(listOf("c2"), posted.map { it.conversationId })
    }

    @Test
    fun aThreadOpenedWhileItsNotificationWasPostedLosesIt() = runBlocking {
        var asked = 0
        val announcer = PhoneAnnouncer(
            CompanionBarrier(state), db, db::conversation, surface,
            { if (asked++ == 0) null else "c1" }, { state.deviceId },
        )
        announcer.announce(listOf(message("a")))
        assertTrue(tray.isEmpty())
    }

    @Test
    fun whatIsReadOnThePhoneIsCancelled() = runBlocking {
        val a = message("a")
        val b = message("b", "c2")
        announcer().announce(listOf(a, b))
        read(a)
        announcer().reconcile()
        assertEquals(setOf("c2"), tray.keys)
    }

    @Test
    fun aDeletedConversationLosesItsNotification() = runBlocking {
        announcer().announce(listOf(message("a")))
        db.putConversation(MirrorConversation("c1", tombstone = true))
        announcer().reconcile()
        assertTrue(tray.isEmpty())
    }

    @Test
    fun aDeletedMessageLeavesTheNotificationQuietly() = runBlocking {
        val a = message("a", at = 1)
        announcer().announce(listOf(a, message("b", at = 2)))
        db.putMessage(a.copy(tombstone = true))
        announcer().reconcile()
        assertEquals(listOf("b"), ids(tray.getValue("c1")))
        assertFalse(tray.getValue("c1").alert)
        val count = posted.size
        announcer().reconcile()
        assertEquals("unchanged ones are not posted again", count, posted.size)
    }

    @Test
    fun reconcilingBringsNothingBack() = runBlocking {
        announcer().announce(listOf(message("a")))
        tray.clear()
        announcer().reconcile()
        assertTrue(tray.isEmpty())
    }

    @Test
    fun nothingIsPostedForALinkThatIsEnding() = runBlocking {
        val row = message("a")
        state.markUnlinking()
        runCatching { announcer().announce(listOf(row)) }
        assertTrue(posted.isEmpty())
    }

    @Test
    fun onlyTheNewestLinesAreShown() = runBlocking {
        val rows = (1..10).map { message("m$it", at = it.toLong()) }
        announcer().announce(rows)
        assertEquals((5..10).map { "m$it" }, ids(posted.single()))
    }

    @Test
    fun onlyAMirroredConversationOfALinkedTabletOpensFromOutside() {
        val row = MirrorConversation("c1")
        assertTrue(phoneTargetAllowed(true, row))
        assertFalse(phoneTargetAllowed(true, null))
        assertFalse(phoneTargetAllowed(true, row.copy(tombstone = true)))
        assertFalse(phoneTargetAllowed(false, row))
    }
}
