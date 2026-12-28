package com.autonomousone.messages.companion.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * The tablet's copy of the phone's messages. It is a separate database: nothing here reaches the
 * SMS provider or `MessagesDatabase`.
 */

@Entity(tableName = "mirror_conversations", indices = [Index("tombstone", "lastAt")])
data class MirrorConversation(
    /** The phone's opaque id; never derived from a number or thread id. */
    @PrimaryKey val conversationId: String,
    /** Contact name, else raw sender address; empty when neither is known yet. */
    val title: String = "",
    val address: String = "",
    /** Name the phone embedded in an event; the contact book is applied into [title]. */
    val contactName: String? = null,
    val androidThreadId: Long? = null,
    val preferredSimRef: String? = null,
    /** Empty when no readable message is known (locked or empty). */
    val preview: String = "",
    val lastAt: Long = 0,
    /** [MirrorMessage.createdOrder] of the message at [lastAt]; 0 when a summary set the time. */
    val headOrder: Long = 0,
    val unreadCount: Int = 0,
    val lastSequence: Long = 0,
    /** Sequence, enqueue order and sort key of the newest conversation event applied. */
    val metadataSequence: Long = 0,
    val sourceOrder: Long = 0,
    val metadataSortKey: Long = 0,
    /** `lastMessageAt` of that summary: its unread count covers every message up to this time. */
    val summaryLastAt: Long = 0,
    /** Order of the event [preferredSimRef] came from; a newer summary may not mention it. */
    val simSourceOrder: Long = 0,
    val simSequence: Long = 0,
    val readAtMs: Long = 0,
    val tombstone: Boolean = false,
)

@Entity(
    tableName = "mirror_messages",
    indices = [
        Index("conversationId", "dateMs"),
        Index("conversationId", "tombstone", "direction", "dateMs", "createdOrder"),
        Index("clientMessageId"),
        Index("locked", "messageId"),
    ],
)
data class MirrorMessage(
    @PrimaryKey val messageId: String,
    val conversationId: String,
    /** "in" or "out"; empty while nothing about the message has been readable. */
    val direction: String = "",
    val body: String = "",
    val dateMs: Long = 0,
    /** `Telephony.Sms.STATUS`: -1 none, 0 delivered, 32 pending, 64 failed. */
    val status: Int = -1,
    val address: String = "",
    val contactName: String? = null,
    val read: Boolean = false,
    val clientMessageId: String? = null,
    val originCommandId: String? = null,
    val simRef: String? = null,
    val revision: Long = 0,
    val sequence: Long = 0,
    val sourceOrder: Long = 0,
    /** Order of the event that first made the message readable; breaks ties between equal dates. */
    val createdOrder: Long = 0,
    val locked: Boolean = false,
    val tombstone: Boolean = false,
    /** The newest event still waiting for its key, as JSON; null otherwise. */
    val rawEvent: String? = null,
)

@Entity(tableName = "mirror_contacts")
data class MirrorContact(@PrimaryKey val normalizedPhone: String, val displayName: String)

@Entity(tableName = "mirror_keys", primaryKeys = ["kind", "keyId"])
data class MirrorKey(val kind: String, val keyId: String, val scope: String, val wrappedKey: String)

/** A send through the phone, written before any network call. */
@Entity(tableName = "mirror_outbox", indices = [Index("conversationId")])
data class MirrorOutbox(
    @PrimaryKey val clientMessageId: String,
    val conversationId: String,
    val recipient: String,
    val body: String,
    val simRef: String?,
    /** The phone checks [simRef] only for a command that names its thread. */
    @ColumnInfo(defaultValue = "0") val androidThreadId: Long,
    val idempotencyKey: String?,
    val payload: String?,
    val targetAgentId: String?,
    val commandId: String?,
    val state: String,
    val errorCode: String?,
    val createdAt: Long,
    val updatedAt: Long,
)

@Entity(tableName = "mirror_meta")
data class MirrorMeta(@PrimaryKey val key: String, val value: String)
