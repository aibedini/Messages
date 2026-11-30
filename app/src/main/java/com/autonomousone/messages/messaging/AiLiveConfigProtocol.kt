package com.autonomousone.messages.messaging

import org.json.JSONObject

/**
 * v0.49 — the live inbound webhook configuration GOD AI issues for this phone.
 *
 * The owner should never have to type the Gateway webhook URL/secret by hand: once the
 * Settings → GOD AI token is configured, the app fetches
 * GET <base>/api/v1/app/live-config (same scoped bearer as suggestions/probe) and stores
 * both values through the existing GatewayPreferences setters, so the secret stays
 * Keystore-encrypted exactly like a manually entered one.
 *
 * [toString] deliberately contains neither the URL nor the secret: a stray log line or crash
 * report must not be able to leak either (the secret is an HMAC key; the URL identifies the
 * receiver). Never render the secret in the UI either.
 */
data class AiLiveWebhookConfig(
    val webhookUrl: String,
    val webhookSecret: String
) {
    override fun toString(): String =
        "AiLiveWebhookConfig(url=" +
            (if (webhookUrl.isBlank()) "<unset>" else "<set>") +
            ", secret=" + (if (webhookSecret.isBlank()) "<unset>" else "<redacted>") + ")"
}

/**
 * What ONE provisioning pass may write, computed by the pure [AiLiveConfigProtocol.plan].
 *
 * [urlToWrite]/[secretToWrite] are only ever populated with a BLANK field's server value (or
 * left null when the stored value already equals the server's). A non-blank value that differs
 * from what the server returned is a MANUAL configuration: it is never overwritten and
 * [manualConflict] is set instead, so a hand-set receiver stays authoritative.
 */
data class AiLiveProvisionPlan(
    val urlToWrite: String?,
    val secretToWrite: String?,
    val manualConflict: Boolean
) {
    /** True when the plan actually changes stored state. */
    val hasWrites: Boolean get() = urlToWrite != null || secretToWrite != null

    override fun toString(): String =
        "AiLiveProvisionPlan(urlWrite=" + hasWrites + ", manualConflict=" + manualConflict + ")"
}

/**
 * Pure, Android-free rules for v0.49 live-webhook auto-provisioning (JVM-unit-tested):
 *
 * - [liveConfigUrl]: the GET route under the SAME user-typed base URL as suggestions/probe;
 * - [parse]: tolerant, fail-closed parse of the 200 body
 *   {"ok":true,"enabled":true,"webhook_url":"https://…","webhook_secret":"…"} — anything
 *   ambiguous/missing/disabled/non-HTTPS/blank-secret yields null, so the app keeps the current
 *   Gateway configuration rather than writing a value it cannot trust;
 * - [failureCode]: the quiet, non-secret error code for a status (class-only logging contract);
 * - [plan]: the idempotent "blank or already matching" provisioning rule described on
 *   [AiLiveProvisionPlan].
 *
 * The network call lives in [AiSuggestionsClient]; nothing in this file logs.
 */
object AiLiveConfigProtocol {

    private const val LIVE_CONFIG_PATH = "/api/v1/app/live-config"

    /** GET <base>/api/v1/app/live-config with the normal bearer token. */
    fun liveConfigUrl(baseUrl: String): String =
        AiSuggestionsProtocol.normalizeBaseUrl(baseUrl) + LIVE_CONFIG_PATH

    /**
     * Parses the provisioning response. Returns null (never throws) when:
     *  - the body is blank/malformed JSON,
     *  - the contract says ok/enabled is not true (server-side live sync disabled),
     *  - the webhook URL is missing or not a real https URL,
     *  - the HMAC secret is missing/blank.
     *
     * The secret is never logged here or anywhere else in the feature.
     */
    fun parse(body: String): AiLiveWebhookConfig? {
        if (body.isBlank()) return null
        return try {
            val root = JSONObject(body)
            if (!root.optBoolean("ok", false)) return null
            if (!root.optBoolean("enabled", false)) return null
            val webhookUrl = root.optString("webhook_url").trim()
            val secret = root.optString("webhook_secret").trim()
            if (!AiSuggestionsProtocol.isHttpsBaseUrl(webhookUrl)) return null
            if (secret.isBlank()) return null
            AiLiveWebhookConfig(webhookUrl = webhookUrl, webhookSecret = secret)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Failure code for a live-config HTTP status: null for 200 (success), "network" for a
     * transport failure (status 0) and "http_<status>" otherwise — the same class-only spelling
     * [AiSuggestionsClient] uses for the other routes.
     */
    fun failureCode(status: Int): String? = when {
        status == 200 -> null
        status <= 0 -> "network"
        else -> "http_" + status
    }

    /**
     * Idempotent provisioning decision, in ONE pure place:
     *
     * stored URL blank + secret blank -> write both;
     * stored URL matches + secret matches -> write nothing (already provisioned);
     * stored URL blank + secret matches -> write URL only;
     * stored URL matches + secret blank -> write secret only;
     * any other non-blank value -> manualConflict, write nothing.
     *
     * Treating a manual value as authoritative is deliberate: the owner may point the hook at a
     * different receiver, and the app must never silently replace it.
     */
    fun plan(
        storedWebhookUrl: String,
        storedWebhookSecret: String,
        server: AiLiveWebhookConfig
    ): AiLiveProvisionPlan {
        val url = storedWebhookUrl.trim()
        val secret = storedWebhookSecret
        val urlSet = url.isNotEmpty()
        val secretSet = secret.isNotBlank()
        val urlMatches = urlSet && url == server.webhookUrl
        val secretMatches = secretSet && secret == server.webhookSecret
        val manualConflict = (urlSet && !urlMatches) || (secretSet && !secretMatches)
        if (manualConflict) {
            return AiLiveProvisionPlan(urlToWrite = null, secretToWrite = null, manualConflict = true)
        }
        return AiLiveProvisionPlan(
            urlToWrite = if (urlSet) null else server.webhookUrl,
            secretToWrite = if (secretSet) null else server.webhookSecret,
            manualConflict = false
        )
    }
}
