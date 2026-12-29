package com.autonomousone.messages.companion.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneLinkStartPolicyTest {

    @Test
    fun theRemoteMessagingTypeIsNamedFromAndroid14() {
        assertFalse(PhoneLinkStartPolicy.namesType(33))
        assertTrue(PhoneLinkStartPolicy.namesType(34))
        assertTrue(PhoneLinkStartPolicy.namesType(36))
    }

    @Test
    fun aStartTheSystemRefusesIsReportedAndNothingElseIsSwallowed() {
        assertTrue(PhoneLinkStartPolicy.attempt { })
        // ForegroundServiceStartNotAllowedException is an IllegalStateException.
        assertFalse(PhoneLinkStartPolicy.attempt { throw IllegalStateException("not allowed") })
        assertFalse(PhoneLinkStartPolicy.attempt { throw SecurityException("permission") })
        val other = assertThrows(IllegalArgumentException::class.java) {
            PhoneLinkStartPolicy.attempt { throw IllegalArgumentException("bug") }
        }
        assertEquals("bug", other.message)
    }
}
