package com.autonomousone.messages.messaging

import android.content.Context
import com.autonomousone.messages.gateway.GatewayPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * UI-facing outcome of ONE background live-webhook auto-provisioning attempt (v0.49).
 *
 * The settings screen maps each value to ONE status line; nothing here is an error dialog and
 * nothing blocks the user. MANUAL_KEPT and UNAVAILABLE are quiet/neutral on purpose: the
 * suggestions feature keeps working, the live feed just keeps using the current configuration.
 */
enum class AiLiveSyncStatus {
    /** Server returned the URL/secret and the gateway is allowed + enabled to transmit. */
    SYNCED,

    /** URL/secret provisioned (or already correct), but gateway consent/enable is off. */
    GATEWAY_INACTIVE,

    /** A non-blank manual webhook value differs from the server; nothing was overwritten. */
    MANUAL_KEPT,

    /** The live-config route is unreachable/rejected/not configured server-side. */
    UNAVAILABLE,

    /** Settings → GOD AI is not configured (no request was made). */
    NOT_CONFIGURED
}

/**
 * v0.49: makes the live inbound feed work without the owner manually configuring
 * Gateway → Incoming SMS Webhook.
 *
 * One call = at most ONE GET /api/v1/app/live-config with the already-configured GOD AI bearer
 * (debounced by the Settings screen), then the pure [AiLiveConfigProtocol.plan] decides what may
 * be written. The write uses the existing [GatewayPreferences] setters, so the URL is stored in
 * clear (as today) and the HMAC secret is Keystore-encrypted by the existing fail-closed
 * SecureStore path.
 *
 * Deliberately does NOT touch user consent or gateway state: the live webhook transmission gate
 * still requires hasGatewayConsent + an enabled gateway (GatewayAccessPolicy.canTransmit in
 * WebhookEngine). When that gate is closed the caller shows the enable-gateway hint instead of
 * silently enabling anything.
 *
 * Never logs the URL or the secret; the underlying client logs a status code only.
 */
object AiLiveWebhookProvisioner {

    /**
     * Runs on [Dispatchers.IO] (Keystore decrypt for the stored secret + the HTTPS call).
     * Never throws: every failure folds into [AiLiveSyncStatus.UNAVAILABLE].
     */
    suspend fun ensureProvisioned(context: Context): AiLiveSyncStatus =
        withContext(Dispatchers.IO) {
            try {
                val appContext = context.applicationContext
                val aiPrefs = AiSuggestionsPreferences(appContext)
                // Only a fully usable GOD AI configuration may ask the server for the webhook
                // credentials (enabled + token + https). Nothing is sent otherwise.
                if (!aiPrefs.isConfigured) return@withContext AiLiveSyncStatus.NOT_CONFIGURED

                val server = AiSuggestionsClient.fetchLiveConfig(appContext).getOrNull()
                    ?: return@withContext AiLiveSyncStatus.UNAVAILABLE

                val gatewayPrefs = GatewayPreferences(appContext)
                val plan = AiLiveConfigProtocol.plan(
                    storedWebhookUrl = gatewayPrefs.webhookUrl,
                    storedWebhookSecret = gatewayPrefs.webhookSecret,
                    server = server
                )
                if (plan.manualConflict) return@withContext AiLiveSyncStatus.MANUAL_KEPT

                plan.urlToWrite?.let { gatewayPrefs.webhookUrl = it }
                plan.secretToWrite?.let { gatewayPrefs.webhookSecret = it }

                // User-facing honesty only: the actual gate is evaluated per event in
                // WebhookEngine. gatewayDesiredEnabled lets a just-started app report ready
                // while ConnectionSupervisor is still bringing the runtime flag up.
                val gatewayReady = gatewayPrefs.hasGatewayConsent &&
                    (gatewayPrefs.isEnabled || gatewayPrefs.gatewayDesiredEnabled)
                if (gatewayReady) AiLiveSyncStatus.SYNCED else AiLiveSyncStatus.GATEWAY_INACTIVE
            } catch (t: Throwable) {
                // Class name only: the exception message could echo the URL.
                android.util.Log.i(
                    "AI_LIVE_CONFIG",
                    "provision failed " + t.javaClass.simpleName
                )
                AiLiveSyncStatus.UNAVAILABLE
            }
        }
}
