package com.autonomousone.messages.repository

import com.autonomousone.messages.data.ConversationPreferenceEntity
import com.autonomousone.messages.data.MessageCategory
import com.autonomousone.messages.utils.DiagnosticLog

/**
 * LOCAL spam quarantine (v3.4.0 FEATURE 15, revised in v3.11.18).
 *
 * WHAT THIS IS — AND IS NOT
 * -------------------------
 * "Mark as spam" is a LOCAL, reversible, QUARANTINE-ONLY action: the conversation
 * moves to the Spam folder, its notification and unread badge are suppressed, but
 * the sender is NOT blocked and no message is deleted. Blocking is a separate,
 * explicit operation.
 *
 * Legacy rows may still carry `spamBlockedByReport` from versions where a report
 * also blocked. Not-Spam must return the conversation to the Inbox without ever
 * unblocking a number the user had blocked manually; the provenance fields are
 * retained so those old rows can still be undone correctly.
 */
object SpamReportPolicy {

    /** Category a reported conversation resolves to while the report stands. */
    val REPORTED_CATEGORY: MessageCategory = MessageCategory.SPAM

    /**
     * Effective category for a conversation, applying the user's spam report and
     * category override on top of the automatic classifier result.
     *
     * Precedence, highest first:
     *  1. an explicit spam report (SPAM) — it is a deliberate user decision;
     *  2. the user's category override;
     *  3. the automatic classifier;
     *  4. UNKNOWN.
     */
    fun effectiveCategory(
        preference: ConversationPreferenceEntity?,
        automatic: MessageCategory?
    ): MessageCategory {
        if (preference?.spam == true) return REPORTED_CATEGORY
        val override = preference?.categoryOverride
        if (override != null) return MessageCategory.from(override)
        return automatic ?: MessageCategory.UNKNOWN
    }
}

/**
 * The complete, already-decided effect of ONE user action.
 *
 * Produced by a pure policy function and then applied; keeping the decision and
 * the writing apart is what makes the provenance rules testable.
 */
data class SpamActionPlan(
    /** Normalized address the blocklist must be written with. */
    val normalizedAddress: String,
    /** Add the address to the blocklist. */
    val blockAddress: Boolean,
    /** Remove the address from the blocklist. */
    val unblockAddress: Boolean,
    /** New value of `conversation_preferences.spam`. */
    val spam: Boolean,
    /** New value of `conversation_preferences.spamBlockedByReport`. */
    val blockedByReport: Boolean,
    /**
     * True only when this report created the block, i.e. Undo may remove it.
     * Carried explicitly so the caller never has to re-derive it.
     */
    val clearBlockProvenanceOnUndo: Boolean
) {
    companion object {

        /**
         * Plan for "Mark as spam".
         *
         * This is QUARANTINE ONLY: it moves the conversation to Spam and never blocks the sender.
         * Blocking is a separate explicit action ([block]); conflating the two made marking an
         * archived ad silently block a number the user never chose to block.
         */
        fun report(normalizedAddress: String): SpamActionPlan = SpamActionPlan(
            normalizedAddress = normalizedAddress,
            blockAddress = false,
            unblockAddress = false,
            spam = true,
            blockedByReport = false,
            clearBlockProvenanceOnUndo = false
        )

        /**
         * Plan for "Not spam".
         *
         * @param blockedByReport the PROVENANCE read back from the stored
         *   preference. Only a block the report itself created is removed; a
         *   number the user had blocked manually stays blocked.
         */
        fun notSpam(
            normalizedAddress: String,
            blockedByReport: Boolean
        ): SpamActionPlan = SpamActionPlan(
            normalizedAddress = normalizedAddress,
            blockAddress = false,
            unblockAddress = blockedByReport,
            spam = false,
            blockedByReport = false,
            clearBlockProvenanceOnUndo = blockedByReport
        )

        /**
         * Plan for a plain Block / Unblock from Conversation Info. It touches the
         * blocklist ONLY: an explicit manual block must never be recorded as
         * spam-report provenance, or a later Not-Spam would silently unblock it.
         */
        fun block(normalizedAddress: String, blocked: Boolean): SpamActionPlan =
            SpamActionPlan(
                normalizedAddress = normalizedAddress,
                blockAddress = blocked,
                unblockAddress = !blocked,
                spam = false,
                blockedByReport = false,
                clearBlockProvenanceOnUndo = false
            )
    }
}

/**
 * The blocklist + user-state writes a plan needs. Deliberately narrow so the
 * planner is testable and so this feature can never reach around the existing
 * `BlocklistRepository` / `ConversationPreferenceRepository` authorities.
 */
interface SpamBlockPort {
    fun isBlocked(normalizedAddress: String): Boolean
    fun block(address: String)
    fun unblock(address: String)
    suspend fun markSpam(threadId: Long, blockedByReport: Boolean, now: Long)
    suspend fun clearSpam(threadId: Long, clearBlockProvenance: Boolean, now: Long)

    /**
     * Learn from "Not spam": stop the automatic heuristic from filing this conversation as spam
     * again. The production port pins the category to PERSONAL; a test fake may keep the default
     * no-op, because the spam-flag write above is the only durable contract those tests assert.
     */
    suspend fun markNotSpam(threadId: Long, now: Long) = Unit

    /** Learn this sender pattern for the adaptive spam heuristic. Local only, no body stored. */
    fun learnBlocked(address: String) = Unit

    /** Forget the sender pattern when the user says it was not spam. */
    fun forgetBlocked(address: String) = Unit

    /** Learn the style of the reported message; implementations must not store the raw body. */
    fun learnExample(address: String, body: String?) = Unit
}

/**
 * Applies [SpamActionPlan]s. Every write goes through the existing authorities:
 * the ONE blocklist (`BlocklistRepository`) and the field-scoped
 * `ConversationPreferenceDao` writers. Nothing here deletes a message.
 */
class SpamRepository(
    private val port: SpamBlockPort,
    private val now: () -> Long = System::currentTimeMillis
) {

    /**
     * "Mark as spam": quarantine the conversation, never block the sender.
     *
     * A block is a separate deliberate action; marking an archived ad as spam
     * must not silently stop a number from reaching the phone.
     */
    suspend fun reportSpam(
        threadId: Long,
        address: String,
        body: String? = null,
    ): SpamReportOutcome {
        val normalized = BlocklistRepository.normalize(address)
        if (normalized.isBlank()) {
            return SpamReportOutcome.InvalidAddress
        }
        val plan = SpamActionPlan.report(normalized)

        // NOTE: the category override is deliberately NOT cleared. A report is a
        // reversible user action, and destroying an unrelated user preference to
        // make the report visible would lose data on Undo. SpamReportPolicy
        // .effectiveCategory instead ranks an active report ABOVE the override.
        port.markSpam(threadId, plan.blockedByReport, now())
        port.learnBlocked(address)
        port.learnExample(address, body)

        DiagnosticLog.event(
            "SPAM_ACTION",
            "thread=$threadId reported=1 blocked=false"
        )
        return SpamReportOutcome.Reported(plannedUnblockOnUndo = false)
    }

    /** "Not spam": returns the conversation to the Inbox without deleting anything. */
    suspend fun notSpam(threadId: Long, address: String, blockedByReport: Boolean): SpamReportOutcome {
        val normalized = BlocklistRepository.normalize(address)
        if (normalized.isBlank()) {
            return SpamReportOutcome.InvalidAddress
        }
        val plan = SpamActionPlan.notSpam(normalized, blockedByReport)
        if (plan.unblockAddress) port.unblock(address)
        port.clearSpam(threadId, plan.clearBlockProvenanceOnUndo, now())
        port.markNotSpam(threadId, now())
        port.forgetBlocked(address)

        DiagnosticLog.event(
            "SPAM_ACTION",
            "thread=$threadId reported=0 unblocked=${plan.unblockAddress} learned=not_spam"
        )
        return SpamReportOutcome.NotSpam(unblocked = plan.unblockAddress)
    }

    /**
     * Plain manual Block / Unblock. Never touches the spam flag, so a manual
     * block performed in Conversation Info stays the user's own decision.
     */
    suspend fun setBlocked(address: String, blocked: Boolean): SpamReportOutcome {
        val normalized = BlocklistRepository.normalize(address)
        if (normalized.isBlank()) {
            return SpamReportOutcome.InvalidAddress
        }
        val plan = SpamActionPlan.block(normalized, blocked)
        if (plan.blockAddress) port.block(address) else port.unblock(address)

        DiagnosticLog.event("SPAM_ACTION", "manual_block=$blocked")
        return SpamReportOutcome.BlockChanged(blocked = blocked)
    }

    /** The address whose active notification must be cancelled after a report. */
    fun notificationIdentity(address: String): Int = address.hashCode()
}

/** Result of a spam/block action, so the UI never has to guess what happened. */
sealed interface SpamReportOutcome {
    /** This report created the block, so Undo will unblock. */
    data class Reported(val plannedUnblockOnUndo: Boolean) : SpamReportOutcome

    data class NotSpam(val unblocked: Boolean) : SpamReportOutcome

    data class BlockChanged(val blocked: Boolean) : SpamReportOutcome

    /** Address was blank/unusable — nothing was written. */
    data object InvalidAddress : SpamReportOutcome
}
