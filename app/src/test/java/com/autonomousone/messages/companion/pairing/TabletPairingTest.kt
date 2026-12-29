package com.autonomousone.messages.companion.pairing

import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.LinkBlocker
import com.autonomousone.messages.companion.MemoryRows
import com.autonomousone.messages.companion.Reply
import com.autonomousone.messages.companion.crypto.KeyStoreRows
import com.autonomousone.messages.companion.crypto.SoftwareCompanionKeys
import com.autonomousone.messages.companion.net.CompanionApi
import com.autonomousone.messages.security.PairingProtocol
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import com.autonomousone.messages.security.MessageCrypto
import com.autonomousone.messages.companion.crypto.PinnedPrimary
import com.autonomousone.messages.companion.crypto.CryptoFixtures
import com.autonomousone.messages.companion.LinkRecord
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TabletPairingTest {
    private val gmweb = FakeGmwebPairing()
    private val rows = MemoryRows()
    private val state = CompanionState(rows)
    private val keys = SoftwareCompanionKeys(object : KeyStoreRows {
        var rows: Map<String, String>? = null
        override fun load() = rows
        override fun save(rows: Map<String, String>) { this.rows = rows }
        override fun clear() { rows = null }
    }).apply { createIdentity() }
    private var blocker: LinkBlocker? = null
    private var mirrorWipes = 0
    private val pairing = TabletPairing(
        keys, state, { blocker }, { mirrorWipes++ },
        api = { origin, token -> CompanionApi(origin, token, gmweb.server.client) },
        pollMs = 1,
    )

    @After fun close() = gmweb.close()

    private fun pair(url: String = gmweb.server.origin): List<PairingStage> =
        runBlocking { withTimeout(20_000) { pairing.start(url).toList() } }

    private fun failure(stages: List<PairingStage>) = (stages.last() as PairingStage.Failed).reason

    private fun assertNothingStored() {
        assertFalse(state.isCompanion)
        assertNull(rows.rows)
        assertNull(state.token())
    }

    @Test
    fun aPhoneApprovalLinksTheTablet() {
        val stale = keys.deviceId
        val stages = pair("${gmweb.server.origin}/app")

        val code = stages.filterIsInstance<PairingStage.ShowCode>().single()
        assertEquals("GMWEB:PAIR:1:ABCDEFGH23", code.qrText)
        assertEquals("ABCDEFGH23", code.code)
        assertTrue(code.expiresAt > System.currentTimeMillis())
        assertEquals(
            listOf(PairingStage.Preparing, code, PairingStage.Verifying, PairingStage.Linked),
            stages,
        )
        assertTrue(state.isCompanion)
        assertEquals("device-token", state.token())
        assertEquals(gmweb.server.origin, state.serverOrigin)
        assertEquals(setOf("READ_MESSAGES", "SEND_MESSAGES"), state.capabilities)
        assertEquals(gmweb.certificate, state.certificate)
        val pinned = state.pinned!!
        assertEquals(keys.deviceId, pinned.deviceId)
        assertEquals(keys.encryptionPublicB64, pinned.encryptionPublicKeyB64)
        assertEquals(gmweb.server.origin, pinned.webOrigin)
        assertEquals(5L, pinned.trustSequence)
        assertEquals(64, pinned.transcriptHash.length)
        assertNotEquals("a new pairing starts from new keys", stale, keys.deviceId)
        assertEquals(1, mirrorWipes)

        val session = JSONObject(gmweb.server.requests.first().body)
        assertEquals("ANDROID_TABLET", session.getString("deviceType"))
        assertTrue(gmweb.server.requests.none { "authorization" in it.headers })
    }

    @Test
    fun aSubstitutedTranscriptIsRejected() {
        val substitutions: List<(JSONObject) -> Unit> = listOf(
            { it.put("webSigningPublicKey", "other") },
            { it.put("webEncryptionPublicKey", "other") },
            { it.put("webDeviceId", "other") },
            { it.put("ephemeralPublicKey", "other") },
            { it.put("nonce", "other") },
            { it.put("webOrigin", "https://evil.example") },
            { it.put("protocol", "other") },
            { it.put("deviceType", "WEB_PWA") },
            { it.put("pairingSessionId", "other") },
            { it.put("origin", "https://evil.example") },
            { it.put("transcriptHash", "0".repeat(64)) },
        )
        for ((index, substitute) in substitutions.withIndex()) {
            // A lying server hashes what it sends, so only the echo checks can catch it.
            gmweb.tamperQr = { qr ->
                substitute(qr)
                if (index != substitutions.lastIndex) {
                    runCatching { PairingProtocol.transcriptHash(qr) }.onSuccess { qr.put("transcriptHash", it) }
                }
            }
            val stages = pair()
            assertEquals("substitution $index", PairingFailure.TAMPERED, failure(stages))
            assertTrue("no code for a bad transcript", stages.none { it is PairingStage.ShowCode })
            assertNothingStored()
        }
    }

    @Test
    fun aCertificateThePhoneDidNotSignIsRejected() {
        gmweb.tamperCertificate = { it.put("trustSequence", 9) }
        assertEquals(PairingFailure.CERTIFICATE, failure(pair()))
        assertNothingStored()
    }

    @Test
    fun aChallengeForAnotherBindingIsNotSigned() {
        gmweb.tamperChallenge = { it.put("webOrigin", "https://evil.example") }
        assertEquals(PairingFailure.TAMPERED, failure(pair()))
        assertNothingStored()
        assertTrue(gmweb.server.requests.none { it.path == "/api/v1/pairing/complete" })
    }

    @Test
    fun anExpiredCodeFails() {
        gmweb.expired = true
        assertEquals(PairingFailure.EXPIRED, failure(pair()))
        assertNothingStored()
    }

    @Test
    fun aRefusedCompletionStoresNothing() {
        gmweb.completeReply = { Reply(403, """{"error":"certificate_mismatch"}""") }
        assertEquals(PairingFailure.SERVER, failure(pair()))
        assertNothingStored()
    }

    @Test
    fun aCompletionWithoutATokenStoresNothing() {
        gmweb.completeReply = {
            Reply(body = JSONObject().put("ok", true).put("deviceId", it.getString("deviceId"))
                .put("deviceType", "ANDROID_TABLET").toString())
        }
        assertEquals(PairingFailure.SERVER, failure(pair()))
        assertNothingStored()
    }

    @Test
    fun aFailedStoreLeavesNothingAndEndsTheServerSession() {
        rows.failSave = true
        assertEquals(PairingFailure.STORAGE, failure(pair()))
        assertNothingStored()
        assertEquals("DELETE", gmweb.server.requests.last().method)
    }

    @Test
    fun aGatewayTurnedOnWhilePairingWins() {
        gmweb.beforeComplete = { blocker = LinkBlocker.GATEWAY_ON }
        assertEquals(PairingFailure.GATEWAY_ON, failure(pair()))
        assertNothingStored()
        assertEquals("DELETE", gmweb.server.requests.last().method)
    }

    @Test
    fun aBlockedDeviceChangesNothing() {
        val id = keys.deviceId
        for ((why, expected) in listOf(
            LinkBlocker.PRIMARY_ENROLLED to PairingFailure.PRIMARY_ENROLLED,
            LinkBlocker.GATEWAY_ON to PairingFailure.GATEWAY_ON,
        )) {
            blocker = why
            assertEquals(expected, failure(pair()))
        }
        assertEquals(id, keys.deviceId)
        assertEquals(0, mirrorWipes)
        assertEquals(0, gmweb.server.requests.size)
    }

    @Test
    fun aLinkedTabletIsNotPairedAgain() {
        pair()
        val id = keys.deviceId
        assertEquals(PairingFailure.ALREADY_LINKED, failure(pair()))
        assertEquals(id, keys.deviceId)
        assertTrue(state.isCompanion)
    }

    @Test
    fun aPlainHttpAddressIsRefused() {
        assertEquals(PairingFailure.BAD_ADDRESS, failure(pair("http://gmweb.example")))
    }

    @Test
    fun aServerWithoutAPrimaryPhoneSaysSo() {
        gmweb.primaryVerified = false
        assertEquals(PairingFailure.PHONE_NOT_SET_UP, failure(pair()))
    }

    @Test
    fun cancellingStopsThePolling(): Unit = runBlocking {
        gmweb.pendingPolls = Int.MAX_VALUE
        withTimeout(20_000) { pairing.start(gmweb.server.origin).first { it is PairingStage.ShowCode } }
        Thread.sleep(200)
        val after = gmweb.server.requests.size
        Thread.sleep(200)
        assertEquals(after, gmweb.server.requests.size)
    }

    @Test
    fun onlyCapabilitiesThePhoneSignedAreKept() {
        gmweb.completeCapabilities = listOf("READ_MESSAGES", "SEND_MESSAGES", "MANAGE_DEVICES", "READ_OTP")
        pair()
        assertEquals(setOf("READ_MESSAGES", "SEND_MESSAGES"), state.capabilities)
    }

    @Test
    fun aSignedCertificateForAnotherDevicesKeysIsRejected() {
        val other = CryptoFixtures.point(CryptoFixtures.pair()).let(MessageCrypto::b64)
        for (field in listOf("signingPublicKey", "encryptionPublicKey")) {
            gmweb.pendingPolls = 0
            gmweb.alterSignedCertificate = { it.put(field, other) }
            assertEquals(field, PairingFailure.CERTIFICATE, failure(pair()))
            assertNothingStored()
        }
    }

    @Test
    fun twoPairingsAtOnceMakeOneLink() = runBlocking {
        val second = TabletPairing(
            keys, state, { blocker }, { mirrorWipes++ },
            api = { origin, token -> CompanionApi(origin, token, gmweb.server.client) },
            pollMs = 1,
        )
        gmweb.pendingPolls = 20
        val ends = withTimeout(20_000) {
            listOf(pairing, second).map { async { it.start(gmweb.server.origin).toList().last() } }.awaitAll()
        }
        assertEquals(
            setOf(PairingStage.Linked, PairingStage.Failed(PairingFailure.ALREADY_LINKED)),
            ends.toSet(),
        )
        assertEquals(1, gmweb.server.requests.count { it.path == "/api/v1/pairing/session" })
        assertEquals(1, mirrorWipes)
    }

    @Test
    fun aLinkThatAppearsWhilePairingIsNotReplaced() {
        gmweb.beforeComplete = {
            state.link(
                LinkRecord("https://other.example", "other-token", "{}", emptySet(),
                    PinnedPrimary("tablet-other", "root", "https://other.example", 1, "hash", "enc")),
            )
        }
        assertEquals(PairingFailure.ALREADY_LINKED, failure(pair()))
        assertEquals("other-token", state.token())
        assertEquals("DELETE", gmweb.server.requests.last().method)
    }

    @Test
    fun theServerSessionIsEndedEvenWhenPairingIsCancelled(): Unit = runBlocking {
        val ended = CountDownLatch(1)
        gmweb.onUnlink = { ended.countDown() }
        lateinit var job: Job
        rows.onSave = {
            job.cancel()
            error("cancelled while storing")
        }
        job = launch(start = CoroutineStart.LAZY) { pairing.start(gmweb.server.origin).toList() }
        withTimeout(20_000) { job.join() }
        assertTrue(ended.await(10, TimeUnit.SECONDS))
    }

    @Test
    fun leavingWhileTheApprovalIsCheckedStillFinishesTheLink(): Unit = runBlocking {
        lateinit var job: Job
        gmweb.beforeComplete = { job.cancel() }
        job = launch(start = CoroutineStart.LAZY) { pairing.start(gmweb.server.origin).toList() }
        withTimeout(20_000) { job.join() }
        assertTrue(state.isCompanion)
        assertEquals("device-token", state.token())
        assertTrue("the session is kept", gmweb.server.requests.none { it.method == "DELETE" })
    }

    @Test
    fun aLimitThatFiresAfterTheLinkWasStoredStillReportsLinked() {
        val slow = TabletPairing(
            keys, state, { blocker }, { mirrorWipes++ },
            api = { origin, token -> CompanionApi(origin, token, gmweb.server.client) },
            pollMs = 1,
            finishMs = 2_000,
        )
        rows.onSave = { Thread.sleep(3_000) }
        val stages = runBlocking { withTimeout(20_000) { slow.start(gmweb.server.origin).toList() } }
        assertEquals(PairingStage.Linked, stages.last())
        assertTrue(state.isLinked)
    }

    @Test
    fun finishingTheApprovalIsBounded() {
        val slow = TabletPairing(
            keys, state, { blocker }, { mirrorWipes++ },
            api = { origin, token -> CompanionApi(origin, token, gmweb.server.client) },
            pollMs = 1,
            finishMs = 200,
        )
        gmweb.beforeComplete = { Thread.sleep(2_000) }
        val stages = runBlocking { withTimeout(20_000) { slow.start(gmweb.server.origin).toList() } }
        assertEquals(PairingFailure.NETWORK, failure(stages))
        assertNothingStored()
    }

    @Test
    fun aCodeOfAnotherShapeIsAServerErrorAndNeverShown() {
        for (code in listOf("abcdefgh23", "ABC", "ABCDEFGH234", "ABCDEFG-23", "")) {
            gmweb.pairingCode = code
            val stages = pair()
            assertEquals(code, PairingFailure.SERVER, failure(stages))
            assertTrue(code, stages.none { it is PairingStage.ShowCode })
            assertNothingStored()
        }
    }

    @Test
    fun anImpossiblePortIsAnAddressError() {
        val id = keys.deviceId
        assertEquals(PairingFailure.BAD_ADDRESS, failure(pair("https://gmweb.example:99999")))
        assertEquals(id, keys.deviceId)
        assertEquals(0, mirrorWipes)
    }
}
