package com.autonomousone.messages.companion.data

import com.autonomousone.messages.companion.data.MirrorFixtures.conversation
import com.autonomousone.messages.companion.data.MirrorFixtures.event
import com.autonomousone.messages.companion.data.MirrorFixtures.message
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MirrorProjectorTest {

    private val created = event("MESSAGE_CREATED", order = 10, revision = Long.MAX_VALUE - 1)
    private val row = MirrorProjector.apply(created, message("m1", body = "hello", status = 32), null)!!

    @Test fun createdEventBuildsAFullRow() {
        assertEquals("c1", row.conversationId)
        assertEquals("hello", row.body)
        assertEquals(32, row.status)
        assertEquals(10L, row.sourceOrder)
    }

    @Test fun replayOfTheSameEventChangesNothing() {
        assertNull(MirrorProjector.apply(created, message("m1"), row))
    }

    @Test fun phoneRevisionsAreHashesSoEnqueueOrderDecides() {
        val status = event("MESSAGE_STATUS_CHANGED", order = 11, revision = 5)
        val updated = MirrorProjector.apply(status, JSONObject().put("messageId", "m1").put("status", 0), row)!!
        assertEquals(0, updated.status)
        assertEquals("hello", updated.body)
        assertEquals("+989121234567", updated.address)
        val older = event("MESSAGE_UPDATED", order = 9, revision = Long.MAX_VALUE, sequence = 99)
        assertNull(MirrorProjector.apply(older, message("m1", body = "stale"), updated))
    }

    @Test fun withoutSourceOrderHigherRevisionThenSequenceWins() {
        fun legacy(revision: Long, sequence: Long) =
            event("MESSAGE_UPDATED", order = 0, revision = revision, sequence = sequence)
        val current = MirrorProjector.apply(legacy(5, 5), message("m1"), null)!!
        assertNull(MirrorProjector.apply(legacy(4, 9), message("m1", body = "old"), current))
        assertEquals("new", MirrorProjector.apply(legacy(5, 6), message("m1", body = "new"), current)!!.body)
        assertEquals("newer", MirrorProjector.apply(legacy(6, 1), message("m1", body = "newer"), current)!!.body)
    }

    @Test fun absentFieldsNeverErase() {
        val first = MirrorProjector.apply(
            event("MESSAGE_CREATED", order = 1),
            message("m1", contactName = "Sara").put("originCommandId", "cmd").put("clientMessageId", "cm"), null,
        )!!
        val next = MirrorProjector.apply(
            event("MESSAGE_STATUS_CHANGED", order = 2), JSONObject().put("messageId", "m1").put("read", true), first,
        )!!
        assertEquals("Sara", next.contactName)
        assertEquals("cmd", next.originCommandId)
        assertEquals("cm", next.clientMessageId)
        assertEquals(-1, next.status)
        assertTrue(next.read)
    }

    @Test fun aMissingStatusNeverReadsAsDelivered() {
        val payload = message("m2").also { it.remove("status") }
        assertEquals(-1, MirrorProjector.apply(event("MESSAGE_CREATED"), payload, null)!!.status)
    }

    @Test fun aStatusForAnUnknownMessageWithoutBodyIsIgnored() {
        assertNull(MirrorProjector.apply(event("MESSAGE_STATUS_CHANGED"), JSONObject().put("messageId", "z"), null))
    }

    @Test fun deleteIsPermanent() {
        val deleted = MirrorProjector.apply(
            event("MESSAGE_DELETED", order = 0, revision = 1, sequence = 20), JSONObject().put("messageId", "m1"), row,
        )!!
        assertTrue(deleted.tombstone)
        assertEquals("", deleted.body)
        assertNull(MirrorProjector.apply(event("MESSAGE_CREATED", order = 999), message("m1"), deleted))
    }

    @Test fun lockedEventKeepsItsEventUntilItDecrypts() {
        val locked = MirrorProjector.lock(created.copy(messageId = "m1"), null)!!
        assertTrue(locked.locked)
        assertNotNull(locked.rawEvent)
        assertNull(MirrorProjector.lock(created.copy(messageId = "m1"), locked))
        val retried = MirrorJson.decode(locked.rawEvent!!)
        assertEquals(created.copy(messageId = "m1"), retried)
        val open = MirrorProjector.apply(retried, message("m1", body = "secret"), locked)!!
        assertEquals("secret", open.body)
        assertEquals(false, open.locked)
        assertNull(open.rawEvent)
    }

    @Test fun preferredSimIsKeptWhenAbsentAndClearedByExplicitNull() {
        val ref = "sim:v1:" + "a".repeat(32)
        val set = MirrorProjector.applyConversation(
            event("CONVERSATION_UPSERTED", order = 1),
            conversation().put("preferredSim", JSONObject().put("simRef", ref)), null,
        )!!
        assertEquals(ref, set.preferredSimRef)
        val silent = MirrorProjector.applyConversation(event("CONVERSATION_UPSERTED", order = 2), conversation(), set)!!
        assertEquals(ref, silent.preferredSimRef)
        val junk = MirrorProjector.applyConversation(
            event("CONVERSATION_UPSERTED", order = 3),
            conversation().put("preferredSim", JSONObject().put("simRef", "7")), silent,
        )!!
        assertEquals(ref, junk.preferredSimRef)
        val cleared = MirrorProjector.applyConversation(
            event("CONVERSATION_UPSERTED", order = 4), conversation().put("preferredSim", JSONObject.NULL), junk,
        )!!
        assertNull(cleared.preferredSimRef)
    }

    @Test fun degradedUpsertNeverReplacesAnAlphanumericSender() {
        val bank = MirrorProjector.applyConversation(
            event("CONVERSATION_UPSERTED", order = 1), conversation(address = "Ssh3-652"), null,
        )!!
        val degraded = MirrorProjector.applyConversation(
            event("CONVERSATION_UPSERTED", order = 2), conversation(address = "3652"), bank,
        )!!
        assertEquals("Ssh3-652", degraded.address)
        val blank = MirrorProjector.applyConversation(
            event("CONVERSATION_UPSERTED", order = 3),
            conversation(address = "", displayName = "Unknown sender", source = "UNKNOWN"), degraded,
        )!!
        assertEquals("Ssh3-652", blank.address)
        assertNull(blank.contactName)
    }

    @Test fun withoutSourceOrderSummariesFollowSortKeyThenSequence() {
        fun legacy(sortKey: Long, sequence: Long) =
            event("CONVERSATION_UPSERTED", order = 0, sequence = sequence, createdAt = sortKey, revision = 999 - sortKey)
        val current = MirrorProjector.applyConversation(legacy(50, 5), conversation(preview = "a"), null)!!
        assertNull(MirrorProjector.applyConversation(legacy(40, 9), conversation(preview = "b"), current))
        assertNull(MirrorProjector.applyConversation(legacy(50, 4), conversation(preview = "b"), current))
        assertNotNull(MirrorProjector.applyConversation(legacy(50, 6), conversation(preview = "b"), current))
        assertNotNull(MirrorProjector.applyConversation(legacy(60, 1), conversation(preview = "b"), current))
    }

    @Test fun titlePrefersContactForPhoneNumbersOnly() {
        assertEquals("Book", MirrorProjector.title("+989121234567", "Sara", "Book"))
        assertEquals("Sara", MirrorProjector.title("+989121234567", "Sara", null))
        assertEquals("+989121234567", MirrorProjector.title("+989121234567", null, null))
        assertEquals("ResalatBank", MirrorProjector.title("ResalatBank", "Sara", "Book"))
        assertEquals("", MirrorProjector.title("", null, null))
    }
}
