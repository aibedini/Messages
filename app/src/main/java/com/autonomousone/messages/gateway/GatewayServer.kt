package com.autonomousone.messages.gateway

import android.content.Context
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.Telephony
import android.util.Log
import com.autonomousone.messages.eve.EveSmsQueue
import com.autonomousone.messages.eve.eveIsoTimestamp
import com.autonomousone.messages.mms.MmsSendResult
import com.autonomousone.messages.mms.MmsSender
import com.autonomousone.messages.repository.SmsRepository
import com.autonomousone.messages.sms.SmsSender
import com.autonomousone.messages.utils.PhoneToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Native Android ServerSocket-based HTTP REST API Server for SMS & MMS Gateway.
 * Does not depend on com.sun.net.httpserver which is absent in Android runtime.
 */
class GatewayServer(
    private val context: Context,
    private val port: Int,
    /** Read on every request, so a saved key applies to a server that is already running. */
    private val apiKeyProvider: () -> String,
    private val bindAllInterfaces: Boolean = false,
    private val onRequestLog: ((String) -> Unit)? = null
) {

    private val apiKey: String get() = apiKeyProvider()
    private var serverSocket: ServerSocket? = null
    // Dedicated single-thread acceptor so slow handlers can never starve accept().
    private val acceptExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "gateway-acceptor").apply { isDaemon = true }
    }
    // Handlers live in their own pool; slowloris-style connections are bounded
    // by the 10s socket timeout plus this fixed pool size.
    private val handlerExecutor = Executors.newFixedThreadPool(8) { r ->
        Thread(r, "gateway-handler").apply { isDaemon = true }
    }
    private var isListening = false

    private val smsSender = SmsSender(context)
    private val mmsSender = MmsSender(context)
    private val smsRepository = SmsRepository(context)

    companion object {
        private const val TAG = "GATEWAY_SERVER"

        // ── Brute-force protection state (per client IP) ──
        // value = [consecutiveFailures, windowStartMs, lockedUntilMs]
        private val authFailures = ConcurrentHashMap<String, LongArray>()
        private const val MAX_AUTH_FAILURES = 8
        private const val AUTH_WINDOW_MS = 600_000L      // 10-minute failure window
        private const val LOCKOUT_MS = 300_000L          // 5-minute lockout after 8 failures
        private const val FAILURE_PURGE_THRESHOLD = 64   // purge stale records above this size

        // ── Request limits (DoS hardening) ──
        private const val MAX_BODY_BYTES = 1_000_000     // 1 MB request body cap
        private const val MAX_HEADERS = 100              // header count cap
private const val MAX_HEADERS_BYTES = 32 * 1024  // header block cap
        private const val MAX_IMAGE_DOWNLOAD_BYTES = 10_000_000 // 10 MB remote image cap

        /** Loose SMSC validation: optional +, digits only. */
        private val SMSC_REGEX = Regex("^\\+?[0-9]{5,20}$")

        /**
         * The address the Local Phone API advertises AND binds to.
         *
         * v3.4.7: this used to return the FIRST non-loopback IPv4 address the OS happened to
         * enumerate. On a phone with a VPN active that was a TUN address in a non-private range
         * (`30.194.216.38` in the field report), so the UI advertised an address no LAN client
         * could reach — and because the server binds to this same value, it may have been
         * listening on the tunnel instead of Wi-Fi.
         *
         * The DECISION now lives in [LocalAddressSelector], which prefers a real private LAN
         * address on a non-tunnel interface; this function only enumerates for it.
         */
        fun getLocalIpAddress(): String {
            val enumeration = runCatching { enumerateInterfaces() }.getOrDefault(emptyList())
            return LocalAddressSelector.select(enumeration)?.address ?: "127.0.0.1"
        }

        /** The selected address with its provenance, for the UI to describe honestly. */
        fun getLocalAddress(): SelectedAddress? =
            runCatching { LocalAddressSelector.select(enumerateInterfaces()) }.getOrNull()

        private fun enumerateInterfaces(): List<InterfaceCandidate> =
            java.util.Collections.list(NetworkInterface.getNetworkInterfaces()).map { intf ->
                InterfaceCandidate(
                    name = intf.name.orEmpty(),
                    isUp = runCatching { intf.isUp }.getOrDefault(false),
                    isLoopback = runCatching { intf.isLoopback }.getOrDefault(false),
                    isPointToPoint = runCatching { intf.isPointToPoint }.getOrDefault(false),
                    isVirtual = runCatching { intf.isVirtual }.getOrDefault(false),
                    addresses = java.util.Collections.list(intf.inetAddresses)
                        .mapNotNull { it.hostAddress }
                )
            }
    }

    @Synchronized
    fun start() {
        if (isListening) return

        try {
            // Default: bind only to the detected LAN IPv4 address instead of all
            // interfaces (0.0.0.0), limiting exposure to the local network.
            val bindAddress = if (bindAllInterfaces) null else getLocalIpAddress()
            serverSocket = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(bindAddress, port))
            }
            isListening = true
            Log.d(TAG, "GatewayServer listening on ${bindAddress ?: "0.0.0.0"}:$port")
            onRequestLog?.invoke("✅ Server listening on http://${bindAddress ?: "0.0.0.0"}:$port")

            // EVE send queue: persists requests, sends highest-priority-first.
            // The validator is the mandatory FINAL pre-send gate for GMweb
            // metadata-aware tasks (requiresValidation=true). It is invoked from
            // EveSmsQueue.drainOne immediately before this native sender lambda.
            //
            // §49: the record's correlationId is GMweb's own key for the message it asked to send. It
            // used to stop here — the lambda only had `to` and `text` — so the message reached GMweb
            // with no way to tie it back to the request, and neither could its later status change.
            //
            // The record's subscriptionId is now handed over too. It used to be a hard-coded
            // `null`, which meant a SIM chosen in GMweb was silently discarded here and the message
            // left on the user's default line. `null` still means "no explicit choice"; a concrete id
            // reaches SmsSender, which refuses rather than falling back when that line is unavailable.
            EveSmsQueue.start(
                context,
                { record ->
                    smsSender.sendForResult(
                        record.to,
                        record.text,
                        subscriptionIdOverride = record.subscriptionId,
                        clientMessageId = record.correlationId,
                        gatewayRequestId = record.gatewayRequestId,
                        fromGateway = true
                    ) != null
                },
                GmwebTaskValidator.from(GatewayPreferences(context), NetworkMonitor.get(context))
            )

            acceptExecutor.execute {
                while (isListening && serverSocket?.isClosed == false) {
                    try {
                        val clientSocket = serverSocket?.accept() ?: break
                        handlerExecutor.execute { handleClient(clientSocket) }
                    } catch (e: Exception) {
                        if (!isListening) break
                        Log.e(TAG, "Error accepting client connection", e)
                    }
                }
            }
        } catch (e: Exception) {
            isListening = false
            Log.e(TAG, "Failed to start GatewayServer on port $port", e)
            onRequestLog?.invoke("❌ Start failed: ${e.message}")
        }
    }

    @Synchronized
    fun stop() {
        isListening = false
        EveSmsQueue.stop()
        try {
            serverSocket?.close()
            serverSocket = null
            acceptExecutor.shutdownNow()
            handlerExecutor.shutdownNow()
            Log.d(TAG, "GatewayServer stopped")
            onRequestLog?.invoke("🛑 Server stopped")
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping GatewayServer", e)
        }
    }

    fun isRunning(): Boolean = isListening && serverSocket != null && !serverSocket!!.isClosed

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 10000
            val rawInput = socket.getInputStream()
            val output = socket.getOutputStream()

            // 1+2. v2.6.10: BYTE-based parsing. The old BufferedReader treated
            // Content-Length as a CHAR count, but HTTP defines it in BYTES, so
            // any multi-byte UTF-8 body (Persian text / emoji) mis-parsed or
            // stalled until the socket timeout. Headers: raw bytes. Body: exact
            // bytes, decoded as UTF-8 only after full read.
            val headerBytes = readUntilHeaderEnd(rawInput, MAX_HEADERS_BYTES)
            if (headerBytes == null) {
                sendResponse(output, 400, JSONObject().put("error", "Malformed request headers"))
                socket.close()
                return
            }
            val headerText = String(headerBytes, Charsets.ISO_8859_1)
            val headerLines = headerText.split("\r\n")
            val requestLine = headerLines.firstOrNull() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1]

            // Headers (capped to prevent header-flood memory growth)
            val headers = mutableMapOf<String, String>()
            var contentLength = 0
            var chunked = false
            for (line in headerLines.drop(1)) {
                if (line.isBlank()) continue
                if (headers.size >= MAX_HEADERS) break
                val headerParts = line.split(":", limit = 2)
                if (headerParts.size == 2) {
                    val key = headerParts[0].trim().lowercase()
                    val value = headerParts[1].trim()
                    headers[key] = value
                    if (key == "content-length") {
                        contentLength = value.toIntOrNull() ?: 0
                    }
                    if (key == "transfer-encoding" && value.lowercase().contains("chunked")) {
                        chunked = true
                    }
                }
            }

            // 3. Body: bytes, not chars. Reject chunked / oversized / truncated.
            val body = when {
                chunked -> {
                    onRequestLog?.invoke("🚫 411 Length Required [$method $path] (chunked unsupported)")
                    sendResponse(output, 411, JSONObject().put("error", "Transfer-Encoding: chunked not supported; send Content-Length"))
                    socket.close()
                    return
                }
                contentLength > MAX_BODY_BYTES -> {
                    onRequestLog?.invoke("🚫 413 Payload Too Large [$method $path] ($contentLength bytes)")
                    sendResponse(output, 413, JSONObject().put("error", "Request body too large"))
                    socket.close()
                    return
                }
                contentLength > 0 -> {
                    val buffer = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val r = rawInput.read(buffer, read, contentLength - read)
                        if (r <= 0) break
                        read += r
                    }
                    if (read < contentLength) {
                        sendResponse(output, 400, JSONObject().put("error", "Truncated request body"))
                        socket.close()
                        return
                    }
                    String(buffer, 0, read, Charsets.UTF_8)
                }
                else -> ""
            }

            // 4. EVE health probe — reachable WITHOUT authentication (spec).
            val earlyPath = path.substringBefore("?").removeSuffix("/")
            if (earlyPath == "/health") {
                onRequestLog?.invoke("💚 GET /health -> 200")
                sendResponse(output, 200, JSONObject().put("status", "ok"))
                socket.close()
                return
            }

            // 5. Authenticate — constant-time comparison + per-IP rate limiting
            val clientApiKey = headers["x-api-key"]
                ?: headers["authorization"]?.removePrefix("Bearer ")?.trim()

            if (apiKey.isNotBlank()) {
                val clientIp = socket.inetAddress?.hostAddress ?: "unknown"
                when (checkAuth(clientApiKey, clientIp)) {
                    AuthResult.Locked -> {
                        onRequestLog?.invoke("⛔ 429 Too Many Requests [$method $path]")
                        sendResponse(output, 429, JSONObject().put("error", "Too many failed attempts, try again later"))
                        socket.close()
                        return
                    }
                    AuthResult.Denied -> {
                        onRequestLog?.invoke("⚠️ 401 Unauthorized [$method $path]")
                        sendResponse(output, 401, JSONObject().put("error", "Unauthorized: Invalid X-API-Key"))
                        socket.close()
                        return
                    }
                    AuthResult.Ok -> { /* proceed */ }
                }
            }

            val cleanPath = path.substringBefore("?").removeSuffix("/")

            // 6. Route request
            when {
                // ── EVE provider endpoints (Custom HTTP SMS contract) ──
                cleanPath == "/ready" && method == "GET" -> {
                    // The probe now answers the question its name implies. It used to be
                    // `isListening && isDefaultSmsApp() && queueRunning`, which reported
                    // `{"status":"ready"}` on a device whose SEND_SMS had been revoked or whose
                    // selected SIM was gone — i.e. ready to fail every send. The decision table
                    // (and the machine-readable blockers) lives in SmsSendPreflight.
                    val preflight = com.autonomousone.messages.sms.SmsSendPreflight.inspect(
                        context = context,
                        gatewayRunning = isListening,
                        queueRunning = EveSmsQueue.isRunning,
                        defaultSmsApp = isDefaultSmsApp(),
                        selectedSubscriptionId = com.autonomousone.messages.messaging.MessagingPreferences(context)
                            .sendSubscriptionId
                            .takeIf { it != com.autonomousone.messages.messaging.MessagingPreferences.SUBSCRIPTION_UNSET }
                    )
                    sendResponse(output, if (preflight.sendReady) 200 else 503, preflight.toJson())
                }
                cleanPath == "/send" && method == "POST" -> {
                    handleEveSend(body, headers["idempotency-key"], output)
                }
                cleanPath.startsWith("/send/status/") && method == "GET" -> {
                    handleEveStatus(cleanPath.removePrefix("/send/status/"), output)
                }
                cleanPath.startsWith("/send/cancel/") && method == "POST" -> {
                    handleEveCancel(cleanPath.removePrefix("/send/cancel/"), output)
                }
                cleanPath == "/send/capacity" && method == "GET" -> {
                    handleEveCapacity(output)
                }

                // ── Scheduled sends (for external projects) ──
                cleanPath == "/api/v1/sms/schedule" && method == "POST" -> {
                    handleScheduleCreate(body, output)
                }
                cleanPath == "/api/v1/sms/schedule" && method == "GET" -> {
                    val entries = GatewayScheduler.list(context)
                    val arr = org.json.JSONArray()
                    entries.forEach { e ->
                        arr.put(org.json.JSONObject()
                            .put("scheduleId", e.scheduleId)
                            .put("phone", e.phone)
                            .put("message", e.message.take(80))
                            .put("sendAt", e.sendAt)
                            .put("status", e.status)
                            .put("sentAt", if (e.sentAt > 0) e.sentAt else org.json.JSONObject.NULL))
                    }
                    sendResponse(output, 200, JSONObject().put("schedules", arr))
                }
                cleanPath.startsWith("/api/v1/sms/schedule/") -> {
                    val scheduleId = cleanPath.removePrefix("/api/v1/sms/schedule/")
                    when (method) {
                        "GET" -> handleScheduleStatus(scheduleId, output)
                        "DELETE" -> handleScheduleCancel(scheduleId, output)
                        else -> sendResponse(output, 405, JSONObject().put("error", "method_not_allowed"))
                    }
                }

                cleanPath == "/api/v1/sms/send" && method == "POST" -> {
                    val json = try { JSONObject(body) } catch (_: org.json.JSONException) {
                        sendResponse(output, 400, JSONObject().put("error", "invalid JSON"))
                        return
                    }
                    val phone = com.autonomousone.messages.utils.DigitNormalizer
                        .toAsciiDigits(json.optString("phone", "").trim())
                    // The body is CONTENT, not metadata. It used to be read as
                    // `json.optString("message", "").trim()` and that trimmed value was then
                    // transmitted — so a message GMweb sent as "\nline1\nline2\n" left the device
                    // as "line1\nline2", silently edited on a channel where the recipient cannot
                    // tell. Only the line-ending REPRESENTATION is normalised here; validation
                    // inspects the body and transmission receives this exact value.
                    val message = com.autonomousone.messages.sms.SmsBodyText
                        .normalizeLineEndings(json.optString("message", ""))
                    // mission §78: the same convention the EVE endpoint already accepts. The body field
                    // is allowed too, so a caller that cannot set headers still has a way to be safe.
                    val idempotencyKey = headers["idempotency-key"]
                        ?.trim()?.takeIf { it.isNotBlank() }
                        ?: json.optString("idempotencyKey", "").trim().takeIf { it.isNotBlank() }
                    val threadId = json.optLong("threadId", 0L)

                    // Optional per-call overrides (absent → user's Messaging prefs).
                    val hasSubId = json.has("subscription_id")
                    val subscriptionId = if (hasSubId) json.optInt("subscription_id", -1) else null
                    val smsc = if (json.has("smsc")) json.optString("smsc", "").trim() else ""

                    val invalidSmsc = smsc.isNotBlank() && !SMSC_REGEX.matches(smsc)
                    val invalidSubId = hasSubId && subscriptionId != null && subscriptionId < -1

                    if (phone.isBlank() || message.isBlank()) {
                        sendResponse(output, 400, JSONObject().put("error", "phone and message required"))
                    } else if (invalidSmsc) {
                        sendResponse(output, 400, JSONObject().put(
                            "error", "smsc must be a phone number like +989100000000"
                        ))
                    } else if (invalidSubId) {
                        sendResponse(output, 400, JSONObject().put(
                            "error", "subscription_id must be a valid subscription id (-1 = default)"
                        ))
                    } else if (!idempotencyKey.isNullOrBlank()) {
                        // mission §78: with a key, a retry can never send twice. This is the only
                        // idempotent way to send over this endpoint, and it is what a caller should use
                        // whenever it might retry.
                        when (
                            val result = smsSender.sendIdempotentBlocking(
                                phone = phone,
                                text = message,
                                subscriptionIdOverride = subscriptionId,
                                smscOverride = smsc,
                                threadId = threadId,
                                idempotencyKey = idempotencyKey,
                                clientMessageId = idempotencyKey
                            )
                        ) {
                            is com.autonomousone.messages.sms.SmsSender.IdempotentSendOutcome.Sent -> {
                                onRequestLog?.invoke("📩 POST /api/v1/sms/send accepted -> ***${phone.takeLast(4)}")
                                sendResponse(output, 202, JSONObject().apply {
                                    put("status", "accepted")
                                    put("id", result.rowId)
                                    put("phone", phone)
                                    put("message", message)
                                    put("idempotent", true)
                                    if (hasSubId) put("subscription_id", subscriptionId ?: -1)
                                    if (smsc.isNotBlank()) put("smsc", smsc)
                                })
                            }
                            is com.autonomousone.messages.sms.SmsSender.IdempotentSendOutcome.AlreadySent -> {
                                // The message WAS accepted — by the earlier call with this key. A
                                // duplicate is not a failure, so it keeps the 202 the first call got and
                                // says plainly that nothing was sent this time.
                                onRequestLog?.invoke(
                                    "↺ POST /api/v1/sms/send duplicate key -> ***${phone.takeLast(4)} " +
                                        "(nothing sent)"
                                )
                                sendResponse(output, 202, JSONObject().apply {
                                    put("status", "accepted")
                                    put("duplicate", true)
                                    put("phone", phone)
                                    put("idempotent", true)
                                })
                            }
                            is com.autonomousone.messages.sms.SmsSender.IdempotentSendOutcome.Rejected -> {
                                onRequestLog?.invoke("📩 POST /api/v1/sms/send REJECTED (${result.reason})")
                                sendResponse(output, 503, JSONObject().apply {
                                    put("status", "failed")
                                    put("error", result.reason)
                                    put("phone", phone)
                                    put("idempotent", true)
                                })
                            }
                        }
                    } else {
                        // v2.6.10: explicit outcome. A modem rejection is now
                        // 503, never a lying 200 "success". 202 Accepted means
                        // "handed to telephony"; SENT/DELIVERED arrive later
                        // via the status callbacks.
                        //
                        // No idempotency key was supplied, so this call CANNOT be deduped — there is
                        // nothing to identify a retry by. The response says so rather than letting a
                        // caller assume a retry is safe: a guessed key would have to come from the
                        // phone and message, which would suppress a legitimately repeated message.
                        when (val outcome = smsSender.sendWithOutcome(
                            phone, message, subscriptionId, smsc, fromGateway = true,
                        )) {
                            is com.autonomousone.messages.sms.SmsSender.SendOutcome.Accepted -> {
                                // mission §43's sanctioned form for a recipient in a log: `***1234`.
                                onRequestLog?.invoke("📩 POST /api/v1/sms/send accepted -> ***${phone.takeLast(4)}")
                                sendResponse(output, 202, JSONObject().apply {
                                    put("status", "accepted")
                                    put("id", outcome.rowId)
                                    put("phone", phone)
                                    put("message", message)
                                    put("idempotent", false)
                                    put("retrySafe", false)
                                    if (hasSubId) put("subscription_id", subscriptionId ?: -1)
                                    if (smsc.isNotBlank()) put("smsc", smsc)
                                })
                            }
                            is com.autonomousone.messages.sms.SmsSender.SendOutcome.Held -> {
                                // The modem does not have it yet: a voice call is holding the radio and
                                // the durable hold queue will submit it when the call ends. 202 stays
                                // correct for "accepted for delivery", but the body must say so.
                                onRequestLog?.invoke("📩 POST /api/v1/sms/send HELD (voice call) -> ***${phone.takeLast(4)}")
                                sendResponse(output, 202, JSONObject().apply {
                                    put("status", "held_call")
                                    put("id", outcome.rowId)
                                    put("phone", phone)
                                    put("message", message)
                                    put("idempotent", false)
                                    put("retrySafe", false)
                                    put("note", "queued until the voice call ends; nothing was sent yet")
                                    if (hasSubId) put("subscription_id", subscriptionId ?: -1)
                                    if (smsc.isNotBlank()) put("smsc", smsc)
                                })
                            }
                            is com.autonomousone.messages.sms.SmsSender.SendOutcome.Rejected -> {
                                onRequestLog?.invoke("📩 POST /api/v1/sms/send REJECTED (${outcome.reason})")
                                sendResponse(output, 503, JSONObject().apply {
                                    put("status", "failed")
                                    put("error", outcome.reason)
                                    if (outcome.rowId != null) put("id", outcome.rowId)
                                    put("phone", phone)
                                    put("idempotent", false)
                                })
                            }
                        }
                    }
                }
                cleanPath == "/api/v1/mms/send" && method == "POST" -> {
                    val json = try { JSONObject(body) } catch (_: org.json.JSONException) {
                        sendResponse(output, 400, JSONObject().put("error", "invalid JSON"))
                        return
                    }
                    val phone = com.autonomousone.messages.utils.DigitNormalizer
                        .toAsciiDigits(json.optString("phone", "").trim())
                    val imageUrl = json.optString("imageUrl", "").trim()

                    if (phone.isBlank() || imageUrl.isBlank()) {
                        sendResponse(output, 400, JSONObject().put("error", "phone and imageUrl required"))
                    } else {
                        val imageUri = resolveImageUri(imageUrl)
                        if (imageUri == null) {
                            onRequestLog?.invoke("🖼 POST /api/v1/mms/send rejected (unsupported imageUrl)")
                            sendResponse(output, 400, JSONObject().put(
                                "error", "imageUrl must be an https:// URL on a public host"
                            ))                        } else {
                            // The response SHAPE is unchanged (`status` + HTTP code), because GMweb
                            // reads it: a refusal still reports "failed" with a 500. What is new is
                            // `reason` — the caller used to get a bare failure with no way to tell an
                            // oversize photo from an unreadable one.
                            val result = try {
                                mmsSender.sendImage(phone, imageUri)
                            } finally {
                                cleanupCacheFile(imageUri)
                            }
                            onRequestLog?.invoke(
                                "🖼 POST /api/v1/mms/send -> ${PhoneToken.of(phone)} " +
                                    "(queued=${result.queued})"
                            )
                            sendResponse(output, if (result is MmsSendResult.Queued) 200 else 500, JSONObject().apply {
                                put("status", if (result is MmsSendResult.Queued) "success" else "failed")
                                put("phone", phone)
                                if (result is MmsSendResult.Rejected) {
                                    put("reason", result.reason)
                                    put("code", result.code)
                                }
                            })
                        }
                    }
                }
                cleanPath == "/api/v1/sms/inbox" && method == "GET" -> {
                    try {
                        val smsList = smsRepository.getAllSms().take(50)
                        val jsonArray = JSONArray()
                        smsList.forEach { sms ->
                            jsonArray.put(JSONObject().apply {
                                put("id", sms.id)
                                put("sender", sms.sender)
                                put("message", sms.message)
                                put("date", sms.date)
                                put("type", if (sms.type == 1) "received" else "sent")
                            })
                        }
                        onRequestLog?.invoke("📬 GET /api/v1/sms/inbox -> ${smsList.size} items")
                        sendResponse(output, 200, JSONObject().apply {
                            put("status", "success")
                            put("count", smsList.size)
                            put("messages", jsonArray)
                        })
                    } catch (e: Exception) {
                        Log.e(TAG, "Inbox query failed", e)
                        onRequestLog?.invoke("❌ GET /api/v1/sms/inbox error: ${e.message}")
                        // Do not leak internal exception details to API clients.
                        sendResponse(output, 500, JSONObject().apply {
                            put("status", "error")
                            put("error", "Failed to query SMS database")
                        })
                    }
                }
                cleanPath == "/api/v1/sms" && method == "GET" -> {
                    try {
                        val queryParams = parseQueryParams(path)
                        val limit = queryParams["limit"]?.toIntOrNull()
                        val offset = queryParams["offset"]?.toIntOrNull()
                        val type = queryParams["type"]
                        val phone = queryParams["phone"] ?: queryParams["from"]
                        val fromDateStr = queryParams["from_date"]
                        val toDateStr = queryParams["to_date"]

                        val fromDate = fromDateStr?.let { parseDateToMillis(it) }
                        val toDate = toDateStr?.let { parseDateToMillis(it) }

                        val smsList = smsRepository.getSmsWithFilters(
                            limit = limit,
                            offset = offset,
                            type = type,
                            phone = phone,
                            fromDate = fromDate,
                            toDate = toDate
                        )

                        val jsonArray = JSONArray()
                        smsList.forEach { sms ->
                            jsonArray.put(JSONObject().apply {
                                put("id", sms.id)
                                put("sender", sms.sender)
                                put("message", sms.message)
                                put("date", sms.date)
                                put("type", if (sms.type == 1) "received" else "sent")
                                put("threadId", sms.threadId)
                                put("unread", sms.unread)
                            })
                        }

                        onRequestLog?.invoke("📬 GET /api/v1/sms -> ${smsList.size} items (limit=$limit, offset=$offset)")
                        sendResponse(output, 200, JSONObject().apply {
                            put("status", "success")
                            put("count", smsList.size)
                            put("limit", limit ?: "all")
                            put("offset", offset ?: 0)
                            put("messages", jsonArray)
                        })
                    } catch (e: Exception) {
                        Log.e(TAG, "SMS query failed", e)
                        onRequestLog?.invoke("❌ GET /api/v1/sms error: ${e.message}")
                        // Do not leak internal exception details to API clients.
                        sendResponse(output, 500, JSONObject().apply {
                            put("status", "error")
                            put("error", "Failed to query SMS database")
                        })
                    }
                }
                cleanPath == "/api/v1/status" -> {
                    val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
                    val batteryLevel = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1

                    onRequestLog?.invoke("ℹ️ GET /api/v1/status -> 200 OK")
                    sendResponse(output, 200, JSONObject().apply {
                        put("status", "online")
                        put("version", "1.0")
                        put("ip", getLocalIpAddress())
                        put("port", port)
                        put("batteryLevel", batteryLevel)
                        put("isDefaultSmsApp", isDefaultSmsApp())
                        put("timestamp", System.currentTimeMillis())
                    })
                }
                else -> {
                    sendResponse(output, 404, JSONObject().put("error", "Endpoint not found"))
                }
            }

        } catch (e: Exception) {
            Log.e(TAG, "Client handler exception", e)
            try {
                val output = socket.getOutputStream()
                // Do not leak internal exception details to API clients.
                sendResponse(output, 500, JSONObject().put("error", "Internal server error"))
            } catch (ignored: Exception) {}
        } finally {
            try { socket.close() } catch (e: Exception) {}
        }
    }

    private enum class AuthResult { Ok, Denied, Locked }

    // ── EVE provider handlers (Custom HTTP SMS contract) ─────────────────────

    private fun isDefaultSmsApp(): Boolean = DefaultSmsRole.isHeld(context)

    private fun handleEveSend(body: String, idempotencyKey: String?, output: java.io.OutputStream) {
        try {
            if (EveSmsQueue.totalPending() >= EveSmsQueue.ANNOUNCEMENT_LIMIT) {
                onRequestLog?.invoke("🚦 POST /send -> 429 rate limited")
                sendResponse(
                    output, 429,
                    JSONObject()
                        .put("error", "rate_limited")
                        .put("retryAfterSeconds", EveSmsQueue.RETRY_AFTER_SECONDS),
                    extraHeaders = mapOf("Retry-After" to EveSmsQueue.RETRY_AFTER_SECONDS.toString())
                )
                return
            }

            val json = JSONObject(body)
            val to = com.autonomousone.messages.utils.DigitNormalizer
                .toAsciiDigits(json.optString("to", "").trim())
            // Same rule as /api/v1/sms/send: normalise line endings, never trim the body that is
            // going to be transmitted (see SmsBodyText).
            val text = com.autonomousone.messages.sms.SmsBodyText
                .normalizeLineEndings(json.optString("text", ""))
            val priority = json.optString("priority", "").trim().lowercase()

            val digitsOnly = to.filter { it.isDigit() }
            val invalidTo = to.isBlank() || digitsOnly.length < 10
            val invalidPriority = priority.isNotBlank() && !EveSmsQueue.PRIORITY_LEVELS.containsKey(priority)

            when {
                invalidTo || text.isBlank() -> {
                    sendResponse(output, 400, JSONObject().put("error", "invalid_request"))
                }
                invalidPriority -> {
                    sendResponse(output, 400, JSONObject().put("error", "invalid_priority"))
                }
                else -> {
                    val effectivePriority = priority.ifBlank { "announcement" }
                    val result = EveSmsQueue.enqueue(to, text, effectivePriority, idempotencyKey)
                    // mission §43: the recipient is a token here, exactly as it is on the other send
                    // endpoints. This line logged the raw number, and the guard against that pinned the
                    // variable name `$phone` in the neighbouring handler — so `$to` slipped past it.
                    onRequestLog?.invoke(
                        "📨 POST /send -> ${PhoneToken.of(to)} " +
                            "(${result.record.priority}, ${result.record.status})"
                    )
                    sendResponse(
                        output, if (result.created) 202 else 200,
                        eveAcceptedJson(result.record).put("queuePosition", queuePosition(result.record))
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "EVE /send failed", e)
            sendResponse(output, 400, JSONObject().put("error", "invalid_request"))
        }
    }

    /** 1-based position among queued jobs that will be sent no later than this one. */
    private fun queuePosition(record: com.autonomousone.messages.eve.EveSmsQueue.Record): Int {
        return EveSmsQueue.pendingByPriority().entries
            .filter { (EveSmsQueue.PRIORITY_LEVELS[it.key] ?: 99) <= record.priorityLevel }
            .sumOf { it.value }
            .coerceAtLeast(1)
    }

    // ── Scheduled send handlers ──────────────────────────────────────────────

    /**
     * POST /api/v1/sms/schedule
     * Body: { phone, message, sendAt?: epoch-ms, delaySeconds?, scheduleId? (client idempotency) }
     */
    private fun handleScheduleCreate(body: String, output: java.io.OutputStream) {
        try {
            val json = JSONObject(body)
            val rawPhone = json.optString("phone", "").trim()
            val message = json.optString("message", "")
            val phone = com.autonomousone.messages.utils.DigitNormalizer.toAsciiDigits(rawPhone)

            val sendAt = when {
                json.has("sendAt") -> json.optLong("sendAt", 0L)
                json.has("delaySeconds") -> System.currentTimeMillis() +
                        json.optLong("delaySeconds", 0L) * 1000L
                else -> 0L
            }

            when {
                phone.filter { it.isDigit() }.length < 10 || message.isBlank() ->
                    sendResponse(output, 400, JSONObject().put("error", "phone and message required"))
                sendAt <= System.currentTimeMillis() - 5_000L ->
                    sendResponse(output, 400, JSONObject().put("error", "sendAt must be in the future"))
                else -> {
                    val (entry, created) = GatewayScheduler.schedule(context, phone, message, sendAt)
                    // mission §43: the recipient is reported as a token, never dialable digits.
                    onRequestLog?.invoke(
                        "⏰ POST /api/v1/sms/schedule -> ${PhoneToken.of(phone)} @ $sendAt (${entry.status})"
                    )
                    sendResponse(
                        output, if (created) 202 else 200,
                        JSONObject()
                            .put("scheduleId", entry.scheduleId)
                            .put("status", entry.status)
                            .put("sendAt", entry.sendAt)
                            .put("created", created)
                    )
                }
            }
        } catch (e: IllegalStateException) {
            sendResponse(output, 429, JSONObject().put("error", e.message ?: "too_many_pending"))
        } catch (e: Exception) {
            Log.e(TAG, "schedule create failed", e)
            sendResponse(output, 400, JSONObject().put("error", "invalid_request"))
        }
    }

    private fun handleScheduleStatus(scheduleId: String, output: java.io.OutputStream) {
        val e = GatewayScheduler.get(context, scheduleId)
        if (e == null) {
            sendResponse(output, 404, JSONObject().put("error", "not_found"))
            return
        }
        sendResponse(
            output, 200,
            JSONObject()
                .put("scheduleId", e.scheduleId)
                .put("phone", e.phone)
                .put("message", e.message.take(80))
                .put("sendAt", e.sendAt)
                .put("status", e.status)
                .put("sentAt", if (e.sentAt > 0) e.sentAt else JSONObject.NULL)
                .put("failedReason", e.failedReason ?: JSONObject.NULL)
        )
    }

    private fun handleScheduleCancel(scheduleId: String, output: java.io.OutputStream) {
        val ok = GatewayScheduler.cancel(context, scheduleId)
        onRequestLog?.invoke("✖ DELETE /api/v1/sms/schedule/$scheduleId -> ${if (ok) "cancelled" else "not_cancellable"}")
        if (ok) {
            sendResponse(output, 200, JSONObject().put("ok", true))
        } else {
            sendResponse(output, 409, JSONObject().put("ok", false).put("reason", "not_cancellable_or_unknown"))
        }
    }

    private fun handleEveStatus(requestId: String, output: java.io.OutputStream) {
        val rec = EveSmsQueue.status(requestId)
        if (rec == null) {
            sendResponse(output, 404, JSONObject().put("error", "not_found"))
            return
        }
        onRequestLog?.invoke("🔍 GET /send/status/${rec.requestId} -> ${rec.status}")
        val json = JSONObject()
            .put("requestId", rec.requestId)
            .put("jobId", rec.jobId)
            .put("status", eveStatusString(rec.status))
            .put("state", eveStateString(rec.status))
            .put("stage", eveStage(rec))
            .put("terminal", rec.terminal)
            .put("successful", rec.successful)
            .put("priority", rec.priority)
            .put("priorityLevel", rec.priorityLevel)
            .put("submittedOnce", rec.submittedOnce || rec.terminal)
            .put("requestedTo", rec.to)
            .put("sentTo", rec.to)
            // GMweb-compatible verification fields so the Eve poller can parse
            // them uniformly across both providers. Native SIM sends are
            // confirmed by the radio, so there is no separate verification pass.
            .put("verificationStatus", rec.verificationStatus)
            .put("verificationAttempts", rec.verificationAttempts)
            .put("recipientEvidence", JSONObject.NULL)
            .put("conversationUrl", JSONObject.NULL)
            .put("sentAt", rec.sentAt.takeIf { it > 0 }?.let { eveIsoTimestamp(it) } ?: JSONObject.NULL)
            .put("failedReason", rec.failedReason ?: JSONObject.NULL)
            // ── Metadata-aware task identity + final pre-send gate trace ──
            // Additive fields; opaque ids and non-secret metadata only.
            .put("source", rec.source ?: JSONObject.NULL)
            .put("gatewayRequestId", rec.gatewayRequestId ?: JSONObject.NULL)
            .put("serviceKey", rec.serviceKey ?: JSONObject.NULL)
            .put("notificationKind", rec.notificationKind ?: JSONObject.NULL)
            .put("generation", rec.generation)
            .put("correlationId", rec.correlationId ?: JSONObject.NULL)
            .put("requiresValidation", rec.requiresValidation)
            .put("validationResult", rec.validationResult ?: JSONObject.NULL)
            .put("validationAttempts", rec.validationAttempts)
            .put("validatedAt", rec.validatedAt.takeIf { it > 0 }?.let { eveIsoTimestamp(it) } ?: JSONObject.NULL)
            .put("deferredUntil", rec.deferredUntil.takeIf { it > 0 }?.let { eveIsoTimestamp(it) } ?: JSONObject.NULL)
            .put("supersededReason", rec.supersededReason ?: JSONObject.NULL)
            .put("outcome", rec.outcome)
            // Exact instant the native SmsManager funnel was entered — the
            // diagnostic anchor for the (unavoidable) validation→radio race.
            .put(
                "nativeSubmitStartedAt",
                rec.nativeSubmitStartedAt.takeIf { it > 0 }?.let { eveIsoTimestamp(it) } ?: JSONObject.NULL
            )
        sendResponse(output, 200, json)
    }

    private fun handleEveCancel(requestId: String, output: java.io.OutputStream) {
        val result = EveSmsQueue.cancel(requestId)
        if (result == null) {
            sendResponse(output, 404, JSONObject().put("error", "not_found"))
            return
        }
        onRequestLog?.invoke("✋ POST /send/cancel/$requestId -> ok=${result.ok}")
        if (result.ok) {
            val rec = EveSmsQueue.status(requestId)
            sendResponse(output, 200, JSONObject()
                .put("ok", true)
                .put("status", "cancelled")
                .put("state", "cancelled")
                .put("terminal", true)
                .put("successful", false))
            rec?.let { /* persisted via queue */ }
        } else {
            val rec = EveSmsQueue.status(requestId)
            sendResponse(output, 200, JSONObject()
                .put("ok", false)
                .put("reason", result.reason ?: "not_cancellable")
                .put("status", rec?.let { eveStatusString(it.status) } ?: "unknown")
                .put("terminal", rec?.terminal ?: false))
        }
    }

    private fun handleEveCapacity(output: java.io.OutputStream) {
        val pending = EveSmsQueue.pendingByPriority()
        val announcementPending = pending["announcement"] ?: 0
        val available = (EveSmsQueue.ANNOUNCEMENT_LIMIT - announcementPending).coerceAtLeast(0)
        onRequestLog?.invoke("📊 GET /send/capacity -> $pending")
        sendResponse(output, 200, JSONObject()
            .put("priorities", JSONObject(pending.toString()))
            .put("announcement", JSONObject()
                .put("limit", EveSmsQueue.ANNOUNCEMENT_LIMIT)
                .put("pending", announcementPending)
                .put("available", available)
                .put("recommendedBatchSize", minOf(EveSmsQueue.RECOMMENDED_BATCH_SIZE, available))))
    }

    private fun eveStatusString(status: com.autonomousone.messages.eve.EveSmsQueue.Status): String =
        when (status) {
            com.autonomousone.messages.eve.EveSmsQueue.Status.QUEUED -> "queued"
            com.autonomousone.messages.eve.EveSmsQueue.Status.ACTIVE -> "active"
            com.autonomousone.messages.eve.EveSmsQueue.Status.SENT -> "sent"
            com.autonomousone.messages.eve.EveSmsQueue.Status.FAILED -> "failed"
            com.autonomousone.messages.eve.EveSmsQueue.Status.CANCELLED -> "cancelled"
            com.autonomousone.messages.eve.EveSmsQueue.Status.SUPERSEDED -> "superseded"
            com.autonomousone.messages.eve.EveSmsQueue.Status.DEFERRED -> "deferred"
        }

    private fun eveStateString(status: com.autonomousone.messages.eve.EveSmsQueue.Status): String =
        when (status) {
            com.autonomousone.messages.eve.EveSmsQueue.Status.QUEUED -> "queued"
            com.autonomousone.messages.eve.EveSmsQueue.Status.ACTIVE -> "running"
            // Non-terminal fail-closed holding state: not completed, not sendable.
            com.autonomousone.messages.eve.EveSmsQueue.Status.DEFERRED -> "deferred"
            else -> "completed"
        }

    private fun eveStage(rec: com.autonomousone.messages.eve.EveSmsQueue.Record): String =
        when (rec.status) {
            com.autonomousone.messages.eve.EveSmsQueue.Status.QUEUED -> "queue"
            com.autonomousone.messages.eve.EveSmsQueue.Status.ACTIVE -> "provider_send"
            com.autonomousone.messages.eve.EveSmsQueue.Status.SENT -> "provider_delivery"
            com.autonomousone.messages.eve.EveSmsQueue.Status.FAILED -> "sending_failed"
            com.autonomousone.messages.eve.EveSmsQueue.Status.CANCELLED -> "cancelled"
            com.autonomousone.messages.eve.EveSmsQueue.Status.SUPERSEDED -> "superseded"
            com.autonomousone.messages.eve.EveSmsQueue.Status.DEFERRED -> "validation_deferred"
        }

    private fun eveAcceptedJson(rec: com.autonomousone.messages.eve.EveSmsQueue.Record): JSONObject =
        JSONObject()
            .put("requestId", rec.requestId)
            .put("jobId", rec.jobId)
            .put("statusUrl", "/send/status/${rec.requestId}")
            .put("status", eveStatusString(rec.status))
            .put("priority", rec.priority)
            .put("priorityLevel", rec.priorityLevel)

    /**
     * Constant-time API-key comparison with per-IP brute-force throttling.
     */
    private fun checkAuth(clientApiKey: String?, clientIp: String): AuthResult {
        val now = System.currentTimeMillis()

        // Periodically purge stale failure records so the map cannot grow unbounded.
        if (authFailures.size > FAILURE_PURGE_THRESHOLD) {
            authFailures.entries.removeIf {
                it.value[2] <= now && now - it.value[1] > AUTH_WINDOW_MS
            }
        }

        val record = authFailures[clientIp]
        // Lockout still active?
        if (record != null && record[2] > now) {
            return AuthResult.Locked
        }

        // Window expired → reset the failure counter
        var failures = if (record == null || now - record[1] > AUTH_WINDOW_MS) 0 else record[0].toInt()

        val authorized = clientApiKey != null && MessageDigest.isEqual(
            apiKey.toByteArray(Charsets.UTF_8),
            clientApiKey.toByteArray(Charsets.UTF_8)
        )

        return if (authorized) {
            authFailures.remove(clientIp)
            AuthResult.Ok
        } else {
            failures++
            val windowStart = if (failures == 1) now else (record?.get(1) ?: now)
            val lockedUntil = if (failures >= MAX_AUTH_FAILURES) now + LOCKOUT_MS else 0L
            authFailures[clientIp] = longArrayOf(failures.toLong(), windowStart, lockedUntil)
            AuthResult.Denied
        }
    }

    private fun sendResponse(
        output: OutputStream,
        statusCode: Int,
        json: JSONObject,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val statusMsg = when (statusCode) {
            200 -> "OK"
            201 -> "Created"
            202 -> "Accepted"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            413 -> "Payload Too Large"
            429 -> "Too Many Requests"
            503 -> "Service Unavailable"
            else -> "Internal Server Error"
        }
        val bodyBytes = json.toString(2).toByteArray(Charsets.UTF_8)
        val extra = extraHeaders.entries.joinToString("") { (k, v) -> "$k: $v\r\n" }
        val header = "HTTP/1.1 $statusCode $statusMsg\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                extra +
                "Content-Length: ${bodyBytes.size}\r\n" +
                "Connection: close\r\n\r\n"

        output.write(header.toByteArray(Charsets.UTF_8))
        output.write(bodyBytes)
        output.flush()
    }

    /**
     * v2.6.10: read raw header bytes up to the CRLFCRLF (or bare-LF) header
     * terminator, capped at maxBytes. Byte-accurate; no charset decoding.
     * Returns null when the cap is exceeded without a terminator.
     */
    private fun readUntilHeaderEnd(input: InputStream, maxBytes: Int): ByteArray? {
        val buf = ByteArrayOutputStream(minOf(maxBytes, 8 * 1024))
        var prev = -1
        var cur = input.read()
        var count = 0
        while (cur != -1 && count < maxBytes) {
            buf.write(cur)
            count++
            if (prev == 0x0D && cur == 0x0A) { // saw CRLF; a blank line ends headers
                val b1 = input.read()
                val b2 = if (b1 != -1) input.read() else -1
                if (b1 == 0x0D && b2 == 0x0A) {
                    buf.write(b1); buf.write(b2)
                    return buf.toByteArray()
                }
                if (b1 == 0x0A) { // bare-LF blank line also ends headers
                    buf.write(b1)
                    return buf.toByteArray()
                }
                if (b1 != -1) { buf.write(b1); count++ }
                if (b2 != -1) { buf.write(b2); count++ }
                prev = b2
                cur = input.read()
                continue
            }
            prev = cur
            cur = input.read()
        }
        return if (count >= maxBytes && cur != -1) null else buf.toByteArray()
    }

    /**
     * Resolve the caller-supplied MMS image reference into a readable Uri.
     *
     * v2.6.10 hardening (SSRF / provider-access surface):
     *  - `content://` is NO LONGER accepted from remote API callers: a
     *    gateway client must not aim the app at arbitrary ContentProviders
     *    with the app's own permissions. UI-internal MMS flows still pass
     *    content:// natively; this path is only the remote REST endpoint.
     *  - `https://` downloads are restricted to PUBLIC hosts: loopback and
     *    private ranges (10/8, 172.16/12, 192.168/16, 169.254/16, ULA
     *    fc00::/7, v6 link/site-local) are refused so the phone cannot be
     *    turned into a pivot into its own LAN.
     *  - Plain `http://` stays rejected (cleartext policy).
     */
    private fun resolveImageUri(imageUrl: String): Uri? {
        return try {
            when {
                imageUrl.startsWith("https://") -> downloadImageToCache(imageUrl)
                else -> null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to resolve MMS imageUrl", e)
            null
        }
    }

    /** True when [host] resolves to a public (non-private/loopback) address. */
    private fun isPublicHttpHost(host: String): Boolean {
        val h = host.trim().trimEnd('.').lowercase()
        if (h.isEmpty()) return false
        val addr = runCatching { java.net.InetAddress.getByName(h) }.getOrNull() ?: return false
        return when (addr) {
            is java.net.Inet4Address -> {
                val b = addr.address
                val first = b[0].toInt() and 0xFF
                val second = b[1].toInt() and 0xFF
                !(
                    first == 10 ||                             // 10/8
                        (first == 172 && second in 16..31) ||  // 172.16/12
                        (first == 192 && second == 168) ||     // 192.168/16
                        (first == 169 && second == 254) ||     // 169.254/16 link-local
                        first == 127 ||                        // loopback
                        first == 0                             // 0.0.0.0/8
                    )
            }
            is java.net.Inet6Address -> {
                !addr.isLinkLocalAddress && !addr.isLoopbackAddress &&
                    !addr.isAnyLocalAddress && !addr.isSiteLocalAddress &&
                    !addr.isUniqueLocalUla()
            }
            else -> false
        }
    }

    /** fc00::/7 unique-local check (first byte masked with 0xFE equals 0xFC). */
    private fun java.net.Inet6Address.isUniqueLocalUla(): Boolean =
        (address[0].toInt() and 0xFE) == 0xFC

    /** True when the https URL host passes the public-host policy. */
    private fun isAllowedRemoteImageUrl(urlString: String): Boolean {
        return try {
            val url = java.net.URL(urlString)
            url.protocol == "https" && isPublicHttpHost(url.host)
        } catch (_: Exception) {
            false
        }
    }

    private fun downloadImageToCache(urlString: String): Uri? {
        // v2.6.10 SSRF guard, enforced here so EVERY download path is covered.
        if (!isAllowedRemoteImageUrl(urlString)) {
            Log.w(TAG, "Blocked non-public https imageUrl (SSRF guard)")
            return null
        }
        val conn = java.net.URL(urlString).openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        conn.instanceFollowRedirects = false
        try {
            if (conn.responseCode !in 200..299) return null
            val reported = conn.contentLengthLong
            if (reported > MAX_IMAGE_DOWNLOAD_BYTES) return null

            val file = java.io.File(context.cacheDir, "mms_${System.currentTimeMillis()}.img")
            conn.inputStream.use { input ->
                file.outputStream().use { out ->
                    var total = 0L
                    val buf = ByteArray(8192)
                    while (true) {
                        val r = input.read(buf)
                        if (r <= 0) break
                        total += r
                        if (total > MAX_IMAGE_DOWNLOAD_BYTES) {
                            file.delete()
                            return null
                        }
                        out.write(buf, 0, r)
                    }
                }
            }
            return androidx.core.content.FileProvider.getUriForFile(
                context,
                "${context.packageName}.provider",
                file
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun cleanupCacheFile(uri: Uri) {
        try {
            val path = uri.path ?: return
            val file = java.io.File(path)
            if (file.parentFile == context.cacheDir && file.name.startsWith("mms_")) {
                file.delete()
            }
        } catch (_: Exception) {}
    }

    private fun parseQueryParams(path: String): Map<String, String> {
        val params = mutableMapOf<String, String>()
        val queryStart = path.indexOf('?')
        if (queryStart == -1 || queryStart == path.length - 1) return params

        val query = path.substring(queryStart + 1)
        query.split('&').forEach { param ->
            val keyValue = param.split('=', limit = 2)
            if (keyValue.size == 2) {
                val key = java.net.URLDecoder.decode(keyValue[0], "UTF-8")
                val value = java.net.URLDecoder.decode(keyValue[1], "UTF-8")
                params[key] = value
            }
        }
        return params
    }

    private fun parseDateToMillis(dateStr: String): Long? {
        return try {
            if (dateStr.matches(Regex("^\\d+$"))) {
                dateStr.toLong()
            } else {
                val parts = dateStr.split('-')
                if (parts.size == 3) {
                    val year = parts[0].toInt()
                    val month = parts[1].toInt()
                    val day = parts[2].toInt()
                    val cal = java.util.Calendar.getInstance()
                    cal.set(year, month - 1, day, 0, 0, 0)
                    cal.set(java.util.Calendar.MILLISECOND, 0)
                    cal.timeInMillis
                } else null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing date: $dateStr", e)
            null
        }
    }
}
