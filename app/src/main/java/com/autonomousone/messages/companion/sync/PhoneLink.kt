package com.autonomousone.messages.companion.sync

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.LinkStatus
import com.autonomousone.messages.utils.DiagnosticLog
import java.util.concurrent.TimeUnit

/** Starts and stops what keeps a linked tablet up to date. Without a link it does nothing. */
object PhoneLink {
    private const val WORK = "phone-link"
    private const val PERIOD_MINUTES = 15L

    /** Schedules the worker and, where the system allows, starts the service. */
    fun start(context: Context) {
        if (!CompanionState.get(context).isLinked) return
        runCatching {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<PhoneLinkWorker>(PERIOD_MINUTES, TimeUnit.MINUTES)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .build(),
            )
        }
        startService(context)
    }

    fun startService(context: Context) {
        val started = PhoneLinkStartPolicy.attempt {
            ContextCompat.startForegroundService(context, Intent(context, PhoneLinkService::class.java))
        }
        if (!started) DiagnosticLog.event("PHONE_LINK", "service start refused; the worker carries on")
    }

    /**
     * Cancels the worker. The service ends itself when it sees the link end: stopping it from here
     * could overtake a pending start.
     */
    fun stop(context: Context) {
        runCatching { WorkManager.getInstance(context).cancelUniqueWork(WORK) }
    }

    /** Follows the link for the life of the process. */
    suspend fun follow(context: Context) {
        var linked = false
        CompanionState.get(context).status.collect { status ->
            when {
                status == LinkStatus.LINKED -> {
                    linked = true
                    start(context)
                }
                linked || status == LinkStatus.UNLINKING -> {
                    linked = false
                    stop(context)
                }
            }
        }
    }
}
