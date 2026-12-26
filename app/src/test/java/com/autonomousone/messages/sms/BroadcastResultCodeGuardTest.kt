package com.autonomousone.messages.sms

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Structural guard: `BroadcastReceiver.resultCode` must be read BEFORE `goAsync()`.
 *
 * `goAsync()` detaches the pending result from the receiver, after which `getResultCode()` answers 0
 * for every broadcast. Both status receivers once read it afterwards, so every successful send was
 * recorded as an unknown outcome. A source scan, because the framework class is a stub on the JVM.
 */
class BroadcastResultCodeGuardTest {

    private val receivers = listOf(
        "java/com/autonomousone/messages/sms/SmsStatusReceiver.kt",
        "java/com/autonomousone/messages/mms/MmsStatusReceiver.kt"
    )

    private fun mainSource(relative: String): File =
        listOf("src/main", "app/src/main").map { File(it, relative) }.firstOrNull { it.isFile }
            ?: error("cannot locate $relative")

    @Test
    fun `every status receiver reads resultCode before goAsync`() {
        for (path in receivers) {
            val code = mainSource(path).readLines()
                .map { it.substringBefore("//").trim() }
            val read = code.indexOfFirst { it.startsWith("val ") && it.endsWith("= resultCode") }
            val detach = code.indexOfFirst { it.endsWith("= goAsync()") }

            assertTrue("$path: resultCode is never captured", read >= 0)
            assertTrue("$path: goAsync() not found", detach >= 0)
            assertTrue("$path: resultCode must be read before goAsync()", read < detach)
        }
    }
}
