package com.autonomousone.messages.companion.send

import com.autonomousone.messages.companion.crypto.ContentKey
import com.autonomousone.messages.companion.crypto.Decrypted
import com.autonomousone.messages.companion.crypto.EventDecryptor
import com.autonomousone.messages.companion.crypto.KeyKind
import com.autonomousone.messages.companion.crypto.SyncEvent
import com.autonomousone.messages.companion.data.MirrorConversation
import com.autonomousone.messages.companion.data.MirrorProjector
import com.autonomousone.messages.data.GatewayEventFactory
import com.autonomousone.messages.security.MessageCrypto
import com.autonomousone.messages.security.SensitiveMessageFirewall
import com.autonomousone.messages.security.SensitiveMessageFirewall.AmbiguityMode
import com.autonomousone.messages.security.SensitiveMessageFirewall.Policy
import com.autonomousone.messages.security.SummaryPreview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** A conversation summary is sealed with the ordinary key, which every linked device can read. */
class SummaryPreviewTest {

    private fun preview(
        snippet: String,
        sender: String = "+989121234567",
        latestBody: String? = snippet,
        localOnly: Set<String> = emptySet(),
        financial: Policy = Policy.ASK,
    ) = SummaryPreview.text(snippet, latestBody, sender, localOnly, emptySet(), financial, AmbiguityMode.BALANCED)

    private val protectedTexts = listOf(
        "Your verification code is 482913" to "+989121234567",
        "رمز پویا: ۴۸۲۹۱۳" to "BankMellat",
        "Your password reset code is 1234" to "Google",
        "Your 2FA code is 123456" to "Google",
        "واریز 1,000,000 ریال به حساب شما" to "BankMellat",
    )

    @Test fun protectedTextIsLeftOut() {
        for ((text, sender) in protectedTexts) assertNull(text, preview(text, sender))
        // Even when the user lets bank notifications sync: that needs its own permission.
        assertNull(preview("واریز 500 به حساب شما", "BankMellat", financial = Policy.SYNC))
    }

    @Test fun aBlockedSenderIsLeftOutAndOrdinaryTextIsKept() {
        assertNull(preview("you won a prize", "ADS-SPAM", localOnly = setOf("ads-spam")))
        assertEquals("see you at five", preview("see you at five"))
    }

    @Test fun aSnippetThatIsNotCertainlyTheWholeMessageIsLeftOut() {
        assertNull(preview("Your verification", latestBody = "Your verification code is 482913"))
        assertNull(preview("see you", latestBody = null))
        assertNull(preview("see you", latestBody = "see you at five"))
    }

    @Test fun theSealedSummaryOfAProtectedMessageContainsNoText() {
        val code = "482913"
        val text = "Your verification code is $code"
        val row = GatewayEventFactory.conversationUpserted(
            conversationId = "c1", displayName = null, address = "+989121234567",
            lastMessagePreview = preview(text), lastMessageDirection = "inbound", lastMessageAt = 5,
            unreadCount = 1, pinned = true, archived = false, revision = 9,
        )
        val history = MessageCrypto.randomKey()
        val account = MessageCrypto.randomKey()
        val sealed = MessageCrypto.encryptMessageV3(
            history, "h", account, "k", row.eventUuid, row.eventType, row.aggregateId,
            GatewayEventFactory.decodePayloadEnvelope(row.ciphertext).toByteArray(),
        )
        val event = SyncEvent(
            sequence = 1, eventId = row.eventUuid, type = row.eventType, aggregateId = row.aggregateId,
            messageId = null, ciphertext = MessageCrypto.b64(sealed), encoding = "envelope.v3",
            schemaVersion = 1, cryptoVersion = 3, createdAt = 1, revision = row.revision, sortKey = row.sortKey,
        )
        val opened = EventDecryptor { kind, keyId ->
            val raw = if (kind == KeyKind.HISTORY) history else account
            ContentKey(kind, keyId, "READ_MESSAGES", raw.copyOf())
        }.decrypt(event) as Decrypted.Ok
        assertFalse(opened.payload.has("lastMessagePreview"))
        assertFalse(code in opened.payload.toString())
        assertTrue("the rest still travels", opened.payload.getBoolean("pinned"))
        val kept = MirrorProjector.applyConversation(
            event, opened.payload, MirrorConversation("c1", preview = "the last one shown"),
        )!!
        assertEquals("the tablet keeps what it showed", "the last one shown", kept.preview)
    }

    /** The coordinator needs Room and the Keystore, so its wiring is checked in the source. */
    @Test fun bothOrdinaryKeySummariesUseIt() {
        val source = File("src/main/java/com/autonomousone/messages/data/TelephonySyncCoordinator.kt").readText()
        val emit = source.substringAfter("suspend fun emitConversationUpsertForThread(")
            .substringBefore("private suspend fun republishSimPinsOnce(")
        val shown = source.substringAfter("private suspend fun publishConversationSummary(")
            .substringBefore("private suspend fun applyReconcile(")
        for (body in listOf(emit, shown)) {
            assertTrue("lastMessagePreview = summaryPreview(conversation)" in body)
            assertFalse("conversation.snippet" in body)
        }
        assertFalse("sender = snap.latest.normalizedAddress" in source)
    }
}
