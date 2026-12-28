package com.autonomousone.messages.companion.notify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenPhoneThreadTest {

    @Test
    fun aThreadBehindTheAppLockIsNotOnScreen() {
        assertFalse(OpenPhoneThread.shown("c1", locked = true))
        assertNull(OpenPhoneThread.id)
        assertTrue(OpenPhoneThread.shown("c1", locked = false))
        assertEquals("c1", OpenPhoneThread.id)
        OpenPhoneThread.hidden("c1")
        assertNull(OpenPhoneThread.id)
    }
}
