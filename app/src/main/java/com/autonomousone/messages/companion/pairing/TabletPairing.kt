package com.autonomousone.messages.companion.pairing

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.NonCancellable
import android.content.Context
import com.autonomousone.messages.companion.CompanionGate
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.LinkBlocker
import com.autonomousone.messages.companion.LinkRecord
import com.autonomousone.messages.companion.crypto.AndroidCompanionKeys
import com.autonomousone.messages.companion.crypto.CertificateVerifier
import com.autonomousone.messages.companion.crypto.CompanionKeys
import com.autonomousone.messages.companion.crypto.P256
import com.autonomousone.messages.companion.crypto.PinnedPrimary
import com.autonomousone.messages.companion.data.PhoneMirrorDatabase
import com.autonomousone.messages.companion.net.ApiResult
import com.autonomousone.messages.companion.net.CompanionApi
import com.autonomousone.messages.gateway.GmwebServerProfile
import com.autonomousone.messages.security.MessageCrypto
import com.autonomousone.messages.security.PairingCapabilityContract
import com.autonomousone.messages.security.PairingProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec

sealed interface PairingStage {
    data object Preparing : PairingStage

    /** [expiresAt] is on this device's clock. */
    data class ShowCode(val qrText: String, val code: String, val expiresAt: Long) : PairingStage

    data object Verifying : PairingStage
    data object Linked : PairingStage
    data class Failed(val reason: PairingFailure) : PairingStage
}

enum class PairingFailure {
    ALREADY_LINKED,
    PRIMARY_ENROLLED,
    GATEWAY_ON,
    BAD_ADDRESS,
    /** The server has no primary phone to approve with. */
    PHONE_NOT_SET_UP,
    EXPIRED,
    NETWORK,
    SERVER,
    /** The server's answers do not match what this tablet sent or chose. */
    TAMPERED,
    CERTIFICATE,
    STORAGE,
}

/** The tablet's side of pairing (port of pairing.ts). Fails closed; stores nothing until the end. */
class TabletPairing(
    private val keys: CompanionKeys,
    private val state: CompanionState,
    private val blocker: () -> LinkBlocker?,
    private val wipeMirror: suspend () -> Unit,
    private val api: (origin: String, token: () -> String?) -> CompanionApi =
        { origin, token -> CompanionApi(origin, token) },
    private val pollMs: Long = 2_000,
    private val now: () -> Long = System::currentTimeMillis,
    private val finishMs: Long = 30_000,
) {
    private class Failure(val reason: PairingFailure) : Exception()

    /** Ends with [PairingStage.Linked] or [PairingStage.Failed]; cancel the collection to give up. */
    fun start(serverUrl: String): Flow<PairingStage> = channelFlow {
        val end = try {
            send(PairingStage.Preparing)
            // One pairing at a time: a second one would wipe the keys the first is signing with.
            running.withLock { pair(serverUrl) { send(it) } }
            PairingStage.Linked
        } catch (e: CancellationException) {
            throw e
        } catch (e: Failure) {
            PairingStage.Failed(e.reason)
        } catch (e: JSONException) {
            PairingStage.Failed(PairingFailure.SERVER)
        } catch (e: Exception) {
            PairingStage.Failed(PairingFailure.STORAGE)
        }
        send(end)
    }.flowOn(Dispatchers.IO)

    private suspend fun pair(serverUrl: String, emit: suspend (PairingStage) -> Unit) {
        if (state.isCompanion) fail(PairingFailure.ALREADY_LINKED)
        checkBlocker()
        val origin = GmwebServerProfile.profileOf(serverUrl)?.origin ?: fail(PairingFailure.BAD_ADDRESS)

        // Refused here, before anything is touched, if the address cannot be requested at all.
        val anonymous = runCatching { api(origin) { null } }.getOrNull() ?: fail(PairingFailure.BAD_ADDRESS)

        // A new link starts from nothing: no key or row of an earlier or interrupted one survives.
        keys.wipe()
        wipeMirror()
        keys.createIdentity()

        val request = JSONObject()
            .put("webDeviceId", keys.deviceId)
            .put("webSigningPublicKey", keys.signingPublicB64)
            .put("webEncryptionPublicKey", keys.encryptionPublicB64)
            .put("ephemeralPublicKey", ephemeralPublicKey())
            .put("nonce", ByteArray(12).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) })
            .put("deviceType", DEVICE_TYPE)
        val created = ok(anonymous.session(request))
        val qr = created.getJSONObject("qr")
        val transcriptHash = verifyTranscript(qr, request, origin, created.getString("pairingSessionId"))
        if (!created.optBoolean("primaryVerified")) fail(PairingFailure.PHONE_NOT_SET_UP)

        val sessionId = created.getString("pairingSessionId")
        val pollSecret = created.getString("pollSecret")
        val code = created.getString("pairingCode")
        // The phone reads only this shape, and the QR cannot hold just anything.
        if (!CODE_SHAPE.matches(code)) fail(PairingFailure.SERVER)
        // Counted from here, so a tablet with a wrong clock still shows a code for its full life.
        val deadline = now() + created.getLong("ttlSeconds") * 1000
        emit(PairingStage.ShowCode("GMWEB:PAIR:1:$code", code, deadline))

        val approval = awaitApproval(anonymous, sessionId, pollSecret, deadline)
        emit(PairingStage.Verifying)

        // The phone has approved: giving up now would leave a half made link on the server.
        withContext(NonCancellable) {
            withTimeoutOrNull(finishMs) { finish(anonymous, origin, qr, transcriptHash, sessionId, pollSecret, approval) }
        } ?: run {
            // The limit can fire just after the link was stored.
            if (!state.isLinked) fail(PairingFailure.NETWORK)
        }
    }

    /** Checks the approval, completes the session and stores the link. */
    private suspend fun finish(
        anonymous: CompanionApi,
        origin: String,
        qr: JSONObject,
        transcriptHash: String,
        sessionId: String,
        pollSecret: String,
        approval: JSONObject,
    ) {
        val certificateText = approval.getString("certificate")
        val certificate = runCatching { JSONObject(certificateText) }.getOrNull()
            ?: fail(PairingFailure.CERTIFICATE)
        val rootKey = approval.getString("trustRootPublicKey")
        if (approval.getString("deviceId") != keys.deviceId) fail(PairingFailure.CERTIFICATE)
        val rejected = CertificateVerifier.verify(
            certificate,
            CertificateVerifier.Expected(
                deviceId = keys.deviceId,
                pairingSessionId = sessionId,
                apiOrigin = qr.getString("apiOrigin"),
                webOrigin = qr.getString("webOrigin"),
                origin = origin,
                transcriptHash = transcriptHash,
                signingPublicKeyB64 = keys.signingPublicB64,
                encryptionPublicKeyB64 = keys.encryptionPublicB64,
                trustRootPublicKeyB64 = rootKey,
            ),
            now(),
        )
        if (rejected != null) fail(PairingFailure.CERTIFICATE)

        val completed = complete(anonymous, sessionId, pollSecret, certificateText, certificate, origin)
        val token = (completed.opt("token") as? String)?.takeIf { t -> t.isNotEmpty() && t.all { it in '!'..'~' } }
            ?: fail(PairingFailure.SERVER)
        // From here the server holds a session: any failure must end it.
        try {
            if (completed.getString("deviceId") != keys.deviceId || completed.getString("deviceType") != DEVICE_TYPE) {
                fail(PairingFailure.SERVER)
            }
            val capabilities = strings(completed.getJSONArray("capabilities")) intersect
                strings(certificate.getJSONArray("capabilities"))
            if (READ_MESSAGES !in capabilities) fail(PairingFailure.SERVER)
            val record = LinkRecord(
                serverOrigin = origin,
                token = token,
                certificate = certificateText,
                capabilities = capabilities,
                pinned = PinnedPrimary(
                    deviceId = keys.deviceId,
                    rootSpkiB64 = rootKey,
                    webOrigin = certificate.getString("webOrigin"),
                    trustSequence = certificate.getLong("trustSequence"),
                    transcriptHash = transcriptHash,
                    encryptionPublicKeyB64 = keys.encryptionPublicB64,
                ),
            )
            CompanionGate.exclusiveRole {
                if (state.isCompanion) fail(PairingFailure.ALREADY_LINKED)
                checkBlocker()
                state.link(record)
            }
        } catch (e: Exception) {
            // Also when the collector gave up: the server must not keep a session nobody holds.
            withContext(NonCancellable) {
                runCatching { withTimeoutOrNull(CLEANUP_TIMEOUT_MS) { api(origin) { token }.unlink() } }
            }
            throw e
        }
    }

    /**
     * The server must echo exactly what was sent, for the origin the user chose, and hash it the
     * same way; the phone signs over that hash.
     */
    private fun verifyTranscript(qr: JSONObject, sent: JSONObject, origin: String, sessionId: String): String {
        val echoed = listOf(
            "webDeviceId", "webSigningPublicKey", "webEncryptionPublicKey", "ephemeralPublicKey", "nonce",
            "deviceType",
        ).all { qr.opt(it) == sent.get(it) }
        if (!echoed || qr.opt("protocol") != PairingProtocol.PROTOCOL || qr.opt("webOrigin") != origin ||
            qr.opt("origin") != origin || qr.opt("pairingSessionId") != sessionId
        ) {
            fail(PairingFailure.TAMPERED)
        }
        val hash = runCatching { PairingProtocol.transcriptHash(qr) }.getOrNull()
        if (hash == null || qr.opt("transcriptHash") != hash) fail(PairingFailure.TAMPERED)
        return hash
    }

    private suspend fun awaitApproval(
        api: CompanionApi,
        sessionId: String,
        pollSecret: String,
        deadline: Long,
    ): JSONObject {
        while (true) {
            delay(pollMs)
            when (val result = api.status(sessionId, pollSecret)) {
                // A lost answer is safe to ask again: the server keeps the approval until completion.
                is ApiResult.Network -> if (now() >= deadline) fail(PairingFailure.NETWORK)
                else -> {
                    val status = ok(result)
                    when (status.optString("state")) {
                        "APPROVED" -> return status
                        "PENDING" -> if (now() >= deadline) fail(PairingFailure.EXPIRED)
                        else -> fail(PairingFailure.EXPIRED)
                    }
                }
            }
        }
    }

    /** Signs the server's one-use challenge, only if it names this pairing. */
    private suspend fun complete(
        api: CompanionApi,
        sessionId: String,
        pollSecret: String,
        certificateText: String,
        certificate: JSONObject,
        origin: String,
    ): JSONObject {
        val parked = ok(api.challenge(pollSecret))
        if (parked.opt("certificate") != certificateText || parked.opt("deviceId") != keys.deviceId ||
            parked.opt("pairingSessionId") != sessionId || parked.opt("webOrigin") != origin ||
            parked.opt("apiOrigin") != certificate.getString("apiOrigin")
        ) {
            fail(PairingFailure.TAMPERED)
        }
        val challenge = parked.getString("challenge")
        val canonical = PairingProtocol.challenge(
            JSONObject()
                .put("pairingSessionId", sessionId)
                .put("deviceId", keys.deviceId)
                .put("challenge", challenge)
                .put("apiOrigin", certificate.getString("apiOrigin"))
                .put("webOrigin", origin)
                .put("issuedAt", parked.getLong("issuedAt")),
        )
        return ok(
            api.complete(
                JSONObject()
                    .put("pairingSessionId", sessionId)
                    .put("pollSecret", pollSecret)
                    .put("deviceId", keys.deviceId)
                    .put("challenge", challenge)
                    .put("signature", MessageCrypto.b64(keys.sign(canonical.toByteArray(Charsets.UTF_8))))
                    .put("certificate", certificateText),
            ),
        )
    }

    private fun checkBlocker() {
        when (blocker()) {
            LinkBlocker.PRIMARY_ENROLLED -> fail(PairingFailure.PRIMARY_ENROLLED)
            LinkBlocker.GATEWAY_ON -> fail(PairingFailure.GATEWAY_ON)
            null -> Unit
        }
    }

    private fun ok(result: ApiResult<JSONObject>): JSONObject = when (result) {
        is ApiResult.Ok -> result.value
        is ApiResult.Network -> fail(PairingFailure.NETWORK)
        else -> fail(PairingFailure.SERVER)
    }

    private fun fail(reason: PairingFailure): Nothing = throw Failure(reason)

    private fun strings(array: JSONArray): Set<String> =
        (0 until array.length()).mapTo(mutableSetOf()) { array.getString(it) }

    /** Part of the transcript only; the private half is never used and is dropped here. */
    private fun ephemeralPublicKey(): String = MessageCrypto.b64(
        P256.point(
            KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
                .generateKeyPair().public,
        ),
    )

    companion object {
        private const val DEVICE_TYPE = PairingCapabilityContract.DEVICE_TYPE_ANDROID_TABLET
        private const val READ_MESSAGES = "READ_MESSAGES"
        private const val CLEANUP_TIMEOUT_MS = 10_000L
        private val CODE_SHAPE = Regex("[A-Z0-9]{10}")

        /** Process-wide: every instance shares the keys and the link. */
        private val running = Mutex()

        fun create(context: Context): TabletPairing {
            val app = context.applicationContext
            return TabletPairing(
                keys = AndroidCompanionKeys.get(app),
                state = CompanionState.get(app),
                blocker = { CompanionGate.linkBlocker(app) },
                wipeMirror = { PhoneMirrorDatabase.get(app).erase() },
            )
        }
    }
}
