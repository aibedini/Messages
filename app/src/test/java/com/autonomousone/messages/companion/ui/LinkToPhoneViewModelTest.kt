package com.autonomousone.messages.companion.ui

import com.autonomousone.messages.companion.LinkBlocker
import com.autonomousone.messages.companion.LinkStatus
import com.autonomousone.messages.companion.pairing.PairingFailure
import com.autonomousone.messages.companion.pairing.PairingStage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LinkToPhoneViewModelTest {

    private class Actions : LinkActions {
        override val status = MutableStateFlow(LinkStatus.NONE)
        var blocked: LinkBlocker? = null
        var server = ""
        var gatewayOffWorks = true
        var gatewayOffCalls = 0
        var unlinkFails = false
        /** Fails before the unlink is marked, so the tablet stays linked. */
        var unlinkFailsEarly = false
        var resumeGate: CompletableDeferred<Unit>? = null
        var gatewayGate: CompletableDeferred<Unit>? = null
        var unlinkCalls = 0
        var resumeCalls = 0
        val remembered = mutableListOf<String>()
        var exempt = true

        /** One channel per collection of [pair]; [running] counts the ones not yet cancelled. */
        val pairings = mutableListOf<Pair<String, Channel<PairingStage>>>()
        var running = 0

        override fun pair(serverUrl: String): Flow<PairingStage> = flow {
            val channel = Channel<PairingStage>(Channel.UNLIMITED)
            pairings += serverUrl to channel
            running++
            try {
                for (stage in channel) emit(stage)
            } finally {
                running--
            }
        }

        fun stage(stage: PairingStage) {
            pairings.last().second.trySend(stage)
        }

        override suspend fun blocker() = blocked
        override suspend fun knownServer() = server
        override fun rememberServer(url: String) {
            remembered += url
            server = url
        }
        override suspend fun linkInfo() = LinkInfo("https://gmweb.example", 1_000L, batteryRestricted = !exempt)

        override suspend fun unlink() {
            unlinkCalls++
            check(!unlinkFailsEarly)
            status.value = LinkStatus.UNLINKING
            check(!unlinkFails)
            status.value = LinkStatus.NONE
        }

        override suspend fun resumeUnlink() {
            resumeCalls++
            resumeGate?.await()
            check(!unlinkFails)
            status.value = LinkStatus.NONE
        }

        override suspend fun turnGatewayOff() {
            gatewayOffCalls++
            gatewayGate?.await()
            if (gatewayOffWorks) blocked = null
        }
    }

    private val actions = Actions()

    @Before fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun reset() = Dispatchers.resetMain()

    private fun model() = LinkToPhoneViewModel(actions)

    private fun showing(model: LinkToPhoneViewModel) = model.state.value

    private val code = PairingStage.ShowCode("GMWEB:PAIR:1:ABCDE12345", "ABCDE12345", 300_000)

    @Test
    fun anUnlinkedTabletStartsOnSetupWithTheKnownAddress() {
        actions.server = "https://gmweb.example"
        val model = model()
        assertEquals(LinkUiState.Setup(), showing(model))
        assertEquals("https://gmweb.example", model.address)
    }

    @Test
    fun pairingGoesThroughTheCodeToLinked() {
        val model = model()
        model.onAddressChange(" https://gmweb.example ")
        model.start()
        assertEquals("https://gmweb.example", actions.pairings.single().first)
        actions.stage(PairingStage.Preparing)
        assertEquals(LinkUiState.Working(verifying = false), showing(model))
        actions.stage(code)
        assertEquals(LinkUiState.Code(code.qrText, code.code, code.expiresAt), showing(model))
        actions.stage(PairingStage.Verifying)
        assertEquals(LinkUiState.Working(verifying = true), showing(model))
        actions.status.value = LinkStatus.LINKED
        actions.stage(PairingStage.Linked)
        assertEquals(LinkUiState.Linked("https://gmweb.example", 1_000L), showing(model))
    }

    @Test
    fun aBlankAddressStartsNothing() {
        model().start()
        assertTrue(actions.pairings.isEmpty())
    }

    @Test
    fun anExpiredCodeAsksForANewOneAndTheOldCollectionIsGone() {
        val model = model()
        model.onAddressChange("https://gmweb.example")
        model.start()
        actions.stage(PairingStage.Failed(PairingFailure.EXPIRED))
        assertEquals(LinkUiState.Setup(PairingFailure.EXPIRED), showing(model))
        model.start()
        assertEquals(2, actions.pairings.size)
    }

    @Test
    fun aNewCodeCancelsTheOldCollectionFirst() {
        val model = model()
        model.onAddressChange("https://gmweb.example")
        model.start()
        actions.stage(code)
        model.start()
        assertEquals(2, actions.pairings.size)
        assertEquals(1, actions.running)
        actions.pairings.first().second.trySend(PairingStage.Failed(PairingFailure.NETWORK))
        assertEquals(LinkUiState.Working(verifying = false), showing(model))
    }

    @Test
    fun cancelStopsTheCollectionAndGoesBackToSetup() {
        val model = model()
        model.onAddressChange("https://gmweb.example")
        model.start()
        actions.stage(code)
        model.cancel()
        assertEquals(0, actions.running)
        assertEquals(LinkUiState.Setup(), showing(model))
    }

    @Test
    fun aBlockedDeviceIsToldWhy() {
        actions.blocked = LinkBlocker.PRIMARY_ENROLLED
        assertEquals(LinkUiState.Blocked(LinkBlocker.PRIMARY_ENROLLED), showing(model()))
    }

    @Test
    fun aBlockerThatAppearsDuringPairingIsShownAsOne() {
        val model = model()
        model.onAddressChange("https://gmweb.example")
        model.start()
        actions.stage(PairingStage.Failed(PairingFailure.GATEWAY_ON))
        assertEquals(LinkUiState.Blocked(LinkBlocker.GATEWAY_ON), showing(model))
    }

    @Test
    fun comingBackAfterTheBlockerIsGoneShowsSetup() {
        actions.blocked = LinkBlocker.PRIMARY_ENROLLED
        val model = model()
        actions.blocked = null
        model.refresh()
        assertEquals(LinkUiState.Setup(), showing(model))
    }

    @Test
    fun turningTheGatewayOffContinuesToPairing() {
        actions.blocked = LinkBlocker.GATEWAY_ON
        actions.server = "https://gmweb.example"
        val model = model()
        model.turnGatewayOff()
        assertEquals(1, actions.gatewayOffCalls)
        assertEquals(1, actions.pairings.size)
    }

    @Test
    fun aGatewayThatStaysOnIsReported() {
        actions.blocked = LinkBlocker.GATEWAY_ON
        actions.gatewayOffWorks = false
        val model = model()
        model.turnGatewayOff()
        assertEquals(LinkUiState.Blocked(LinkBlocker.GATEWAY_ON, turnOffFailed = true), showing(model))
        assertTrue(actions.pairings.isEmpty())
    }

    @Test
    fun anUnfinishedUnlinkFoundOnArrivalIsFinished() {
        actions.status.value = LinkStatus.UNLINKING
        val gate = CompletableDeferred<Unit>().also { actions.resumeGate = it }
        val model = model()
        assertEquals(LinkUiState.Unlinking(), showing(model))
        assertEquals(1, actions.resumeCalls)
        gate.complete(Unit)
        assertEquals(LinkUiState.Setup(), showing(model))
    }

    @Test
    fun anUnfinishedUnlinkThatFailsAgainCanBeRetried() {
        actions.status.value = LinkStatus.UNLINKING
        actions.unlinkFails = true
        val model = model()
        assertEquals(LinkUiState.Unlinking(failed = true), showing(model))
        assertEquals(1, actions.resumeCalls)
        actions.unlinkFails = false
        model.retryUnlink()
        assertEquals(2, actions.resumeCalls)
        assertEquals(LinkUiState.Setup(), showing(model))
    }

    @Test
    fun anUnlinkThatLeavesTheTabletLinkedSaysSoAndIsAskedAgain() {
        actions.status.value = LinkStatus.LINKED
        actions.unlinkFailsEarly = true
        val model = model()
        model.unlink()
        assertEquals(LinkUiState.Linked("https://gmweb.example", 1_000L, unlinkFailed = true), showing(model))
        actions.unlinkFailsEarly = false
        model.unlink()
        assertEquals(2, actions.unlinkCalls)
        assertEquals(LinkUiState.Setup(), showing(model))
    }

    @Test
    fun anUnlinkThatBeginsElsewhereAfterAFailedOneIsStillFinished() {
        actions.status.value = LinkStatus.LINKED
        actions.unlinkFailsEarly = true
        val model = model()
        model.unlink()
        actions.status.value = LinkStatus.UNLINKING
        assertEquals(1, actions.resumeCalls)
        assertEquals(LinkUiState.Setup(), showing(model))
    }

    @Test
    fun anAddressNobodyEditedIsNotSaved() {
        actions.server = "https://known.example"
        val model = model()
        model.start()
        model.onLeft()
        assertTrue(actions.remembered.isEmpty())
    }

    @Test
    fun aMissingBatteryExemptionIsShownUntilItIsGiven() {
        actions.status.value = LinkStatus.LINKED
        actions.exempt = false
        val model = model()
        assertEquals(LinkUiState.Linked("https://gmweb.example", 1_000L, batteryRestricted = true), showing(model))
        actions.exempt = true
        model.refresh()
        assertEquals(LinkUiState.Linked("https://gmweb.example", 1_000L), showing(model))
    }

    @Test
    fun unlinkingEndsOnSetup() {
        actions.status.value = LinkStatus.LINKED
        val model = model()
        model.unlink()
        assertEquals(1, actions.unlinkCalls)
        assertEquals(LinkUiState.Setup(), showing(model))
    }

    @Test
    fun aFailedUnlinkStaysUnlinkingAndCanBeRetried() {
        actions.status.value = LinkStatus.LINKED
        actions.unlinkFails = true
        val model = model()
        model.unlink()
        assertEquals(LinkUiState.Unlinking(failed = true), showing(model))
        actions.unlinkFails = false
        model.retryUnlink()
        assertEquals(1, actions.resumeCalls)
        assertEquals(LinkUiState.Setup(), showing(model))
    }

    @Test
    fun whileTheGatewayTurnsOffAResumeChangesNothing() {
        actions.blocked = LinkBlocker.GATEWAY_ON
        actions.gatewayGate = CompletableDeferred()
        val model = model()
        model.turnGatewayOff()
        model.refresh()
        assertEquals(LinkUiState.Blocked(LinkBlocker.GATEWAY_ON, turningOff = true), showing(model))
    }

    @Test
    fun pairingDoesNotStartOnAScreenThatWasLeft() {
        actions.blocked = LinkBlocker.GATEWAY_ON
        actions.server = "https://gmweb.example"
        val gate = CompletableDeferred<Unit>().also { actions.gatewayGate = it }
        val model = model()
        model.turnGatewayOff()
        model.onLeft()
        gate.complete(Unit)
        assertTrue(actions.pairings.isEmpty())
        assertEquals(LinkUiState.Setup(), showing(model))
    }

    @Test
    fun theTypedAddressIsThereNextTime() {
        val first = model()
        first.onAddressChange("https://typed.example")
        first.onLeft()
        assertEquals("https://typed.example", model().address)
    }

    @Test
    fun theCountdownRoundsUpAndStopsAtZero() {
        assertEquals("5:00", countdown(expiresAt = 300_000, now = 0))
        assertEquals("0:01", countdown(expiresAt = 300_000, now = 299_500))
        assertEquals("0:00", countdown(expiresAt = 300_000, now = 400_000))
    }
}
