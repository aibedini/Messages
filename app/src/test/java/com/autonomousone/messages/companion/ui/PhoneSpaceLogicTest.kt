package com.autonomousone.messages.companion.ui

import com.autonomousone.messages.companion.data.MirrorConversation
import com.autonomousone.messages.companion.data.MirrorMessage
import com.autonomousone.messages.companion.data.MirrorOutbox
import com.autonomousone.messages.companion.send.CanRetry
import com.autonomousone.messages.companion.send.Freshness
import com.autonomousone.messages.companion.send.LineChoice
import com.autonomousone.messages.companion.send.OutboxState
import com.autonomousone.messages.companion.send.PhoneLine
import com.autonomousone.messages.companion.send.PhoneLinesState
import com.autonomousone.messages.companion.send.Presence
import com.autonomousone.messages.companion.send.SendRejection
import com.autonomousone.messages.companion.send.SimDiscovery
import com.autonomousone.messages.companion.sync.SyncError
import com.autonomousone.messages.companion.sync.SyncUiState
import com.autonomousone.messages.navigation.AppLaunchTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneSpaceLogicTest {

    private fun sim(ref: String, slot: Int = 0) = PhoneLine(ref, slot, "Line", "Carrier", slot == 0)

    private fun lines(
        vararg lines: PhoneLine,
        freshness: Freshness = Freshness.FRESH,
        presence: Presence = Presence.ONLINE,
    ) = PhoneLinesState(lines.toList(), SimDiscovery.OK, freshness, presence, lastSeenAt = 500)

    private fun message(
        id: String,
        at: Long,
        direction: String = "in",
        body: String = id,
        status: Int = -1,
        clientMessageId: String? = null,
    ) = MirrorMessage(
        messageId = id, conversationId = "c", direction = direction, body = body, dateMs = at,
        status = status, clientMessageId = clientMessageId, locked = direction.isEmpty(),
    )

    private fun row(
        id: String,
        state: String,
        body: String = "hi",
        at: Long = 1_000,
        error: String? = null,
    ) = MirrorOutbox(
        clientMessageId = id, conversationId = "c", recipient = "+989120000000", body = body, simRef = null,
        androidThreadId = 1, idempotencyKey = null, payload = null, targetAgentId = null, commandId = null,
        state = state, errorCode = error, createdAt = at, updatedAt = at,
    )

    private fun bubbles(items: List<ThreadItem>) = items.filterIsInstance<ThreadItem.Bubble>()

    @Test
    fun tabsOnlyOnALinkedTabletThatHasSms() {
        assertTrue(showsSpaceTabs(linked = true, smsCapable = true))
        assertFalse(showsSpaceTabs(linked = false, smsCapable = true))
        assertFalse(showsSpaceTabs(linked = true, smsCapable = false))
    }

    @Test
    fun theLastTabIsRememberedAndTheFirstIsThePhone() {
        assertEquals(Space.TABLET, Space.remembered("TABLET"))
        assertEquals(Space.PHONE, Space.remembered(null))
        assertEquals(Space.PHONE, Space.remembered("something else"))
    }

    @Test
    fun theBannerPutsWhatNeedsTheUserFirst() {
        val offline = lines(presence = Presence.OFFLINE)
        fun banner(error: SyncError?) = bannerOf(SyncUiState(error = error, firstSync = true, lastSyncedAt = 9), offline)
        assertEquals(PhoneBanner.UpdateRequired, banner(SyncError.UPDATE_REQUIRED))
        assertEquals(PhoneBanner.LinkAgain, banner(SyncError.STORAGE))
        assertEquals(PhoneBanner.LinkAgain, banner(SyncError.KEYS))
        assertEquals(PhoneBanner.TabletOffline(500, 9), banner(SyncError.NETWORK))
        assertEquals(PhoneBanner.ServerTrouble, banner(SyncError.SERVER))
        assertEquals(PhoneBanner.ServerTrouble, banner(SyncError.INVALID_RESPONSE))
        assertEquals(PhoneBanner.PhoneOffline(500), banner(null))
        assertEquals(PhoneBanner.PhoneNeverSeen, bannerOf(SyncUiState(), lines(presence = Presence.NEVER_SEEN)))
        assertNull(bannerOf(SyncUiState(), lines()))
        assertNull(bannerOf(SyncUiState(), PhoneLinesState()))
    }

    @Test
    fun aRowWithoutReadableTextIsLocked() {
        val rows = phoneRows(
            listOf(
                MirrorConversation("a", title = "Sara", preview = "hello", lastAt = 3, unreadCount = 2),
                MirrorConversation("b", title = "Bank", preview = "", lastAt = 2),
                MirrorConversation("c", title = "Ali", preview = "older", lastAt = 1),
            ),
            lockedHeads = setOf("c"),
        )
        assertEquals(listOf(false, true, true), rows.map { it.locked })
        assertEquals(listOf(true, false, false), rows.map { it.unread })
    }

    @Test
    fun brandedSendersCannotBeRepliedTo() {
        assertTrue(isReplyableAddress("+989120000000"))
        assertTrue(isReplyableAddress("3000"))
        assertFalse(isReplyableAddress("PARSIANBANK"))
        assertFalse(isReplyableAddress("Ssh3-652"))
        assertFalse(isReplyableAddress(" "))
    }

    @Test
    fun aRunOfLockedMessagesIsOneRowAndDaysSeparate() {
        val day = 24 * 3_600_000L
        val items = threadItems(
            listOf(message("1", day), message("2", day + 1, ""), message("3", day + 2, ""), message("4", 3 * day)),
            emptyList(),
        )
        assertEquals(
            listOf("Bubble", "Day", "Locked", "Bubble", "Day"),
            items.map { it.javaClass.simpleName },
        )
        assertEquals(2, items.filterIsInstance<ThreadItem.Locked>().single().count)
    }

    @Test
    fun theOutboxRowStandsInForItsSyncedMessage() {
        val items = threadItems(
            listOf(message("m", 1_100, "out", "hi", status = 32, clientMessageId = "r")),
            listOf(row("r", OutboxState.ACCEPTED)),
        )
        val bubble = bubbles(items).single()
        assertEquals("r", bubble.rowId)
        assertEquals(StatusNote.PHONE_SENDING, bubble.note)
    }

    @Test
    fun aGuessedMessageThatFailedStaysVisible() {
        val messages = listOf(message("m", 1_100, "out", "hi", status = 64))
        val items = bubbles(threadItems(messages, listOf(row("r", OutboxState.SENT))))
        assertEquals(2, items.size)
        // The guess decides nothing: the row still says what its command says.
        assertEquals(StatusNote.SENT, items.single { it.rowId == "r" }.note)
        assertEquals(StatusNote.NOT_SENT, items.single { it.rowId == null }.note)
    }

    @Test
    fun aGuessedMessageThatDidNotFailIsHidden() {
        val messages = listOf(message("m", 1_100, "out", "hi", status = 0))
        val bubble = bubbles(threadItems(messages, listOf(row("r", OutboxState.SENT)))).single()
        assertEquals(StatusNote.SENT, bubble.note)
    }

    @Test
    fun nothingIsSentBeforeThePhoneSaysSo() {
        fun note(state: String) = bubbles(threadItems(emptyList(), listOf(row("r", state)))).single()
        assertEquals(StatusNote.WAITING_CONNECTION, note(OutboxState.QUEUED).note)
        assertEquals(StatusNote.WAITING_CONNECTION, note(OutboxState.POSTING).note)
        assertEquals(StatusNote.WAITING_PHONE, note(OutboxState.ACCEPTED).note)
        assertEquals(StatusNote.PHONE_SENDING, note(OutboxState.SENDING).note)
        assertTrue(note(OutboxState.QUEUED).canDelete)
        assertFalse(note(OutboxState.ACCEPTED).canDelete)
    }

    @Test
    fun aFailureSaysWhetherItMayHaveLeft() {
        fun bubble(state: String, error: String?) =
            bubbles(threadItems(emptyList(), listOf(row("r", state, error = error)))).single()
        assertEquals(StatusNote.NOT_SENT_SIM, bubble(OutboxState.FAILED, "SIM_NOT_AVAILABLE").note)
        assertEquals(StatusNote.EXPIRED, bubble(OutboxState.FAILED, "EXPIRED").note)
        assertEquals(CanRetry.YES, bubble(OutboxState.FAILED, "EXPIRED").canRetry)
        val reported = bubble(OutboxState.FAILED, "MESSAGE_FAILED")
        assertEquals(CanRetry.AFTER_CONFIRMATION, reported.canRetry)
        assertEquals(StatusNote.MAYBE_SENT, reported.note)
        val unknown = bubble(OutboxState.UNCONFIRMED, "PHONE_UNCONFIRMED")
        assertEquals(StatusNote.MAYBE_SENT, unknown.note)
        assertEquals(CanRetry.NO, unknown.canRetry)
        assertTrue(unknown.canDelete)
    }

    @Test
    fun theDefaultNamesASimOnlyWhenItIsCertain() {
        fun default(state: PhoneLinesState) =
            (lineOptions(state, null, TabletSms.READY).first().target as LineTarget.PhoneDefault).line
        assertEquals(sim("a"), default(lines(sim("a"))))
        assertNull(default(lines(sim("a"), sim("b", 1))))
        assertNull(default(lines(sim("a"), freshness = Freshness.STALE)))
    }

    @Test
    fun aPinnedConversationKeepsItsSimAndSaysWhyOthersAreOff() {
        val options = lineOptions(lines(sim("a"), sim("b", 1)), "b", TabletSms.NO_SMS)
        assertEquals(
            listOf(LineDisabled.PINNED_OTHER, null, LineDisabled.TABLET_NO_SMS),
            options.map { it.disabled },
        )
        assertEquals(LineTarget.PhoneSim("b", sim("b", 1)), selectedLine(options, "b", "a"))
    }

    @Test
    fun aPinnedSimThatIsGoneIsShownAsGone() {
        val options = lineOptions(lines(sim("a")), "z", TabletSms.NOT_ALLOWED)
        assertEquals(LineTarget.PhoneSim("z", null, gone = true), selectedLine(options, "z", null))
        assertEquals(
            listOf(LineDisabled.PINNED_OTHER, LineDisabled.UNAVAILABLE, LineDisabled.TABLET_NOT_ALLOWED),
            options.map { it.disabled },
        )
    }

    @Test
    fun anOldSimListCanStillBeNamedBecauseThePhoneChecksIt() {
        val options = lineOptions(lines(sim("a"), freshness = Freshness.OLD), null, TabletSms.READY)
        assertEquals(listOf(null, null, null), options.map { it.disabled })
    }

    @Test
    fun aLineShownWithASimNameIsSentWithThatSim() {
        val options = lineOptions(lines(sim("a")), null, TabletSms.READY)
        assertEquals(LineChoice.Sim("a"), selectedLine(options, null, null).choice())
        val nameless = sim("a").copy(simRef = null)
        val unnamed = lineOptions(lines(nameless), null, TabletSms.READY)
        assertEquals(LineTarget.PhoneDefault(null), selectedLine(unnamed, null, null))
        assertEquals(LineChoice.Default, selectedLine(unnamed, null, null).choice())
    }

    @Test
    fun aSimThatIsNotListedIsGoneOnlyWhenTheListIsCurrent() {
        fun named(state: PhoneLinesState, pinned: String?, picked: String?) =
            lineOptions(state, pinned, TabletSms.READY, picked)
                .single { (it.target as? LineTarget.PhoneSim)?.simRef == "z" }
        val current = named(lines(sim("a")), "z", null)
        assertEquals(LineDisabled.UNAVAILABLE, current.disabled)
        assertTrue((current.target as LineTarget.PhoneSim).gone)
        for (state in listOf(
            lines(sim("a"), freshness = Freshness.STALE),
            lines(freshness = Freshness.NEVER_REPORTED),
            lines(freshness = Freshness.FRESH).copy(discovery = SimDiscovery.UNAVAILABLE),
        )) {
            for (option in listOf(named(state, "z", null), named(state, null, "z"))) {
                assertNull(option.disabled)
                assertFalse((option.target as LineTarget.PhoneSim).gone)
            }
        }
    }

    @Test
    fun aNumberIsIsolatedButANameIsNot() {
        assertEquals("\u2066+98 912 000 0002\u2069", isolateNumber("+98 912 000 0002"))
        assertEquals("BankExample", isolateNumber("BankExample"))
        assertEquals("مریم", isolateNumber("مریم"))
    }

    @Test
    fun aHandOffNeedsTheSameNumberNotJustTheSameEnding() {
        assertTrue(samePerson("+989120000002", "09120000002"))
        assertTrue(samePerson("09120000002", "09120000002"))
        assertFalse(samePerson("09120000002", "09350000002"))
    }

    @Test
    fun aSimNamedAfterItsSlotIsNotNamedTwice() {
        assertTrue(isSlotName("SIM 1", 0))
        assertTrue(isSlotName("sim2", 1))
        assertFalse(isSlotName("SIM 1", 1))
        assertFalse(isSlotName("Work", 0))
    }

    @Test
    fun lockedKeysAreSaidWhenNothingElseIs() {
        val degraded = SyncUiState(keysDegraded = true)
        assertEquals(PhoneBanner.KeysDegraded, bannerOf(degraded, lines()))
        assertEquals(PhoneBanner.UpdateRequired, bannerOf(degraded.copy(error = SyncError.UPDATE_REQUIRED), lines()))
    }

    @Test
    fun aTabletTargetSelectsTheTabletTab() {
        assertEquals(Space.TABLET, spaceFor(AppLaunchTarget.Conversation(1, "0912", "a"), linked = true))
        assertEquals(Space.PHONE, spaceFor(AppLaunchTarget.PhoneConversation("c"), linked = true))
        assertNull(spaceFor(AppLaunchTarget.PhoneLinkScreen, linked = true))
        // Nothing is remembered before a link, so that a new one opens on the phone tab.
        assertNull(spaceFor(AppLaunchTarget.Conversation(1, "0912", "a"), linked = false))
    }

    @Test
    fun aPickedSimIsNamedToTheSender() {
        val options = lineOptions(lines(sim("a"), sim("b", 1)), null, TabletSms.READY)
        assertEquals(LineTarget.PhoneDefault(null), selectedLine(options, null, null))
        assertEquals(LineChoice.Default, selectedLine(options, null, null).choice())
        assertEquals(LineChoice.Sim("b"), selectedLine(options, null, "b").choice())
    }

    @Test
    fun thePhoneLineSaysWhyItCannotSend() {
        val conversation = MirrorConversation("c", address = "+989120000000", androidThreadId = 4)
        val default = LineTarget.PhoneDefault(null)
        fun block(
            c: MirrorConversation = conversation,
            canSend: Boolean = true,
            state: PhoneLinesState = lines(sim("a")),
            target: LineTarget = default,
        ) = phoneBlock(c, canSend, state, target)
        assertNull(block())
        assertNull(block(state = lines(presence = Presence.OFFLINE)))
        assertEquals(SendRejection.SEND_NOT_ALLOWED, block(canSend = false))
        assertEquals(SendRejection.NOT_REPLYABLE, block(c = conversation.copy(address = "BANK")))
        assertEquals(SendRejection.NO_RECIPIENT, block(c = conversation.copy(address = "")))
        assertEquals(SendRejection.THREAD_UNAVAILABLE, block(c = conversation.copy(androidThreadId = null)))
        assertEquals(SendRejection.SIM_UNAVAILABLE, block(target = LineTarget.PhoneSim("z", null)))
        assertNull(block(state = lines(sim("a"), freshness = Freshness.OLD), target = LineTarget.PhoneSim("z", null)))
        assertEquals(SendRejection.PHONE_NEVER_SEEN, block(state = lines(sim("a"), presence = Presence.NEVER_SEEN)))
    }

    @Test
    fun aHandOffKeepsWhatTheTabletThreadAlreadyHeld() {
        assertEquals("new", handoffDraft("", "new"))
        assertEquals("old\nnew", handoffDraft("old", "new"))
        assertEquals("old", handoffDraft("old", " "))
        assertEquals("same", handoffDraft("same", "same"))
    }
}
