package com.autonomousone.messages.companion.sync

import com.autonomousone.messages.companion.LinkStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * The life of the link's service, free of Android so the order of its calls can be tested.
 *
 * Only the service ends itself, after it has shown itself and with the latest start id: a stop from
 * outside, or one that overtakes a pending start, would crash the app.
 */
class PhoneLinkHost(
    private val status: StateFlow<LinkStatus>,
    private val scope: CoroutineScope,
    /** False when the service could not be put in the foreground. */
    private val show: () -> Boolean,
    private val stopSelf: (startId: Int) -> Unit,
    /** Runs while linked; returns when there is nothing more to do for this link. */
    private val runLink: suspend () -> Unit,
) {
    @Volatile private var latest = 0
    private var work: Job? = null

    /** True when the service should come back if it is killed. */
    fun onStart(startId: Int): Boolean {
        val shown = show()
        // Only now: until then the collector must not be able to stop with this start's id.
        latest = startId
        if (!shown || status.value != LinkStatus.LINKED) {
            stopSelf(startId)
            return false
        }
        if (work?.isActive != true) {
            work = scope.launch {
                status.collectLatest {
                    if (it == LinkStatus.LINKED) runLink()
                    stopSelf(latest)
                }
            }
        }
        return true
    }
}
