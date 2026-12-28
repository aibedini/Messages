package com.autonomousone.messages.sms

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** A gateway send held for a call must not leave a device that became a linked tablet meanwhile. */
class HeldGatewaySendTest {

    @Test fun onlyAGatewaySendOnALinkedTabletIsStopped() {
        assertFalse(SmsCallHoldPolicy.mayRelease(fromGateway = true, linkedTablet = true))
        assertTrue(SmsCallHoldPolicy.mayRelease(fromGateway = false, linkedTablet = true))
        assertTrue(SmsCallHoldPolicy.mayRelease(fromGateway = true, linkedTablet = false))
        assertTrue(SmsCallHoldPolicy.mayRelease(fromGateway = false, linkedTablet = false))
    }

    /** The senders need the telephony stack, so their wiring is checked in the source. */
    @Test fun everyGatewayEntryPointMarksItsSendAndTheWorkerAsks() {
        fun source(path: String) = File("src/main/java/com/autonomousone/messages/$path").readText()
        val server = source("gateway/GatewayServer.kt")
        for (call in listOf("smsSender.sendForResult(", "smsSender.sendWithOutcome(")) {
            assertTrue(call, "fromGateway = true" in server.substringAfter(call).take(400))
        }
        assertTrue("fromGateway = true" in source("gateway/GatewayScheduler.kt").substringAfter(".sendForResult(").take(80))
        assertTrue("fromGateway = true" in source("sms/GatewayOutgoingPipeline.kt").substringAfter("smsSender.sendWithOutcome(").take(900))
        val idempotent = source("sms/SmsSender.kt").substringAfter("suspend fun sendIdempotent(")
            .substringBefore("fun sendIdempotentBlocking(")
        assertTrue("fromGateway = true" in idempotent)
        val worker = source("sms/SmsCallHoldWorker.kt")
        assertTrue(worker.indexOf("SmsCallHoldPolicy.mayRelease(") in 0 until worker.indexOf("releaseHeld("))
    }
}
