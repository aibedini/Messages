package com.autonomousone.messages.companion.pairing

import com.autonomousone.messages.companion.FakeHttpsServer
import com.autonomousone.messages.companion.Received
import com.autonomousone.messages.companion.Reply
import com.autonomousone.messages.companion.crypto.CryptoFixtures
import com.autonomousone.messages.companion.crypto.P256
import com.autonomousone.messages.security.MessageCrypto
import com.autonomousone.messages.security.PairingProtocol
import org.json.JSONArray
import org.json.JSONObject

/** The server's pairing routes plus the phone that approves, with one-line ways to misbehave. */
class FakeGmwebPairing : AutoCloseable {
    val root = CryptoFixtures.pair()
    val server = FakeHttpsServer(::handle)

    var primaryVerified = true
    var pendingPolls = 1
    var expired = false
    var pairingCode = "ABCDEFGH23"
    var tamperQr: (JSONObject) -> Unit = {}
    var tamperCertificate: (JSONObject) -> Unit = {}
    /** Applied before the phone signs, so the signature stays good. */
    var alterSignedCertificate: (JSONObject) -> Unit = {}
    var completeCapabilities = listOf("READ_MESSAGES", "SEND_MESSAGES")
    var onUnlink: () -> Unit = {}
    var tamperChallenge: (JSONObject) -> Unit = {}
    var completeReply: ((JSONObject) -> Reply)? = null
    var beforeComplete: () -> Unit = {}
    var certificate = ""
    private lateinit var session: JSONObject
    private lateinit var transcript: JSONObject

    private fun json(body: JSONObject) = Reply(body = body.toString())

    private fun handle(request: Received): Reply = when (request.path) {
        "/api/v1/pairing/session" -> session(JSONObject(request.body))
        "/api/v1/pairing/status" -> status()
        "/api/v1/pairing/challenge" -> challenge()
        "/api/v1/pairing/complete" -> complete(JSONObject(request.body))
        "/api/v1/linked-session" -> json(JSONObject().put("ok", true)).also { onUnlink() }
        else -> Reply(404)
    }

    private fun session(body: JSONObject): Reply {
        session = body
        transcript = JSONObject(body.toString())
            .put("version", 1).put("protocol", PairingProtocol.PROTOCOL).put("pairingSessionId", "session-1")
            .put("origin", server.origin).put("webOrigin", server.origin).put("apiOrigin", server.origin)
            .put("expiresAt", System.currentTimeMillis() + 120_000)
        transcript.put("transcriptHash", PairingProtocol.transcriptHash(transcript))
        val qr = JSONObject(transcript.toString()).also(tamperQr)
        return json(
            JSONObject().put("pairingSessionId", "session-1").put("pollSecret", "poll-secret")
                .put("expiresAt", transcript.getLong("expiresAt")).put("ttlSeconds", 120)
                .put("pairingCode", pairingCode).put("primaryVerified", primaryVerified).put("qr", qr),
        )
    }

    private fun status(): Reply {
        if (expired) return json(JSONObject().put("state", "EXPIRED"))
        if (pendingPolls-- > 0) return json(JSONObject().put("state", "PENDING"))
        val cert = JSONObject()
            .put("protocol", PairingProtocol.PROTOCOL).put("accountId", "account")
            .put("deviceId", session.getString("webDeviceId")).put("deviceType", "ANDROID_TABLET")
            .put("signingPublicKey", session.getString("webSigningPublicKey"))
            .put("encryptionPublicKey", session.getString("webEncryptionPublicKey"))
            .put("capabilities", JSONArray(listOf("READ_MESSAGES", "SEND_MESSAGES")))
            .put("historyGrant", "FULL_HISTORY").put("trustSequence", 5)
            .put("issuedAt", System.currentTimeMillis()).put("expiresAt", System.currentTimeMillis() + 60_000)
            .put("pairingTranscriptHash", transcript.getString("transcriptHash"))
            .put("pairingSessionId", "session-1").put("apiOrigin", server.origin).put("webOrigin", server.origin)
        alterSignedCertificate(cert)
        cert.put("rootSignature", CryptoFixtures.sign(root, PairingProtocol.certificate(cert).toByteArray()))
        tamperCertificate(cert)
        certificate = cert.toString()
        return json(
            JSONObject().put("state", "APPROVED").put("certificate", certificate)
                .put("deviceId", session.getString("webDeviceId"))
                .put("transcriptHash", transcript.getString("transcriptHash"))
                .put("trustRootPublicKey", CryptoFixtures.spkiB64(root)).put("approvedAt", 1),
        )
    }

    private fun challengeBody() = JSONObject()
        .put("challenge", "ab".repeat(32)).put("issuedAt", 1_700_000_000_000L)
        .put("deviceId", session.getString("webDeviceId")).put("certificate", certificate)
        .put("pairingSessionId", "session-1").put("webOrigin", server.origin).put("apiOrigin", server.origin)

    private fun challenge() = json(challengeBody().also(tamperChallenge))

    private fun complete(body: JSONObject): Reply {
        beforeComplete()
        completeReply?.let { return it(body) }
        val signed = PairingProtocol.challenge(challengeBody()).toByteArray()
        val key = P256.fromPoint(MessageCrypto.unb64(session.getString("webSigningPublicKey")))
        if (!P256.verify(key, signed, MessageCrypto.unb64(body.getString("signature")))) {
            return Reply(401, """{"error":"signature_mismatch"}""")
        }
        return json(
            JSONObject().put("ok", true).put("deviceId", body.getString("deviceId"))
                .put("deviceType", "ANDROID_TABLET")
                .put("capabilities", JSONArray(completeCapabilities))
                .put("token", "device-token"),
        )
    }

    override fun close() = server.close()
}
