package com.autonomousone.messages.companion.notify

import com.autonomousone.messages.companion.CompanionBarrier
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.LinkRecord
import com.autonomousone.messages.companion.MemoryRows
import com.autonomousone.messages.companion.crypto.CryptoFixtures
import com.autonomousone.messages.companion.crypto.PinnedPrimary
import com.autonomousone.messages.companion.data.MirrorConversation
import com.autonomousone.messages.companion.data.MirrorMessage
import com.autonomousone.messages.companion.data.MirrorMeta
import com.autonomousone.messages.companion.data.MirrorSyncStore
import com.autonomousone.messages.companion.data.SqliteMirror
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val SPAM = "برنده شدید! جایزه ویژه، همین حالا کلیک کنید http://bit.ly/x1 لغو۱۱"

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
            onPost()
        }
        override fun cancel(conversationId: String) {
            tray.remove(conversationId)
        }
    }

    private var lookupFails: String? = null
    private var onPost: () -> Unit = {}

    /** As Room: a write of a cancelled caller does not happen. */
    private val store = object : MirrorSyncStore by db {
        override suspend fun putMeta(row: MirrorMeta) {
            currentCoroutineContext().ensureActive()
            db.putMeta(row)
        }
    }

    /** A new one for each process. */
    private fun announcer() = PhoneAnnouncer(
        CompanionBarrier(state), store,
        { id -> check(id != lookupFails); db.conversation(id) },
        surface, { open }, { state.deviceId },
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
            { if (asked++ < 2) null else "c1" }, { state.deviceId },
        )
        announcer.announce(listOf(message("a")))
        assertTrue(tray.isEmpty())
    }

    @Test
    fun aThreadOpenedWhileEarlierNoticesWerePostedIsNotPostedButStillRecorded() = runBlocking {
        val rows = listOf(message("a"), message("b", "c2"))
        onPost = { open = "c2" }
        announcer().announce(rows)
        assertEquals(listOf("c1"), posted.map { it.conversationId })
        open = null
        onPost = {}
        announcer().announce(rows)
        assertEquals(1, posted.size)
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
    fun aFailureWhileBuildingOneNoticeLosesNone() = runBlocking {
        val rows = listOf(message("a"), message("b", "c2"))
        lookupFails = "c2"
        assertTrue(runCatching { announcer().announce(rows) }.isFailure)
        lookupFails = null
        announcer().announce(rows)
        assertEquals(setOf("c1", "c2"), tray.keys)
        assertEquals(2, posted.size)
    }

    @Test
    fun aRunCancelledWhilePostingStillRecordsWhatItPosted() = runBlocking {
        val rows = listOf(message("a"), message("b", "c2"))
        lateinit var run: Job
        run = launch(start = CoroutineStart.LAZY) { announcer().announce(rows) }
        onPost = { run.cancel() }
        run.join()
        onPost = {}
        tray.clear()
        announcer().announce(rows)
        assertEquals(listOf("c1", "c2"), posted.map { it.conversationId })
    }

    @Test
    fun whatIsAlreadyShownIsNotAnnouncedAgainWhenTheRecordWasLost() = runBlocking {
        val rows = (1..8).map { message("m$it", at = it.toLong()) }
        announcer().announce(rows)
        db.deleteMeta("notify.announced")
        announcer().announce(rows)
        assertEquals(1, posted.size)
        tray.clear()
        announcer().announce(rows)
        assertEquals("and it was recorded again", 1, posted.size)
    }

    @Test
    fun whatTheClassifierCallsSpamIsNotNotified() = runBlocking {
        db.putConversation(MirrorConversation("ad", title = "3000123456", address = "3000123456"))
        val spam = message("s", "ad").copy(body = SPAM, address = "3000123456")
        db.putMessage(spam)
        announcer().announce(listOf(spam))
        assertTrue(posted.isEmpty())
        // The same words from someone in the phone's contacts are not spam.
        db.putConversation(MirrorConversation("friend", title = "Sara", address = "3000123456"))
        val known = message("k", "friend").copy(body = SPAM, address = "3000123456")
        db.putMessage(known)
        announcer().announce(listOf(known))
        assertEquals(listOf("friend"), posted.map { it.conversationId })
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
