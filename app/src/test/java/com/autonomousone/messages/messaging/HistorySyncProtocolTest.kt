package com.autonomousone.messages.messaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests of the v0.50 complete-history uploader contract: URL derivation,
 * fail-closed readiness, privacy filters, batching caps, the signed wire payload
 * and the digest formula shared with the Go receiver (known vectors, so a change
 * on either side breaks a test instead of silently duplicating history).
 */
class HistorySyncProtocolTest {

    private fun message(
        sender: String = "+98 912 123 4567",
        direction: String = "inbound",
        body: String = "سلام",
        timestamp: Long = 1_700_000_000_123L,
        threadId: Long = 42L,
    ) = HistorySyncProtocol.WireMessage(sender, direction, body, timestamp, threadId)

    @Test
    fun historyUrlReplacesTheSmsWebhookSuffix() {
        assertEquals(
            "https://god.example.com/api/v1/webhooks/messages/history",
            HistorySyncProtocol.historyUrl("https://god.example.com/api/v1/webhooks/messages/sms"),
        )
        assertEquals(
            "https://god.example.com/god-app/history",
            HistorySyncProtocol.historyUrl("  https://god.example.com/god-app/sms  "),
        )
        assertNull(HistorySyncProtocol.historyUrl(""))
        assertNull(HistorySyncProtocol.historyUrl("http://god.example.com/api/v1/webhooks/messages/sms"))
        assertNull(HistorySyncProtocol.historyUrl("https://god.example.com/api/v1/webhooks/messages/received"))
        assertNull(HistorySyncProtocol.historyUrl("https://god.example.com/sms/extra"))
    }

    @Test
    fun readinessFailsClosedInAFixedOrder() {
        val url = "https://god.example.com/api/v1/webhooks/messages/sms"
        assertEquals(
            HistorySyncProtocol.Readiness.NO_CONSENT,
            HistorySyncProtocol.uploadReadiness(false, url, "secret"),
        )
        assertEquals(
            HistorySyncProtocol.Readiness.NO_WEBHOOK,
            HistorySyncProtocol.uploadReadiness(true, "", "secret"),
        )
        assertEquals(
            HistorySyncProtocol.Readiness.NO_WEBHOOK,
            HistorySyncProtocol.uploadReadiness(true, url, " "),
        )
        assertEquals(
            HistorySyncProtocol.Readiness.INVALID_URL,
            HistorySyncProtocol.uploadReadiness(true, "https://god.example.com/other", "secret"),
        )
        assertEquals(
            HistorySyncProtocol.Readiness.READY,
            HistorySyncProtocol.uploadReadiness(true, url, "secret"),
        )
    }

    @Test
    fun onlyReceivedAndSentSmsRowsGetADirection() {
        assertEquals("inbound", HistorySyncProtocol.directionForType(1))
        assertEquals("outbound", HistorySyncProtocol.directionForType(2))
        assertNull(HistorySyncProtocol.directionForType(3))
        assertNull(HistorySyncProtocol.directionForType(4))
        assertNull(HistorySyncProtocol.directionForType(5))
        assertNull(HistorySyncProtocol.directionForType(6))
    }

    @Test
    fun localOnlyAndHiddenMessagesNeverUpload() {
        assertEquals(
            HistorySyncProtocol.Skip.LOCAL_ONLY,
            HistorySyncProtocol.skipReason(
                sender = "+98 912 123 4567",
                body = "کد تایید شما: 483920",
                direction = "inbound",
                archived = false,
                hiddenFromWeb = false,
                localOnly = true,
            ),
        )
        assertEquals(
            HistorySyncProtocol.Skip.HIDDEN_FROM_WEB,
            HistorySyncProtocol.skipReason(
                sender = "+98 912 123 4567",
                body = "سلام",
                direction = "inbound",
                archived = false,
                hiddenFromWeb = true,
                localOnly = false,
            ),
        )
        assertEquals(
            HistorySyncProtocol.Skip.ARCHIVED,
            HistorySyncProtocol.skipReason(
                sender = "+98 912 123 4567",
                body = "سلام",
                direction = "inbound",
                archived = true,
                hiddenFromWeb = false,
                localOnly = false,
            ),
        )
        // The privacy verdict wins over the ordinary-conversation filters.
        assertEquals(
            HistorySyncProtocol.Skip.LOCAL_ONLY,
            HistorySyncProtocol.skipReason(
                sender = "+98 912 123 4567",
                body = "کد تایید شما: 483920",
                direction = "inbound",
                archived = true,
                hiddenFromWeb = true,
                localOnly = true,
            ),
        )
        assertNull(
            HistorySyncProtocol.skipReason(
                sender = "+98 912 123 4567",
                body = "سلام، قیمت اشتراک چنده؟",
                direction = "inbound",
                archived = false,
                hiddenFromWeb = false,
                localOnly = false,
            ),
        )
        // Outbound messages are ordinary conversation history and are uploaded.
        assertNull(
            HistorySyncProtocol.skipReason(
                sender = "+98 912 123 4567",
                body = "پرداخت شد",
                direction = "outbound",
                archived = false,
                hiddenFromWeb = false,
                localOnly = false,
            ),
        )
        assertEquals(
            HistorySyncProtocol.Skip.NOT_SMS,
            HistorySyncProtocol.skipReason("+98 912 123 4567", "سلام", null, false, false, false),
        )
        assertEquals(
            HistorySyncProtocol.Skip.EMPTY,
            HistorySyncProtocol.skipReason("+98 912 123 4567", "   ", "inbound", false, false, false),
        )
        assertEquals(
            HistorySyncProtocol.Skip.BLANK_SENDER,
            HistorySyncProtocol.skipReason("", "سلام", "inbound", false, false, false),
        )
    }

    @Test
    fun batchingRespectsTheMessageCountCap() {
        val messages = (1..250).map { message(threadId = it.toLong()) }
        val batches = HistorySyncProtocol.batch(messages)
        assertEquals(3, batches.size)
        assertEquals(listOf(100, 100, 50), batches.map { it.size })
        assertEquals(messages, batches.flatten())
    }

    @Test
    fun batchingRespectsTheByteCapEvenWithMaximalBodies() {
        val body = "م".repeat(8_000)
        val messages = (1..100).map { message(body = body, threadId = it.toLong()) }
        val batches = HistorySyncProtocol.batch(messages)
        assertTrue("expected more than one byte-capped batch", batches.size > 1)
        var flattened = 0
        for (batch in batches) {
            assertTrue("batch exceeds the message cap", batch.size <= HistorySyncProtocol.MAX_BATCH_MESSAGES)
            val bytes = batch.sumOf { HistorySyncProtocol.wireMessageBytes(it) }
            assertTrue("batch bytes exceed the cap", bytes <= HistorySyncProtocol.MAX_BATCH_BYTES)
            flattened += batch.size
        }
        assertEquals(messages.size, flattened)
        assertEquals(messages, batches.flatten())
    }

    @Test
    fun emptyInputProducesNoBatch() {
        assertTrue(HistorySyncProtocol.batch(emptyList()).isEmpty())
    }

    @Test
    fun rfc3339nanoMatchesGoTrailingZeroTrimming() {
        assertEquals("2023-11-14T22:13:20.123Z", HistorySyncProtocol.rfc3339NanoUtc(1_700_000_000_123L))
        assertEquals("2023-11-14T22:13:20Z", HistorySyncProtocol.rfc3339NanoUtc(1_700_000_000_000L))
        assertEquals("2023-11-14T22:13:20.12Z", HistorySyncProtocol.rfc3339NanoUtc(1_700_000_000_120L))
        assertEquals("2023-11-14T22:13:20.1Z", HistorySyncProtocol.rfc3339NanoUtc(1_700_000_000_100L))
        assertEquals("2023-11-14T22:13:20.105Z", HistorySyncProtocol.rfc3339NanoUtc(1_700_000_000_105L))
        assertEquals("1970-01-01T00:00:00Z", HistorySyncProtocol.rfc3339NanoUtc(0L))
    }

    @Test
    fun bodyHashAndFingerprintMatchTheServerFormula() {
        assertEquals(
            "252e79cca1c028d4ac7ec98ad1a514d8b4bf58dec78e4379f3ec6563b56bcc59",
            HistorySyncProtocol.storeBodyHashHex("inbound", 1_700_000_000_123L, "سلام"),
        )
        assertEquals(
            "14447680493aaec1c22e2a205639f12b1931a99e541baee5c007d5de7f25445a",
            HistorySyncProtocol.fingerprintHex("989121234567", "inbound", 1_700_000_000_123L, "سلام"),
        )
        assertTrue(
            HistorySyncProtocol.fingerprintHex("989121234567", "outbound", 1_700_000_000_123L, "سلام") !=
                HistorySyncProtocol.fingerprintHex("989121234567", "inbound", 1_700_000_000_123L, "سلام")
        )
    }

    @Test
    fun hmacSignatureMatchesTheLiveWebhookContractVector() {
        // Same v1 contract the live WebhookEngine uses: HMAC-SHA256 over
        // "<epochMs>.<rawBody>", hex encoded. Independent of JSONObject key order.
        val body = "{\"event\":\"sms_history\",\"messages\":[]}"
        assertEquals(
            "7bbc618c2569d5b1634aff99b7567e447847cdc3def940b6e04bddf654762f90",
            HistorySyncProtocol.hmacSha256Hex("test-secret", "1700000000123." + body),
        )
        val built = HistorySyncProtocol.buildPayload(emptyList())
        assertEquals("sms_history", org.json.JSONObject(built).getString("event"))
        assertEquals(0, org.json.JSONObject(built).getJSONArray("messages").length())
    }

    @Test
    fun payloadKeepsOnlyTheFrozenFields() {
        val payload = HistorySyncProtocol.buildPayload(
            listOf(message(sender = "+98 912 123 4567", direction = "outbound", body = "پرداخت شد", threadId = 7L))
        )
        val root = org.json.JSONObject(payload)
        assertEquals("sms_history", root.getString("event"))
        val array = root.getJSONArray("messages")
        assertEquals(1, array.length())
        val item = array.getJSONObject(0)
        assertEquals("+98 912 123 4567", item.getString("sender"))
        assertEquals("outbound", item.getString("direction"))
        assertEquals("پرداخت شد", item.getString("message"))
        assertEquals(1_700_000_000_123L, item.getLong("timestamp"))
        assertEquals(7L, item.getLong("threadId"))
        assertTrue(!item.has("externalId"))
    }

    @Test
    fun countsParsingIsTolerantAndTotalProgressIsClamped() {
        val counts = HistorySyncProtocol.parseCounts(
            "{\"received\":3,\"stored\":2,\"duplicates\":1,\"skipped_local_only\":0," +
                "\"hidden_ignored\":0,\"invalid\":0}"
        )
        assertEquals(HistorySyncProtocol.BatchCounts(received = 3, stored = 2, duplicates = 1), counts)
        assertNull(HistorySyncProtocol.parseCounts(""))
        assertNull(HistorySyncProtocol.parseCounts("not json"))
        assertEquals(50, HistorySyncProtocol.percentOrNull(5, 10))
        assertEquals(100, HistorySyncProtocol.percentOrNull(20, 10))
        assertEquals(0, HistorySyncProtocol.percentOrNull(0, 10))
        assertNull(HistorySyncProtocol.percentOrNull(5, 0))
    }
}