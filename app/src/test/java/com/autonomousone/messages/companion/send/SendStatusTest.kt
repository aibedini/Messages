package com.autonomousone.messages.companion.send

import com.autonomousone.messages.companion.data.MirrorMessage
import com.autonomousone.messages.companion.data.MirrorOutbox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SendStatusTest {
    private fun row(state: String) =
        MirrorOutbox("id", "c", "+98", "b", null, 1, null, null, null, null, state, null, 0, 0)

    private fun message(status: Int) = MirrorMessage("m", "c", "out", "b", status = status, clientMessageId = "id")

    private fun status(state: String?, status: Int?) =
        SendStatus.of(state?.let(::row), status?.let(::message)).status

    @Test fun aCompletedCommandIsSentAndNeverDelivered() {
        assertEquals(SendStatus.SENT, status(OutboxState.SENT, null))
        for (state in OutboxState.ALL) assertNotEquals(state, SendStatus.DELIVERED, status(state, null))
    }

    @Test fun theCarrierOutranksTheCommandWhenItKnowsMore() {
        assertEquals(SendStatus.DELIVERED, status(OutboxState.ACCEPTED, 0))
        assertEquals(SendStatus.DELIVERED, status(OutboxState.SENT, 0))
        assertEquals(SendStatus.FAILED, status(OutboxState.SENT, 64))
        assertEquals(SendStatus.SENT, status(OutboxState.ACCEPTED, -1))
        assertEquals("pending never replaces sent", SendStatus.SENT, status(OutboxState.SENT, 32))
        assertEquals(SendStatus.PHONE_SENDING, status(OutboxState.SENDING, 32))
        assertEquals("the phone has it", SendStatus.PHONE_SENDING, status(OutboxState.QUEUED, 32))
        assertEquals(SendStatus.PHONE_SENDING, status(OutboxState.ACCEPTED, 32))
        assertEquals(SendStatus.PHONE_SENDING, status(null, 32))
        assertEquals("the phone's message is the truth", SendStatus.SENT, status(OutboxState.UNCONFIRMED, -1))
        assertEquals(SendStatus.PHONE_SENDING, status(OutboxState.UNCONFIRMED, 32))
        assertEquals(SendStatus.PHONE_SENDING, status(OutboxState.FAILED, 32))
        assertEquals(SendStatus.DELIVERED, status(null, 0))
        assertEquals(SendStatus.SENT, status(null, -1))
    }

    @Test fun eachOutboxStateHasItsOwnWords() {
        assertEquals(SendStatus.WAITING_CONNECTION, status(OutboxState.QUEUED, null))
        assertEquals(SendStatus.WAITING_CONNECTION, status(OutboxState.POSTING, null))
        assertEquals(SendStatus.WAITING_PHONE, status(OutboxState.ACCEPTED, null))
        assertEquals(SendStatus.PHONE_SENDING, status(OutboxState.SENDING, null))
        assertEquals(SendStatus.FAILED, status(OutboxState.FAILED, null))
    }
}
