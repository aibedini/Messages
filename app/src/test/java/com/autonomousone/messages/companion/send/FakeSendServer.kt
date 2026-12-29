package com.autonomousone.messages.companion.send

import com.autonomousone.messages.companion.crypto.CryptoFixtures
import com.autonomousone.messages.companion.net.ApiResult
import com.autonomousone.messages.gateway.CommandCrypto
import com.autonomousone.messages.security.MessageCrypto
import org.json.JSONObject
import java.io.IOException
import java.security.KeyPair

/** The command routes as `commandEngine.js` behaves: one command per idempotency key. */
internal class FakeSendServer : SendApi {
    var phoneKey: KeyPair = CryptoFixtures.pair()
    var phoneId = "phone-1"

    class Command(val id: String, val body: JSONObject, val createdAt: Long) {
        var state = "QUEUED"
        var result: String? = null
        var claimGeneration = 0
    }

    val commands = LinkedHashMap<String, Command>()
    /** Every POST that was sent, whether or not the server got it. */
    val posts = mutableListOf<JSONObject>()
    var keyFetches = 0

    /** Non-null fails the POST before the server sees it. */
    var beforePost: suspend (JSONObject) -> ApiResult<JSONObject>? = { null }
    /** The server commits the command and the reply is lost. */
    var loseReply = false
    var keyAnswer: ApiResult<JSONObject>? = null
    var statusAnswer: ApiResult<JSONObject>? = null
    var statusFetches = 0
    /** The server's clock, which need not be the tablet's. */
    var now: () -> Long = { 0 }

    override suspend fun commandKey(): ApiResult<JSONObject> {
        keyFetches++
        return keyAnswer ?: ApiResult.Ok(
            JSONObject().put("deviceId", phoneId)
                .put("encryptionPublicKey", CryptoFixtures.spkiB64(phoneKey))
                .put("encryptionPublicKeyFormat", "spki-p256"),
        )
    }

    override suspend fun createCommand(body: JSONObject): ApiResult<JSONObject> {
        posts += JSONObject(body.toString())
        beforePost(body)?.let { return it }
        val key = body.getString("idempotencyKey")
        val existing = commands[key]
        if (existing != null && listOf("type", "payload", "targetAgentId").any {
                existing.body.getString(it) != body.getString(it)
            }
        ) {
            return ApiResult.Http(409, "idempotency_key_reused", null)
        }
        val command = existing ?: Command("cmd-${commands.size + 1}", JSONObject(body.toString()), now())
            .also { commands[key] = it }
        if (loseReply) return ApiResult.Network(IOException("reply lost"))
        return ApiResult.Ok(
            JSONObject().put("commandId", command.id).put("state", command.state).put("created", existing == null),
        )
    }

    override suspend fun command(id: String): ApiResult<JSONObject> {
        statusFetches++
        statusAnswer?.let { return it }
        val command = commands.values.firstOrNull { it.id == id }
            ?: return ApiResult.Http(404, "command_not_found", null)
        return ApiResult.Ok(
            JSONObject().put("id", id).put("state", command.state)
                .put("result", command.result ?: JSONObject.NULL).put("claimGeneration", command.claimGeneration)
                .put("createdAt", command.createdAt).put("expiresAt", command.body.opt("expiresAt")),
        )
    }

    /** What `SecureCommandPoller` reads out of [command], with its own decryption. */
    fun opened(command: Command): JSONObject {
        val body = command.body
        val plain = CommandCrypto.decryptWith(
            { phoneKey.private }, MessageCrypto.unb64(body.getString("payload")),
            body.getString("type"), body.getString("idempotencyKey"),
        )
        return JSONObject(String(plain))
    }
}
