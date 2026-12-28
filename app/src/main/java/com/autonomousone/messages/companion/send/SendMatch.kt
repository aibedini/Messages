package com.autonomousone.messages.companion.send

import com.autonomousone.messages.companion.data.MirrorMessage
import com.autonomousone.messages.companion.data.MirrorOutbox

/**
 * Which synced message is which outbox row, ported from `findSendEvidence`.
 *
 * Only an id ([exact]) proves a message is a row's send. The same-text fallback of [match] is a guess:
 * good enough to show a send once, never to delete a row, fail it, stop asking about it or decide a
 * retry. The one exception is a row whose command the phone completed.
 */
object SendMatch {

    /** How far the phone's clock may be behind the tablet's. */
    const val CLOCK_SKEW_MS = 120_000L

    /** The message carrying the row's client message id, else the command id the phone stamps on it. */
    fun exact(row: MirrorOutbox, messages: List<MirrorMessage>): MirrorMessage? =
        messages.firstOrNull { it.direction == "out" && it.clientMessageId == row.clientMessageId }
            ?: messages.firstOrNull {
                it.direction == "out" && row.commandId != null && it.originCommandId == row.commandId
            }

    /**
     * For display: [exact] matches, then, for a row written from the phone's SMS store with neither
     * id, the only outgoing message of the conversation with the same text, dated after the press. Two
     * candidates, or two rows that could claim one message, match nothing.
     *
     * @return the message of each matched row, by the row's client message id.
     */
    fun match(rows: List<MirrorOutbox>, messages: List<MirrorMessage>): Map<String, MirrorMessage> {
        val exact = rows.mapNotNull { row -> exact(row, messages)?.let { row.clientMessageId to it } }.toMap()
        val taken = exact.values.mapTo(HashSet()) { it.messageId }
        val candidates = rows.filter { it.clientMessageId !in exact && mayBeOnThePhone(it) }.associateWith { row ->
            messages.filter {
                it.messageId !in taken && it.direction == "out" && it.clientMessageId == null &&
                    (it.originCommandId == null || it.originCommandId == row.commandId) &&
                    it.conversationId == row.conversationId && it.body == row.body &&
                    it.dateMs >= row.createdAt - CLOCK_SKEW_MS
            }
        }
        val claims = candidates.values.flatten().groupingBy { it.messageId }.eachCount()
        return exact + candidates.mapNotNull { (row, found) ->
            found.singleOrNull()?.takeIf { claims[it.messageId] == 1 }?.let { row.clientMessageId to it }
        }
    }

    /** A row never posted, or refused before the phone had it, has no message there. */
    private fun mayBeOnThePhone(row: MirrorOutbox) = when (row.state) {
        OutboxState.QUEUED -> false
        OutboxState.FAILED -> row.errorCode == SendStatus.MESSAGE_FAILED
        else -> true
    }
}
