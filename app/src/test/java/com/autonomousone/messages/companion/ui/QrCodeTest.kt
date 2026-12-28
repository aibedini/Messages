package com.autonomousone.messages.companion.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The phone reads the code with ML Kit, which needs a device; so the modules are pinned here. */
class QrCodeTest {
    private val AUTOMATIC_MASK = 2
    private fun rows(code: QrCode) = (0 until code.size).map { y ->
        String(CharArray(code.size) { x -> if (code[x, y]) '#' else '.' })
    }

    @Test
    fun aPairingCodeMatchesTheReferenceMatrix() {
        assertEquals(QrFixtures.PAIRING, rows(QrEncoder.encode(QrFixtures.PAIRING_TEXT, QrFixtures.PAIRING_MASK)))
    }

    @Test
    fun theSmallestAndLargestSupportedVersionsMatchToo() {
        assertEquals(QrFixtures.VERSION_1, rows(QrEncoder.encode(QrFixtures.VERSION_1_TEXT, QrFixtures.VERSION_1_MASK)))
        assertEquals(QrFixtures.VERSION_3, rows(QrEncoder.encode(QrFixtures.VERSION_3_TEXT, QrFixtures.VERSION_3_MASK)))
    }

    @Test
    fun theAutomaticMaskOfThePairingTextStaysTheSame() {
        assertEquals(
            rows(QrEncoder.encode(QrFixtures.PAIRING_TEXT, AUTOMATIC_MASK)),
            rows(QrEncoder.encode(QrFixtures.PAIRING_TEXT)),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun aCharacterOutsideTheAlphabetIsRefused() {
        QrEncoder.encode("gmweb")
    }

    @Test(expected = IllegalArgumentException::class)
    fun aTextThatDoesNotFitIsRefused() {
        QrEncoder.encode("A".repeat(62))
    }
}
