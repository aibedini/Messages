package com.autonomousone.messages.gateway

import com.autonomousone.messages.companion.CompanionState
import android.content.Context
import android.util.Log
import com.autonomousone.messages.messaging.MessagingPreferences
import com.autonomousone.messages.model.Sms
import com.autonomousone.messages.repository.ArchiveRepository
import com.autonomousone.messages.repository.BlocklistRepository
import com.autonomousone.messages.repository.WebVisibilityRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL

/**
 * PR-02 (TechSpec §86): the fire-and-forget CLOUD path is DELETED — cloud
 * events are committed to `gateway_event_outbox` inside the Room transaction
 * that lands the message (see TelephonySyncCoordinator + GatewayEventFactory)
 * and transmitted by EventUploader with retry/ACK. What remains here is the
 * user-configured LOCAL webhook only: best-effort by design, consent-gated,
 * unchanged behaviour.
 *
 * v0.41 (`messages-live-webhook-v1`): this local webhook is the ONE live
 * inbound feed for GOD AI, and it stays best-effort — no retry queue, no new
 * foreground service, no WorkManager loop, because buying reliability with
 * persistent battery cost is a trade-off the owner explicitly does not want.
 * What is added is only what must never leave the phone: archived/HIDDEN
 * threads, oversized messages and over-cap bursts are dropped with a code-only
 * log. The payload grows `archived` (always false on the wire) and keeps every
 * existing key unchanged; the HMAC headers are unchanged.
 *
 * v0.48 (hide-from-web absolute): HIDE-FROM-WEB is enforced here exactly like
 * archive — a hidden address OR a hidden opaque conversation is skipped before
 * any network call. After a successful local hide/show decision the app also
 * sends one signed visibility event (conversation_hidden / conversation_shown,
 * body {event, phone, timestamp}) to the SAME configured URL with the SAME
 * secret/HMAC contract, best effort. No message content, no secret and no URL is
 * ever logged; hidden history is only removed on the GOD AI side by the
 * receiver.
 */
object WebhookEngine {

    private const val TAG = "WEBHOOK_ENGINE"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * In-process fixed-window cap (60 POSTs/min). Deliberately not persisted and
     * not scheduled: a process restart resetting it is fine, and a drop here is
     * recovered by the SMS backup import / GMweb outbound sync — never by a
     * local retry queue.
     */
    private val rateLimiter = PerMinuteRateLimiter()

    /** Outgoing SMS have their own window, so a gateway burst cannot crowd out received messages. */
    private val sentRateLimiter = PerMinuteRateLimiter(maxPostsPerWindow = 30)

    /** Local webhook dispatch for incoming SMS (best-effort, never critical). */
    fun sendLocalWebhook(context: Context, sms: Sms) {
        // A linked tablet sends nothing of its own anywhere on the gateway's behalf.
        if (CompanionState.get(context).isCompanion) return
        val prefs = GatewayPreferences(context)
        val webhookUrl = prefs.webhookUrl.trim()

        // 1) The gates that already existed: gateway consent + runtime enabled,
        //    URL configured, HTTPS only.
        WebhookDispatchPolicy.configurationSkip(
            hasConsentAndEnabled =
                GatewayAccessPolicy.canTransmit(prefs.hasGatewayConsent, prefs.isEnabled),
            webhookUrl = webhookUrl,
        )?.let { skip ->
            Log.d(TAG, skip.code)
            return
        }

        // 2) HIDE in the app hides the conversation from AI too. The archive
        //    store and the hide-from-web store use the same provider thread ids
        //    this Sms carries; a hidden address covers every spelling of the
        //    sender, exactly like the cloud-event gate.
        val archived = ArchiveRepository(context).isArchived(sms.threadId)
        val hiddenAddress = MessagingPreferences(context).isHiddenFromWebAddress(sms.sender)
        WebhookDispatchPolicy.eventSkip(
            archived = archived,
            hiddenFromWeb = hiddenAddress,
            messageLength = sms.message.length,
        )?.let { skip ->
            Log.d(TAG, skip.code)
            return
        }

        val signingSecret = prefs.webhookSecret
        scope.launch {
            // The opaque-conversation hide needs the thread -> cloud id mapping.
            // The repository takes a prefs fast path when nothing is hidden, so
            // the common case never touches Room; off the caller thread anyway.
            if (WebVisibilityRepository.get(context).isHiddenThread(sms.threadId)) {
                Log.d(TAG, WebhookDispatchPolicy.Skip.HIDDEN_FROM_WEB.code)
                return@launch
            }
            // 3) Fixed-window burst cap. Drop (do not queue): the receiver is not
            //    a durable transport, and 60+ inbound SMS in one minute is abnormal.
            if (!rateLimiter.tryAcquire(System.currentTimeMillis())) {
                Log.d(TAG, WebhookDispatchPolicy.Skip.RATE_LIMITED.code)
                return@launch
            }
            // archived=false: an archived thread never reaches post() — the flag
            // is carried on the wire for additive forward-compatibility.
            post(webhookUrl, WebhookPayload.build(sms, archived = false).toString(), signingSecret, "sms")
        }
    }

    /**
     * One outgoing SMS the radio accepted, whoever wrote it: typed in the app, picked from a
     * suggestion, a notification reply, scheduled, or sent from the web/gateway. All of them end in
     * [com.autonomousone.messages.sms.SmsStatusReceiver], which is the only caller.
     *
     * Same gates, URL, secret and best-effort semantics as [sendLocalWebhook]. [timestamp] is the
     * provider DATE, so a repeated callback is recognised as a replay by the receiver.
     */
    fun sendSentWebhook(
        context: Context,
        recipient: String,
        message: String,
        timestamp: Long,
        threadId: Long,
        status: String,
    ) {
        // A linked tablet sends nothing of its own anywhere on the gateway's behalf.
        if (CompanionState.get(context).isCompanion) return
        val prefs = GatewayPreferences(context)
        val webhookUrl = prefs.webhookUrl.trim()
        val skip = WebhookDispatchPolicy.configurationSkip(
            hasConsentAndEnabled =
                GatewayAccessPolicy.canTransmit(prefs.hasGatewayConsent, prefs.isEnabled),
            webhookUrl = webhookUrl,
        ) ?: WebhookDispatchPolicy.eventSkip(
            archived = ArchiveRepository(context).isArchived(threadId),
            hiddenFromWeb = MessagingPreferences(context).isHiddenFromWebAddress(recipient),
            messageLength = message.length,
        )
        if (skip != null) {
            Log.d(TAG, skip.code)
            return
        }
        // Received messages of a blocked number never leave the phone; neither do replies to it.
        if (message.isBlank() || BlocklistRepository.isBlocked(context, recipient)) return

        val signingSecret = prefs.webhookSecret
        scope.launch {
            if (WebVisibilityRepository.get(context).isHiddenThread(threadId)) {
                Log.d(TAG, WebhookDispatchPolicy.Skip.HIDDEN_FROM_WEB.code)
                return@launch
            }
            if (!sentRateLimiter.tryAcquire(System.currentTimeMillis())) {
                Log.d(TAG, WebhookDispatchPolicy.Skip.RATE_LIMITED.code)
                return@launch
            }
            val body = WebhookPayload.buildSent(recipient, message, timestamp, threadId, status).toString()
            post(webhookUrl, body, signingSecret, "sms_sent")
        }
    }

    /**
     * v0.48 HIDE-FROM-WEB visibility event.
     *
     * Called ONLY after the local decision and its control event were durably
     * written (see [WebVisibilityRepository.setHidden]); this POST is the
     * best-effort notification that lets GOD AI delete its web copy
     * (conversation_hidden) or clear the phone's hidden record
     * (conversation_shown). Same configured URL, secret and HMAC headers as
     * sms_received; no retry queue, no new foreground service. Code-only logs.
     */
    fun sendVisibilityWebhook(context: Context, address: String, hidden: Boolean) {
        // A linked tablet sends nothing of its own anywhere on the gateway's behalf.
        if (CompanionState.get(context).isCompanion) return
        val prefs = GatewayPreferences(context)
        val webhookUrl = prefs.webhookUrl.trim()

        WebhookDispatchPolicy.configurationSkip(
            hasConsentAndEnabled =
                GatewayAccessPolicy.canTransmit(prefs.hasGatewayConsent, prefs.isEnabled),
            webhookUrl = webhookUrl,
        )?.let { skip ->
            Log.d(TAG, skip.code)
            return
        }
        // A blank address cannot identify one conversation: never send it.
        if (!WebhookDispatchPolicy.visibilityAddressUsable(address)) {
            Log.d(TAG, "webhook_skipped_visibility_no_address")
            return
        }
        if (!rateLimiter.tryAcquire(System.currentTimeMillis())) {
            Log.d(TAG, WebhookDispatchPolicy.Skip.RATE_LIMITED.code)
            return
        }
        val signingSecret = prefs.webhookSecret
        val kind = if (hidden) "visibility_hidden" else "visibility_shown"
        scope.launch {
            val body = WebhookPayload.buildVisibility(
                phone = address.trim(),
                hidden = hidden,
                timestamp = System.currentTimeMillis(),
            ).toString()
            post(webhookUrl, body, signingSecret, kind)
        }
    }

    private fun post(webhookUrl: String, body: String, signingSecret: String, kind: String) {
        try {
            val conn = (URL(webhookUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty(
                    "User-Agent",
                    "Android-SMS-Gateway/${com.autonomousone.messages.BuildConfig.APP_VERSION}"
                )
                connectTimeout = 8_000
                readTimeout = 8_000
                doOutput = true
            }
            if (signingSecret.isNotBlank()) {
                // HMAC-SHA256 over "<timestamp>.<body>" so receivers can verify
                // authenticity and reject replayed payloads. Unchanged v1 contract.
                val timestamp = System.currentTimeMillis().toString()
                conn.setRequestProperty("X-Timestamp", timestamp)
                conn.setRequestProperty("X-Signature", hmacSha256(signingSecret, "$timestamp.$body"))
            }
            conn.outputStream.use { os -> os.write(body.toByteArray(Charsets.UTF_8)) }
            // Code-only: no URL, body, phone number or secret in logcat.
            Log.d(TAG, "webhook_delivered kind=$kind http=${conn.responseCode}")
            conn.disconnect()
        } catch (e: Exception) {
            // Code-only: no URL, body or phone number in logcat.
            Log.e(TAG, "webhook_dispatch_failed kind=$kind error=${e.javaClass.simpleName}")
        }
    }

    /** HMAC-SHA256 of [data] keyed with [secret], hex-encoded. */
    private fun hmacSha256(secret: String, data: String): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
