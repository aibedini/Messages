package com.autonomousone.messages.companion.send

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.autonomousone.messages.companion.CompanionState
import java.util.concurrent.TimeUnit

/** Flushes the outbox once there is a network, and again with backoff while anything waits. */
class OutboxWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (!CompanionState.get(applicationContext).isLinked) return Result.success()
        return if (PhoneLineSender.get(applicationContext).flush()) Result.success() else Result.retry()
    }

    companion object {
        private const val NAME = "phone-outbox"
        private const val BACKOFF_S = 10L

        /**
         * A new message replaces the queued run, so it does not wait out an old backoff; stopping a
         * flush part way is safe.
         */
        fun enqueue(context: Context, policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE) {
            val request = OneTimeWorkRequestBuilder<OutboxWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_S, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, policy, request)
        }
    }
}
