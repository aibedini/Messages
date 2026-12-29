package com.autonomousone.messages.companion.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.notify.PhoneMessageNotifier

/** Every 15 minutes while linked, for when the service is not running or missed something. */
class PhoneLinkWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (!CompanionState.get(applicationContext).isLinked) {
            // Left over from a link that ended with the process.
            PhoneMessageNotifier(applicationContext).cancelAll()
            PhoneLink.stop(applicationContext)
            return Result.success()
        }
        PhoneLink.startService(applicationContext)
        PhoneLinkCoordinator.get(applicationContext).run("worker")
        return Result.success()
    }
}
