package com.autonomousone.messages.security

import com.autonomousone.messages.sync.SenderIdentity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The firewall must be told who really sent a message: a lettered sender has no normalized number. */
class FirewallSenderTest {

    private fun localOnly(sender: String, body: String, blocked: Set<String> = emptySet()) =
        ThreadLocalOnlyPolicy.isLocalOnly(
            sender, body, blocked, emptySet(), SensitiveMessageFirewall.Policy.ASK,
            SensitiveMessageFirewall.AmbiguityMode.BALANCED,
        )

    @Test fun aBlockedLetteredSenderStaysLocalOnlyByItsName() {
        assertTrue(localOnly(SenderIdentity.eventAddress("MyShop", ""), "hello", setOf("myshop")))
        assertFalse("the empty helper would have let it go", localOnly("", "hello", setOf("myshop")))
    }

    @Test fun aCodeWhoseOnlyHintIsTheSenderNameStaysLocalOnly() {
        assertTrue(localOnly(SenderIdentity.eventAddress("OTP-SERVICE", ""), "482913"))
        assertFalse(localOnly("", "482913"))
    }

    @Test fun aBlockedNumberIsFoundHoweverTheProviderSpelledIt() {
        assertTrue(localOnly("0912 345 6789", "hello", setOf("09123456789")))
        assertTrue(localOnly("09123456789", "hello", setOf("0912 345 6789")))
        assertTrue(localOnly("۰۹۱۲-۳۴۵-۶۷۸۹", "hello", setOf("09123456789")))
        assertTrue("part of a number, as before", localOnly("+98 912 345 6789", "hello", setOf("9123456789")))
        assertFalse(localOnly("0912 345 6780", "hello", setOf("09123456789")))
        // A name is matched as written: its digits are not a number.
        assertFalse(localOnly("Shop-24", "hello", setOf("24-7 Shop")))
        assertFalse(localOnly("0912 345 6789", "hello", setOf("MyShop")))
    }

    /** The coordinator needs Room and the Keystore, so its wiring is checked in the source. */
    @Test fun everyCloudEventTellsTheFirewallTheRawSender() {
        val source = File("src/main/java/com/autonomousone/messages/data/TelephonySyncCoordinator.kt").readText()
        val calls = source.split("enqueueCloudEvent(").drop(1).map { it.substringBefore("{") }
        assertTrue(calls.size >= 10)
        val raw = Regex("""SenderIdentity\.eventAddress\([^()]*\)""")
        for (call in calls) assertFalse(call, "normalizedAddress" in raw.replace(call, ""))
    }

    @Test fun theMarkReadSummaryNamesAndAddressesTheRawSender() {
        val source = File("src/main/java/com/autonomousone/messages/data/TelephonySyncCoordinator.kt").readText()
        assertFalse("contactNameFor(snap.latest.normalizedAddress)" in source)
        assertFalse("address = snap.latest.normalizedAddress" in source)
    }
}
