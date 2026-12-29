package com.autonomousone.messages.companion.data

import com.autonomousone.messages.companion.crypto.SyncEvent
import org.json.JSONObject

/** Events and payloads shaped as GatewayEventFactory builds them on the phone. */
internal object MirrorFixtures {
    private var next = 0L

    fun event(
        type: String,
        order: Long = ++next,
        conversationId: String? = "c1",
        messageId: String? = null,
        sequence: Long = order,
        revision: Long = 1,
        createdAt: Long = 1_000,
    ) = SyncEvent(
        sequence = sequence, eventId = "e$sequence-$type", type = type, aggregateId = conversationId,
        messageId = messageId, ciphertext = "x", encoding = "envelope.v3", schemaVersion = 1,
        cryptoVersion = 3, createdAt = createdAt, revision = revision, sortKey = createdAt, sourceOrder = order,
    )

    fun message(
        id: String,
        body: String = "hi",
        dateMs: Long = 1_000,
        direction: String = "in",
        address: String = "+989121234567",
        read: Boolean = false,
        status: Int = -1,
        contactName: String? = null,
    ): JSONObject = JSONObject().put("messageId", id).put("direction", direction).put("body", body)
        .put("dateMs", dateMs).put("status", status).put("address", address).put("read", read)
        .also { if (contactName != null) it.put("contactName", contactName) }

    fun conversation(
        address: String = "+989121234567",
        displayName: String = address,
        source: String = "ADDRESS",
        preview: String = "hi",
        lastAt: Long = 1_000,
        unread: Int = 0,
    ): JSONObject = JSONObject().put("conversationId", "c1").put("displayName", displayName)
        .put("displayNameSource", source).put("address", address).put("lastMessagePreview", preview)
        .put("lastMessageAt", lastAt).put("unreadCount", unread)
}
