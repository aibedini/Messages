package com.autonomousone.messages.companion.net

import com.autonomousone.messages.companion.FakeHttpsServer
import com.autonomousone.messages.companion.Reply
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CompanionApiTest {
    private var reply = Reply()
    private val server = FakeHttpsServer { reply }
    private val api = CompanionApi(server.origin, { "device-token" }, server.client)

    @After fun close() = server.close()

    @Test
    fun onlyTheServersOwnAnswerRevokes() = runBlocking {
        reply = Reply(401, """{"error":"invalid_device_token"}""")
        assertEquals(ApiResult.Revoked, api.sync(0))
        assertEquals(ApiResult.Revoked, api.phoneStatus())

        val notRevoked = listOf(
            Reply(401, """{"error":"linked_session_required"}""") to 401,
            Reply(401, """{"message":"invalid_device_token"}""") to 401,
            Reply(401, "<html>Sign in to Wi-Fi</html>", mapOf("Content-Type" to "text/html")) to 401,
            Reply(401, "") to 401,
            Reply(403, """{"error":"invalid_device_token"}""") to 403,
            Reply(403, """{"error":"capability_denied"}""") to 403,
            Reply(500, """{"error":"invalid_device_token"}""") to 500,
            Reply(503, "") to 503,
        )
        for ((answer, status) in notRevoked) {
            reply = answer
            val result = api.sync(0)
            assertTrue("$status ${answer.body}: $result", result is ApiResult.Http && result.status == status)
        }
    }

    @Test
    fun aPageThatIsNotJsonIsNotASuccess() = runBlocking {
        reply = Reply(200, "<html>portal</html>", mapOf("Content-Type" to "text/html"))
        assertEquals(ApiResult.Http(200, null, null), api.sync(0))
    }

    @Test
    fun errorsCarryTheCodeAndTheRetryDelay() = runBlocking {
        reply = Reply(429, """{"error":"send_rate_limit"}""", mapOf("Retry-After" to "7"))
        assertEquals(ApiResult.Http(429, "send_rate_limit", 7_000), api.createCommand(JSONObject()))
        reply = Reply(429, """{"error":"send_rate_limit","retryAfterSeconds":3}""")
        assertEquals(ApiResult.Http(429, "send_rate_limit", 3_000), api.createCommand(JSONObject()))
    }

    @Test
    fun snapshotRequiredIsItsOwnAnswer() = runBlocking {
        reply = Reply(409, """{"error":"snapshot_required"}""")
        assertEquals(ApiResult.SnapshotRequired, api.sync(5))
        assertEquals(ApiResult.SnapshotRequired, api.ack(5, "generation-000000", 1))
        reply = Reply(409, """{"error":"snapshot_expired"}""")
        assertEquals(ApiResult.SnapshotRequired, api.snapshotNext("t", "c"))
        reply = Reply(403, """{"error":"snapshot_forbidden"}""")
        assertEquals(ApiResult.SnapshotRequired, api.snapshotNext("t", "c"))
        reply = Reply(409, """{"error":"idempotency_owner_mismatch"}""")
        assertEquals(ApiResult.Http(409, "idempotency_owner_mismatch", null), api.createCommand(JSONObject()))
    }

    @Test
    fun aRedirectIsNotFollowedSoTheTokenStaysHome() = runBlocking {
        val elsewhere = FakeHttpsServer { Reply() }
        elsewhere.use {
            reply = Reply(302, "", mapOf("Location" to "${elsewhere.origin}/api/v1/sync"))
            assertEquals(ApiResult.Http(302, null, null), api.sync(0))
            assertEquals(0, elsewhere.requests.size)
        }
    }

    @Test
    fun onlyHttpsIsAccepted() {
        assertThrows(IllegalArgumentException::class.java) { CompanionApi("http://gmweb.example", { "t" }) }
        assertThrows(IllegalArgumentException::class.java) { CompanionApi("gmweb.example", { "t" }) }
    }

    @Test
    fun routesMatchTheServer() = runBlocking {
        reply = Reply(202)
        api.sync(3, 100)
        api.snapshotStart(100)
        api.snapshotNext("tok en", "cur", 100)
        api.keyring()
        api.keyGrants(9)
        api.contactsEvents(12)
        api.ack(4, "generation-000000", 2)
        api.telemetry()
        api.phoneStatus()
        api.commandKey()
        api.createCommand(JSONObject().put("type", "SEND_SMS"))
        api.command("a/b")
        api.unlink()
        assertEquals(
            listOf(
                "GET /api/v1/sync?after=3&limit=100",
                "POST /api/v1/web/snapshot-v2",
                "GET /api/v1/web/snapshot-v2?token=tok%20en&cursor=cur&limit=100",
                "GET /api/v1/linked-device/keyring?limit=1000",
                "GET /api/v1/linked-device/key-grants?after=9&limit=1000",
                "GET /api/v1/linked-device/contacts/events?limit=50&beforeSequence=12",
                "POST /api/v1/web/sync/ack",
                "GET /api/v1/linked-device/telemetry",
                "GET /api/v1/linked-device/status",
                "GET /api/v1/linked-device/command-key",
                "POST /api/v1/commands",
                "GET /api/v1/commands/a%2Fb",
                "DELETE /api/v1/linked-session",
            ),
            server.requests.map { "${it.method} ${it.target}" },
        )
        assertTrue(server.requests.all { it.headers["authorization"] == "Device device-token" })
    }

    private val eventStream = mapOf("Content-Type" to "text/event-stream; charset=utf-8")

    @Test
    fun sseDeliversFramesAndEndsOnRevocation() = runBlocking {
        reply = Reply(headers = eventStream, stream = { out ->
            out.write("retry: 3000\n\n: connected\n\ndata: {\"type\":\"heartbeat\"}\n\n".toByteArray())
            out.write("data: {\"type\":\"sync.available\"}\n\ndata: {\"type\":\"device.revoked\"}\n\n".toByteArray())
            out.flush()
        })
        val frames = withTimeout(10_000) { api.openSse().toList() }
        assertEquals(
            listOf("stream.open", "heartbeat", "sync.available"),
            frames.dropLast(1).map { (it as ApiResult.Ok).value.getString("type") },
        )
        assertEquals(ApiResult.Revoked, frames.last())
    }

    @Test
    fun sseSaysTheStreamIsOpenBeforeTheFirstFrame() = runBlocking {
        val release = CountDownLatch(1)
        reply = Reply(headers = eventStream, stream = { out ->
            out.write(": connected\n\n".toByteArray())
            out.flush()
            release.await(20, TimeUnit.SECONDS)
        })
        val first = withTimeout(10_000) { api.openSse().first() }
        release.countDown()
        assertEquals("stream.open", (first as ApiResult.Ok).value.getString("type"))
    }

    @Test
    fun sseReassemblesSplitFramesAndSkipsComments() = runBlocking {
        reply = Reply(
            headers = mapOf("Content-Type" to "text/event-stream"),
            stream = { out ->
                for (piece in listOf(": keep-alive\n\nda", "ta: {\"type\":\"sync.", "available\"}", "\n\n: x\n",
                    "data: {\"type\":\"device.revoked\"}\n\n")) {
                    out.write(piece.toByteArray())
                    out.flush()
                    Thread.sleep(20)
                }
            },
        )
        val frames = withTimeout(10_000) { api.openSse().toList() }
        assertEquals("sync.available", (frames[1] as ApiResult.Ok).value.getString("type"))
        assertEquals(ApiResult.Revoked, frames.last())
        assertEquals(3, frames.size)
    }

    @Test
    fun cancellingTheSseCollectorClosesTheConnection() = runBlocking {
        val closed = CountDownLatch(1)
        reply = Reply(headers = eventStream, stream = { out ->
            runCatching {
                while (true) {
                    out.write("data: {\"type\":\"heartbeat\"}\n\n".toByteArray())
                    out.flush()
                    Thread.sleep(20)
                }
            }
            closed.countDown()
        })
        withTimeout(10_000) { api.openSse().first() }
        assertTrue(closed.await(10, TimeUnit.SECONDS))
    }

    @Test
    fun sseRefusalIsReported() = runBlocking {
        reply = Reply(401, """{"error":"invalid_device_token"}""")
        assertEquals(listOf(ApiResult.Revoked), api.openSse().toList())
        reply = Reply(200, "<html/>", mapOf("Content-Type" to "text/html"))
        assertEquals(listOf(ApiResult.Http(200, null, null)), api.openSse().toList())
    }

    @Test
    fun printingAResultNeverShowsItsBody() = runBlocking {
        reply = Reply(body = """{"token":"secret-token"}""")
        val result = api.complete(JSONObject())
        assertEquals("secret-token", (result as ApiResult.Ok).value.getString("token"))
        assertEquals("Ok", result.toString())
    }

    @Test
    fun theTokenIsReadOffTheCallersThread() {
        val main = Executors.newSingleThreadExecutor { Thread(it, "caller-thread") }.asCoroutineDispatcher()
        main.use {
            val readOn = mutableListOf<String>()
            val api = CompanionApi(server.origin, { readOn += Thread.currentThread().name; "t" }, server.client)
            runBlocking(main) { api.sync(0) }
            assertTrue(readOn.toString(), readOn.isNotEmpty() && readOn.none { "caller-thread" in it })
        }
    }
}
