package com.autonomousone.messages

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.ExistingWorkPolicy
import com.autonomousone.messages.classification.SpamHeuristicRescan
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.CompanionUnlinker
import com.autonomousone.messages.companion.LinkStatus
import com.autonomousone.messages.companion.send.OutboxWorker
import com.autonomousone.messages.companion.sync.PhoneLink
import com.autonomousone.messages.diagnostics.DebugFrameMetrics
import com.autonomousone.messages.diagnostics.DebugStrictMode
import com.autonomousone.messages.diagnostics.DiagnosticsPreferences
import com.autonomousone.messages.diagnostics.MainThreadStallWatchdog
import com.autonomousone.messages.diagnostics.ProcessExitDiagnostics
import com.autonomousone.messages.diagnostics.StallWatchdogGate
import com.autonomousone.messages.utils.DiagnosticLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * App-owned process hooks.
 *
 * Global crash context: coroutine jobs inside ViewModels are guarded, but a
 * crash can still come from the provider callbacks, notification actions, or
 * third-party receivers. Without a handler the process dies and logcat
 * rotates past it before anyone looks — the user just sees "the app closed".
 * We LOG the full context and delegate to the previous default handler so
 * the platform still produces its standard tombstone/ANR trail. Never
 * swallow: a dead process with a written log beats a dead process blind.
 */
class MessagesApp : Application() {

    /**
     * App-lifetime scope for the Phase 14-18 diagnostics. IO only: none of the
     * startup diagnostic work may run on the main thread, and none of it is
     * allowed to delay [onCreate].
     */
    private val diagnosticsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        Holders.init(this)
        // First: it publishes the link flag that the gateway and sync guards read.
        if (CompanionState.get(this).status.value == LinkStatus.UNLINKING) {
            diagnosticsScope.launch { runCatching { CompanionUnlinker.get(this@MessagesApp).resume() } }
        }
        // A message saved just before a process death may have no work queued for it.
        if (CompanionState.get(this).isLinked) {
            OutboxWorker.enqueue(this, ExistingWorkPolicy.KEEP)
        }
        DiagnosticLog.initialize(this)
        // Starts the link's service and worker while linked, also one made later in this process.
        diagnosticsScope.launch { PhoneLink.follow(this@MessagesApp) }
        com.autonomousone.messages.evechat.EveChatSession.get(this).install()
        com.autonomousone.messages.sms.SmsCallHoldWorker.resumeIfNeeded(this)
        // Phase 2 observability: missing runtime permissions and Doze-style
        // battery restrictions are the two most common "works in code, silent
        // on device" causes for the SMS pipeline. Log both at process start.
        logMissingRuntimePermissions()
        logSigningIdentity()
        maybeWarnBatteryRestriction()
        // FIX 2: an install that enrolled its agent identity but never
        // completed a real browser approve would otherwise never produce the
        // encrypted cloud history the PWA needs. Fire the idempotent backfill
        // once at startup (throttled to 7 days) so the history is waiting in
        // the outbox when the user finally links a browser.
        maybeTriggerStartupCloudBackfill()
        maybeReclassifyForSpamHeuristicUpgrade()
        scheduleSmartCategoryBackfill()
        scheduleOutboxCleanup()
        scheduleInboundPersistRetry()
        reconcileMissedMessages()
        installDiagnostics()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                // getRunningTasks only returns our own stack since API 21 and
                // Activity callbacks don't reach here cheaply — keep the
                // line honest: thread name + full trace. The ViewModels'
                // crashGuard logs carry the structured fields (threadId,
                // page, syncState); this one is the last-resort net.
                Log.e("CRASH_GUARD", "Uncaught on '${thread.name}'", error)
                DiagnosticLog.e("CRASH", "uncaught exception", error, mapOf("thread" to thread.name))
                DiagnosticLog.flush(1_500)
            } catch (_: Throwable) {
                // Logging must never mask the original crash.
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /**
     * FIX 2 startup trigger (enrolled but never linked / long-idle installs).
     * Runs at most once per 7 days. The actual crawl is idempotent and
     * executes on the coordinator's IO scope; this call only enqueues it.
     * Log tags match the FIX 2 logcat grep: `backfill_triggered_after_*`.
     */
    private fun maybeTriggerStartupCloudBackfill() {
        if (CompanionState.get(this).isCompanion) return
        try {
            val prefs = com.autonomousone.messages.gateway.GatewayPreferences(this)
            if (!prefs.identityRegistered) {
                Log.d("SYNC_COORD", "startup cloud backfill skipped — identity not enrolled")
                return
            }
            val now = System.currentTimeMillis()
            val last = prefs.lastCloudBackfillRunAt
            if (last != 0L && now - last < 7L * 24 * 60 * 60 * 1000) {
                Log.d("SYNC_COORD", "startup cloud backfill skipped — ran ${now - last} ms ago")
                return
            }
            prefs.lastCloudBackfillRunAt = now
            Log.i("SYNC_COORD", "backfill_triggered_after_startup deviceId=app-start")
            com.autonomousone.messages.data.TelephonySyncCoordinator.get(this)
                .requestCloudBackfillForLinkedDevice("app-start")
        } catch (e: Throwable) {
            Log.w("SYNC_COORD", "startup cloud backfill schedule failed", e)
        }
    }

    /**
     * FEATURE 12 — Smart Categories history backfill.
     *
     * IDEMPOTENT and non-blocking: unique WorkManager work with KEEP policy, so
     * every app start collapses into the already-pending sweep instead of
     * stacking duplicates. The worker itself runs one bounded keyset batch per
     * wake-up and persists its cursor, so nothing here touches the 360K-message
     * history synchronously, and an interrupted sweep resumes exactly where it
     * stopped.
     */
    /**
     * ACKED retention (mission §19/§36) — the `gmweb-outbox-cleanup` worker.
     *
     * IDEMPOTENT and non-blocking, like the backfill above: unique PERIODIC work with a KEEP
     * policy, so every app start and every boot collapses into the one already-scheduled job
     * rather than restarting its interval. WorkManager persists it, so a reboot does not lose it.
     *
     * Best-effort: a scheduling failure must never stop the app starting. Failing to schedule
     * cleanup only means the outbox keeps its acknowledged rows, which is the safe direction.
     */
    private fun scheduleOutboxCleanup() {
        try {
            com.autonomousone.messages.sync.OutboxCleanupScheduler.ensureScheduled(this)
            Log.i(
                "OUTBOX_CLEANUP",
                "outbox retention scheduled (acknowledged rows, 48h window)"
            )
        } catch (e: Throwable) {
            Log.w("OUTBOX_CLEANUP", "outbox cleanup could not be scheduled", e)
        }
    }

    /**
     * Inbound messages held because they could not be written (mission §16).
     *
     * The receiver asks for a pass as soon as it holds one; this sweep is the insurance. An enqueue can
     * fail, and a message held by a receiver is exactly the case where relying on a single opportunistic
     * call would be worst — so the same work is also guaranteed to run periodically.
     *
     * IDEMPOTENT and non-blocking, in the same shape as the outbox cleanup above: unique PERIODIC work
     * with KEEP, so every app start and every boot collapses into the one scheduled job.
     */
    private fun scheduleInboundPersistRetry() {
        try {
            com.autonomousone.messages.receiver.PendingInboundWorker.ensureScheduled(this)
        } catch (e: Throwable) {
            Log.w("INBOUND_RETRY", "inbound persist retry could not be scheduled", e)
        }
    }

    /**
     * Mirror → outbox reconciliation (mission §34).
     *
     * THE SAFETY NET for Blocker 1's silent sibling: realtime callbacks are not sufficient for
     * correctness. A message that arrived while the process was dead left no trace at all — no
     * outbox row, nothing logged. This compares the recent mirror window against the outbox and
     * enqueues anything with no durable event, so a missed notification becomes a recoverable
     * event instead of a message that silently never reaches GMweb.
     *
     * Bounded (48 h window, 500 rows) and idempotent: a second run finds nothing. Off the main
     * thread, and best-effort — reconciliation failing must never stop the app starting.
     */
    private fun reconcileMissedMessages() {
        if (CompanionState.get(this).isCompanion) return
        diagnosticsScope.launch {
            try {
                val result = com.autonomousone.messages.data.TelephonySyncCoordinator
                    .get(this@MessagesApp)
                    .reconcileMissingEvents()
                if (result.foundGap) {
                    Log.w(
                        "SYNC_RECONCILE",
                        "recovered ${result.recovered} event(s) that had no durable record " +
                            "(examined ${result.examined})"
                    )
                    com.autonomousone.messages.gateway.health.GatewayLog.record(
                        severity = com.autonomousone.messages.gateway.health.GatewayLogSeverity.WARNING,
                        subsystem = com.autonomousone.messages.gateway.health.GatewayLogSubsystem.SYNC_UPLOAD,
                        code = "RECONCILE_RECOVERED",
                        title = "Recovered missed messages",
                        detail = "${result.recovered} of ${result.examined} recent message(s) " +
                            "had no durable event"
                    )
                } else {
                    Log.i(
                        "SYNC_RECONCILE",
                        "no gaps in ${result.examined} recent message(s)"
                    )
                }
            } catch (e: Throwable) {
                Log.w("SYNC_RECONCILE", "mirror → outbox reconciliation failed", e)
            }
        }
    }

    private fun scheduleSmartCategoryBackfill() {
        try {
            com.autonomousone.messages.classification.ClassificationBackfillWorker
                .enqueue(this)
            Log.i(
                "CATEGORY",
                "smart-category backfill scheduled (bounded, checkpointed, resumable)"
            )
        } catch (e: Throwable) {
            // Classification is best-effort: a scheduling failure must never
            // stop the app from starting or from receiving messages.
            Log.w("CATEGORY", "smart-category backfill could not be scheduled", e)
        }
    }

    /**
     * MSG-GA-002 — one-time reclassification after the local spam heuristic changes.
     *
     * A heuristic upgrade can move existing conversations the old version called PROMOTION into
     * Spam, but the classification tables are DERIVED data produced by the algorithm version that
     * was installed when each message arrived. [SpamHeuristicRescan] clears those projections and
     * re-enqueues the checkpointed backfill once per algorithm version; it touches no provider
     * messages, spam flags, blocks or AI grants.
     *
     * Non-blocking: [SpamHeuristicRescan.startOnAppStart] only launches work on [diagnosticsScope]
     * (IO). Best-effort: a scheduling failure must never delay or stop the app starting.
     */
    private fun maybeReclassifyForSpamHeuristicUpgrade() {
        try {
            SpamHeuristicRescan.startOnAppStart(this, diagnosticsScope)
        } catch (e: Throwable) {
            Log.w("SPAM_RESCAN", "spam heuristic upgrade rescan could not be scheduled", e)
        }
    }

    /**
     * Phases 14-18. Each component has exactly one entry point and none of
     * them blocks startup:
     *
     *  - [DebugStrictMode.install]          DEBUG-only, log-only StrictMode thread policy;
     *  - [MainThreadStallWatchdog.install]  background probe thread, 2 s / 5 s thresholds — DEBUG
     *                                       builds or an explicitly enabled developer option only
     *                                       (it used to run on every user's phone, four probes a
     *                                       second, all day);
     *  - [DebugFrameMetrics.install]        DEBUG-only bounded FrameMetrics counters;
     *  - [ProcessExitDiagnostics.install]   API 30+, async historical exit-reason import.
     *
     * Called after DiagnosticLog.initialize so every component can persist
     * through the existing redacting log.
     */
    private fun installDiagnostics() {
        DebugStrictMode.install()
        // Stage 1.3: a foreground gateway service keeps this process alive, so an unconditional
        // watchdog was 345 600 main-looper probes a day for a diagnostic that no user can act on.
        // ProcessExitDiagnostics (ANR exit reasons) is untouched and keeps the post-hoc evidence.
        if (
            StallWatchdogGate.shouldInstall(
                isDebugBuild = BuildConfig.DEBUG,
                preferenceEnabled = DiagnosticsPreferences(this).stallWatchdogEnabled
            )
        ) {
            MainThreadStallWatchdog.install()
        }
        DebugFrameMetrics.install(this)
        ProcessExitDiagnostics.install(this, diagnosticsScope)
    }

    /**
     * Record WHICH KEY signed this install.
     *
     * Android refuses to update an app across a signing key change, and the installer reports that
     * as the unhelpful "App not installed". It happens when a CI debug artifact (signed with the
     * debug key) is installed on a phone and the next release APK (signed with the release key) is
     * installed over it. Naming the fingerprint here turns that into a one-line answer instead of a
     * guessing game: compare `sha256` with the release fingerprint below.
     */
    private fun logSigningIdentity() {
        try {
            val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                    .signingInfo?.apkContentsSigners
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
                    .signatures
            }
            val bytes = signatures?.firstOrNull()?.toByteArray() ?: return
            val sha256 = java.security.MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }
            val isRelease = sha256 == RELEASE_SIGNING_SHA256
            DiagnosticLog.event("APP_SIGNING", "sha256=$sha256 release=$isRelease")
            if (!isRelease) {
                Log.w(
                    "APP_SIGNING",
                    "this install is NOT signed with the release key — a release APK cannot " +
                        "update it (Android reports 'App not installed'). Uninstall once, then " +
                        "install the release APK."
                )
            }
        } catch (_: Throwable) {
            // A signing check must never affect startup.
        }
    }

    /** Log any runtime-critical permission that is currently denied. */
    private fun logMissingRuntimePermissions() {
        val required = listOf(
            Manifest.permission.READ_SMS,
            Manifest.permission.RECEIVE_SMS,
            // The gateway cannot send a single SMS without this, and its absence used to be
            // invisible here while /ready still reported the device ready. Diagnostics must name
            // the permission that is actually missing.
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_CONTACTS,
        )
        for (permission in required) {
            if (ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED) {
                Log.w("Permissions", "missing_runtime_permission name=$permission")
            }
        }
    }

    /**
     * One-time battery-restriction warning. Doze kills background work (outbox
     * drain, command poll, observer callbacks); a whitelist keeps the gateway
     * alive. Logs at WARN and posts a single high-priority notification that
     * opens the platform's battery-unrestricted settings page.
     */
    private fun maybeWarnBatteryRestriction() {
        val pm = getSystemService(PowerManager::class.java)
        val whitelisted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pm.isIgnoringBatteryOptimizations(packageName)
        } else {
            true
        }
        if (whitelisted) {
            Log.i("BatteryOptimization", "app_whitelisted=true")
            return
        }
        Log.w("BatteryOptimization", "app_not_whitelisted — background sync may be killed")
        val prefs: SharedPreferences = getSharedPreferences("runtime_diagnostics", Context.MODE_PRIVATE)
        if (prefs.getBoolean("battery_prompt_shown", false)) return
        prefs.edit().putBoolean("battery_prompt_shown", true).apply()
        try {
            val channelId = "gmweb_battery"
            val nm = getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(channelId, "Background sync", NotificationManager.IMPORTANCE_HIGH)
                )
            }
            val settingsIntent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            val pi = PendingIntent.getActivity(
                this, 0, settingsIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            nm.notify(
                4201,
                NotificationCompat.Builder(this, channelId)
                    .setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setContentTitle("Allow background sync")
                    .setContentText("Open Settings → Battery → Unrestricted so incoming SMS reach the browser.")
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build()
            )
        } catch (e: Exception) {
            Log.w("BatteryOptimization", "battery prompt notification failed", e)
        }
    }

    private companion object {
        /**
         * SHA-256 of the certificate that signs every GitHub release APK
         * (`CN=Messages SMS Gateway, OU=AutonomousOne, O=AutonomousOne, C=IR`).
         * Public material: it identifies the key, it does not weaken it.
         */
        const val RELEASE_SIGNING_SHA256 =
            "fe0b6a00e119e3e57b3042c7f244cfde0414ffb2f15ed288c62e4b1115b9fe1b"
    }
}
