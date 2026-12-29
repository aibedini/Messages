package com.autonomousone.messages.gateway

import com.autonomousone.messages.data.GatewayEventOutboxEntity
import com.autonomousone.messages.security.EventCryptoPolicy
import com.autonomousone.messages.security.MessageCrypto
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.DriverManager

class ContactsSyncPublisherTest {
    @Test fun `snapshot chunks contain at most one hundred contacts`() {
        val chunks = ContactsSyncPublisher.chunks((1..205).toList())
        assertEquals(listOf(100, 100, 5), chunks.map { it.size })
    }

    @Test fun `contact events wait behind messages`() {
        val row = ContactsSyncPublisher.row("e1", ContactsSyncPublisher.SNAPSHOT, JSONObject())
        assertTrue(GatewayEventOutboxEntity.isBackground(row.priority))
        assertEquals(GatewayEventOutboxEntity.SOURCE_RECONCILIATION, row.source)
    }

    /** The history producer refills BACKFILL, so anything ranked after it could wait for hours. */
    @Test fun `contacts keep their place among the history rows`() {
        val contacts = ContactsSyncPublisher.row("e1", ContactsSyncPublisher.SNAPSHOT, JSONObject()).priority
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { it.execute("CREATE TABLE o (id INTEGER PRIMARY KEY, priority TEXT)") }
            db.prepareStatement("INSERT INTO o (id, priority) VALUES (?, ?)").use { insert ->
                listOf(GatewayEventOutboxEntity.PRIORITY_BACKFILL, contacts, GatewayEventOutboxEntity.PRIORITY_BACKFILL)
                    .forEachIndexed { index, priority ->
                        insert.setInt(1, index + 1)
                        insert.setString(2, priority)
                        insert.executeUpdate()
                    }
            }
            val order = db.createStatement().use { statement ->
                val rows = statement.executeQuery(
                    "SELECT id FROM o ORDER BY " + GatewayEventOutboxEntity.BACKGROUND_ORDER_SQL + ", id",
                )
                buildList { while (rows.next()) add(rows.getInt(1)) }
            }
            assertEquals(listOf(1, 2, 3), order)
        }
    }

    @Test fun `a chunk ends where the next item would pass the byte limit`() {
        val chunks = ContactsSyncPublisher.chunks(listOf(4, 6, 1, 20, 3), maxBytes = 10) { it }
        assertEquals(listOf(listOf(4, 6), listOf(1), listOf(20), listOf(3)), chunks)
    }

    /** 3 KiB of thumbnail, encoded; "/" is what Android's JSON writer lengthens. */
    private fun contact(n: Int, thumbnail: Int = 4096, name: String = "Name $n") = JSONObject()
        .put("normalizedPhone", "+98912${1_000_000 + n}")
        .put("displayName", name)
        .put("starred", false)
        .put("photoThumbBase64", "A".repeat(thumbnail))
        .put("lastUpdateMs", 1_700_000_000_000)

    /** The outbox row the publisher would make, sealed as it is on the phone. */
    private fun upload(payload: JSONObject, index: Int) {
        val id = "00000000-0000-0000-0000-%012d".format(index)
        val type = ContactsSyncPublisher.SNAPSHOT
        val envelope = MessageCrypto.encryptMessageV2(
            MessageCrypto.randomKey(), id, ContactsSyncPublisher.CONTACTS_CAPABILITY, id, type,
            ContactsSyncPublisher.CONTACTS_AGGREGATE, payload.toString().toByteArray(),
        )
        EventCryptoPolicy.validateForUpload(
            GatewayEventOutboxEntity(
                eventUuid = id, eventType = type, aggregateId = ContactsSyncPublisher.CONTACTS_AGGREGATE,
                ciphertext = envelope, encoding = "envelope.v2", schemaVersion = 1, cryptoVersion = 2,
                createdAt = 0,
            ),
        )
        // Android also writes "/" in base64 as "\/"; the JVM's JSON library does not.
        val escaped = envelope.size + envelope.count { it == '/'.code.toByte() }
        assertTrue("$escaped", escaped <= 64 * 1024)
    }

    @Test fun `a phone book with photos fits the upload limit chunk by chunk`() {
        val contacts = (1..250).map { contact(it) }
        val payloads = ContactsSyncPublisher.payloads(ContactsSyncPublisher.SNAPSHOT, "s", contacts, emptyList())
        payloads.forEachIndexed { index, payload ->
            assertEquals(index, payload.getInt("chunkIndex"))
            assertEquals(payloads.size, payload.getInt("chunkCount"))
            assertTrue(payload.toString().toByteArray().size <= ContactsSyncPublisher.MAX_PAYLOAD_BYTES)
            upload(payload, index)
        }
        val sent = payloads.flatMap { p -> (0 until p.getJSONArray("contacts").length()).map { p.getJSONArray("contacts").getJSONObject(it).getString("normalizedPhone") } }
        assertEquals(contacts.map { it.getString("normalizedPhone") }, sent)
        // Chunks are filled, not one contact each.
        assertTrue(payloads.size < 30)
    }

    @Test fun `the largest chunk the limit allows still uploads`() {
        val empty = contact(1, thumbnail = 0).toString().toByteArray().size
        val largest = ContactsSyncPublisher.MAX_PAYLOAD_BYTES - 256 - 1 - empty
        val payloads = ContactsSyncPublisher.payloads(
            ContactsSyncPublisher.SNAPSHOT, "00000000-0000-0000-0000-000000000000",
            listOf(contact(1, largest), contact(2, largest + 1)), emptyList(),
        )
        assertEquals(2, payloads.size)
        val first = payloads[0].getJSONArray("contacts").getJSONObject(0)
        assertEquals("exactly at the limit keeps its picture", largest, first.getString("photoThumbBase64").length)
        val second = payloads[1].getJSONArray("contacts").getJSONObject(0)
        assertTrue("one byte over loses it", second.isNull("photoThumbBase64"))
        payloads.forEachIndexed { index, payload -> upload(payload, index) }
    }

    @Test fun `a contact too large even without a picture is left out`() {
        val payloads = ContactsSyncPublisher.payloads(
            ContactsSyncPublisher.SNAPSHOT, "s",
            listOf(contact(1, name = "x".repeat(ContactsSyncPublisher.MAX_PAYLOAD_BYTES)), contact(2)), emptyList(),
        )
        assertEquals(1, payloads.size)
        assertEquals("Name 2", payloads[0].getJSONArray("contacts").getJSONObject(0).getString("displayName"))
    }

    @Test fun `many deletions are spread over chunks and none is lost`() {
        val deleted = (1..5_000).map { "+98912${1_000_000 + it}" }
        val payloads = ContactsSyncPublisher.payloads(ContactsSyncPublisher.CHANGED, "s", listOf(contact(1)), deleted)
        payloads.forEachIndexed { index, payload -> upload(payload, index) }
        assertEquals(deleted, payloads.flatMap { p -> (0 until p.getJSONArray("deleted").length()).map { p.getJSONArray("deleted").getString(it) } })
        assertEquals(1, payloads.sumOf { it.getJSONArray("contacts").length() })
    }

    @Test fun `an empty phone book is one empty chunk`() {
        val payloads = ContactsSyncPublisher.payloads(ContactsSyncPublisher.SNAPSHOT, "s", emptyList(), emptyList())
        assertEquals(1, payloads.single().getInt("chunkCount"))
    }
}
