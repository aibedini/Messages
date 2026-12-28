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
        private const val PENDING_STATUS = 32
        internal const val FAILED_STATUS = 64

        /**
         * One status from the two sources, ported from `sendEvidence.ts`: the synced [message] is what
         * the phone and carrier did and outranks the command, except while it only says "pending" and
         * the command is further on.
         *
         * @param row null once the synced message has replaced it.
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
                PENDING_STATUS -> command?.takeIf { it != WAITING_CONNECTION } ?: WAITING_PHONE
                else -> SENT
            }
            val canRetry = row != null &&
                if (message != null) message.status == FAILED_STATUS else row.state == OutboxState.FAILED
            return SendStatusView(status, canRetry, row?.errorCode.takeIf { status == FAILED })
        }
    }
}

/** @property canRetry true only when the phone surely did not send, so a new send cannot be a second SMS. */
data class SendStatusView(val status: SendStatus, val canRetry: Boolean, val errorCode: String? = null)
