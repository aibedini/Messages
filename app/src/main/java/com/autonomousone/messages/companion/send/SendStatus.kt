package com.autonomousone.messages.companion.send

import com.autonomousone.messages.companion.data.MirrorMessage
import com.autonomousone.messages.companion.data.MirrorOutbox

/** The values of [MirrorOutbox.state]. */
object OutboxState {
    /** Saved; no POST has been made. */
    const val QUEUED = "QUEUED"
    /** A POST was made and its outcome is unknown: the server may hold the command. */
    const val POSTING = "POSTING"
    /** The server holds the command. */
    const val ACCEPTED = "ACCEPTED"
    /** The phone is executing it. */
    const val SENDING = "SENDING"
    /** The phone completed it: handed to its radio, or held there for a call to end. */
    const val SENT = "SENT"
    /** The phone surely did not send it. */
    const val FAILED = "FAILED"
    /** Failed, and the phone may have sent it. */
    const val UNCONFIRMED = "UNCONFIRMED"

    val ALL = listOf(QUEUED, POSTING, ACCEPTED, SENDING, SENT, FAILED, UNCONFIRMED)

    /** Still waiting for the server or the phone. */
    val PENDING = setOf(QUEUED, POSTING, ACCEPTED, SENDING)
}

enum class SendStatus {
    WAITING_CONNECTION, WAITING_PHONE, PHONE_SENDING, SENT, DELIVERED, FAILED;

    companion object {
        /** `Telephony.Sms.STATUS` values the phone reports. */
        private const val DELIVERED_STATUS = 0
        internal const val PENDING_STATUS = 32
        internal const val FAILED_STATUS = 64

        /**
         * One status from the two sources, ported from `sendEvidence.ts`: the synced [message] is what
         * the phone and carrier did and outranks the command. A "pending" message means the phone has
         * it, so the status never falls back to waiting.
         *
         * @param row null once the synced message has replaced it.
         * @param message the row's [SendMatch.exact] message; a same-text guess must not decide a
         *   status or a retry.
         */
        fun of(row: MirrorOutbox?, message: MirrorMessage?): SendStatusView {
            val command = when (row?.state) {
                null -> null
                OutboxState.ACCEPTED -> WAITING_PHONE
                OutboxState.SENDING -> PHONE_SENDING
                OutboxState.SENT -> SENT
                OutboxState.FAILED, OutboxState.UNCONFIRMED -> FAILED
                else -> WAITING_CONNECTION
            }
            val status = when (message?.status) {
                null -> command ?: WAITING_CONNECTION
                FAILED_STATUS -> FAILED
                DELIVERED_STATUS -> DELIVERED
                PENDING_STATUS -> if (command == SENT) SENT else PHONE_SENDING
                else -> SENT
            }
            return SendStatusView(status, retryOf(row, message), row?.errorCode.takeIf { status == FAILED })
        }

        private fun retryOf(row: MirrorOutbox?, message: MirrorMessage?): CanRetry {
            if (row == null || (message != null && message.status != FAILED_STATUS)) return CanRetry.NO
            // The phone's own answer to the command: nothing was handed to the radio.
            if (row.state == OutboxState.FAILED && row.errorCode in NEVER_LEFT_RESULTS) return CanRetry.YES
            return when {
                message != null || (row.state == OutboxState.FAILED && row.errorCode == MESSAGE_FAILED) ->
                    CanRetry.AFTER_CONFIRMATION
                row.state == OutboxState.FAILED -> CanRetry.YES
                else -> CanRetry.NO
            }
        }

        /** [MirrorOutbox.errorCode] of a row whose synced message says the phone's send failed. */
        internal const val MESSAGE_FAILED = "MESSAGE_FAILED"

        /** Command results the phone gives when it never handed the message to the radio. */
        internal val NEVER_LEFT_RESULTS = setOf("SMS_SEND_FAILED", "SIM_NOT_AVAILABLE", "UNSUPPORTED_COMMAND_TYPE")
    }
}

/** Whether a failed send may be made again. */
enum class CanRetry {
    NO,
    /** The message surely never left the phone. */
    YES,
    /**
     * The phone reported a failure, which does not prove nothing was sent (a part of a long message,
     * the carrier, a resend after a call). Ask the user before sending again.
     */
    AFTER_CONFIRMATION,
}

data class SendStatusView(val status: SendStatus, val canRetry: CanRetry, val errorCode: String? = null)
