package com.autonomousone.messages.companion.send

import com.autonomousone.messages.companion.data.MirrorMessage
import com.autonomousone.messages.companion.data.MirrorOutbox

/**
 * Which synced message is which outbox row, ported from `findSendEvidence`. The outbox and the screen
 * both use it, so a send is never shown twice.
 */
object SendMatch {

    /** How far the phone's clock may be behind the tablet's. */
    const val CLOCK_SKEW_MS = 120_000L

    /**
     * Exact ids first: the client message id, then the command id the phone stamps on its row. A row
     * written from the phone's SMS store can carry neither, so last comes the only outgoing message of
     * the conversation with the same text, dated after the press. Two candidates, or two rows that
     * could claim one message, match nothing.
     *
     * @return the message of each matched row, by the row's client message id.
     */
    fun match(rows: List<MirrorOutbox>, messages: List<MirrorMessage>): Map<String, MirrorMessage> {
        val exact = rows.mapNotNull { row ->
            val message = messages.firstOrNull { it.direction == "out" && it.clientMessageId == row.clientMessageId }
                ?: messages.firstOrNull {
                    it.direction == "out" && row.commandId != null && it.originCommandId == row.commandId
                }
            message?.let { row.clientMessageId to it }
        }.toMap()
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
