package com.autonomousone.messages.gateway

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RedeliveryAckTest {
    /** The poller needs Room and the network, so this is read in the source. */
    @Test fun aRedeliveredFailureReportsItsStoredCauseAndNotThePayload() {
        val body = File("src/main/java/com/autonomousone/messages/gateway/SecureCommandPoller.kt").readText()
            .substringAfter("private suspend fun ackIfTerminal(")
        assertTrue("ack(commandId, \"FAILED\", cmd.lastErrorCode)" in body)
        assertFalse("cmd.ciphertext" in body.substringBefore("\n    }"))
    }
}
