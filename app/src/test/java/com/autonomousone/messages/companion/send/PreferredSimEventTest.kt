package com.autonomousone.messages.companion.send

import com.autonomousone.messages.companion.crypto.ContentKey
import com.autonomousone.messages.companion.crypto.Decrypted
import com.autonomousone.messages.companion.crypto.EventDecryptor
import com.autonomousone.messages.companion.crypto.KeyKind
import com.autonomousone.messages.companion.crypto.SyncEvent
import com.autonomousone.messages.companion.data.MirrorProjector
import com.autonomousone.messages.data.GatewayEventFactory
import com.autonomousone.messages.security.EventCryptoPolicy
import com.autonomousone.messages.security.MessageCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The phone's per-conversation SIM must reach a linked device. */
class PreferredSimEventTest {

    /** The coordinator needs Room and the Keystore, so its wiring is checked in the source. */
    @Test fun theSimUpsertIsQueuedThroughTheEncryptingPathBehindTheHiddenCheck() {
        val source = File("src/main/java/com/autonomousone/messages/data/TelephonySyncCoordinator.kt").readText()
        val body = source.substringAfter("suspend fun emitConversationUpsertForThread(")
            .substringBefore("suspend fun setConversationWebVisibility(")
        assertTrue("insertControlEvent(event)" in body)
        assertFalse("insertOrIgnore" in body)
        assertTrue(body.indexOf("isHiddenFromWebConversation") in 0 until body.indexOf("insertControlEvent(event)"))
        assertTrue("isHiddenFromWebAddress" in body)
        val seal = source.substringAfter("private suspend fun insertControlEvent(").substringBefore("\n    }")
        assertTrue("ConversationKeyRepository(db)" in seal && ".encrypt(row" in seal)
    }

    @Test fun aSealedUpsertHasTheRequiredVersionAndTheProjectorReadsItsSim() {
        val ref = "sim:v1:" + "a".repeat(32)
        val row = GatewayEventFactory.conversationUpserted(
            conversationId = "c1", displayName = null, address = "+989121234567", lastMessagePreview = "p",
            lastMessageDirection = "inbound", lastMessageAt = 5, unreadCount = 0, pinned = false,
            archived = false, revision = 9, androidThreadId = 4,
            preferredSim = GatewayEventFactory.PreferredSimPayload.Set(ref, "one", "carrier", 0),
        )
        // What ConversationKeyRepository.encrypt does with a message-domain row.
        val history = MessageCrypto.randomKey()
        val account = MessageCrypto.randomKey()
        val sealed = MessageCrypto.encryptMessageV3(
            history, "h", account, "k", row.eventUuid, row.eventType, row.aggregateId,
            GatewayEventFactory.decodePayloadEnvelope(row.ciphertext).toByteArray(),
        )
        assertTrue(3 in EventCryptoPolicy.contentVersions.getValue(row.eventType))
        val event = SyncEvent(
            sequence = 1, eventId = row.eventUuid, type = row.eventType, aggregateId = row.aggregateId,
            messageId = null, ciphertext = MessageCrypto.b64(sealed), encoding = "envelope.v3",
            schemaVersion = 1, cryptoVersion = 3, createdAt = 1, revision = row.revision, sortKey = row.sortKey,
        )
        val opened = EventDecryptor { kind, keyId ->
            val raw = if (kind == KeyKind.HISTORY) history else account
            ContentKey(kind, keyId, "READ_MESSAGES", raw.copyOf())
        }.decrypt(event) as Decrypted.Ok
        val conversation = MirrorProjector.applyConversation(event, opened.payload, null)!!
        assertEquals(ref, conversation.preferredSimRef)
        assertEquals(4L, conversation.androidThreadId)
    }
}
