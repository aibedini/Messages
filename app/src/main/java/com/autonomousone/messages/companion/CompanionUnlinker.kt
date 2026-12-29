package com.autonomousone.messages.companion

import android.content.Context
import com.autonomousone.messages.companion.ui.PhoneDrafts
import com.autonomousone.messages.companion.ui.PhoneSpaceStore
import com.autonomousone.messages.companion.crypto.AndroidCompanionKeys
import com.autonomousone.messages.companion.crypto.CompanionKeys
import com.autonomousone.messages.companion.data.PhoneMirrorDatabase
import com.autonomousone.messages.companion.net.CompanionApi
import com.autonomousone.messages.companion.notify.PhoneMessageNotifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Removes the link and everything of the phone's from this tablet. The tablet's own SMS live
 * elsewhere and are not touched.
 *
 * [LinkStatus.UNLINKING] is saved first and the link state goes last, so an interrupted unlink stays
 * an unlink and [resume] finishes it. The wipe holds [barrier], so no writer can follow it.
 */
class CompanionUnlinker(
    private val state: CompanionState,
    private val keys: CompanionKeys,
    private val barrier: CompanionBarrier,
    private val wipeMirror: suspend () -> Unit,
    private val api: (origin: String, token: () -> String?) -> CompanionApi,
) {
    private val mutex = Mutex()

    /**
     * @param deviceId the tablet id of the link to end; another link is left alone, so a late
     * revocation cannot wipe a newer one. Null means whatever is linked, for the user's own request.
     * @param notifyServer false when the server has already ended the link
     * ([com.autonomousone.messages.companion.net.ApiResult.Revoked]).
     */
    suspend fun unlink(deviceId: String?, notifyServer: Boolean = true) = mutex.withLock {
        end(deviceId, notifyServer)
    }

    /**
     * Finishes an unlink that a process death or a failed wipe interrupted; otherwise does nothing.
     * Run at app start and by each sync.
     */
    suspend fun resume() = mutex.withLock {
        // Decided under the lock: a link made since the caller looked must not be ended.
        if (state.status.value == LinkStatus.UNLINKING) end(null, notifyServer = true)
    }

    private suspend fun end(deviceId: String?, notifyServer: Boolean) = withContext(NonCancellable + Dispatchers.IO) {
        if (!state.isCompanion) return@withContext
        if (deviceId != null && state.deviceId != deviceId) return@withContext
        state.markUnlinking()
        barrier.cancelRunning()
        if (notifyServer) endServerSession()
        barrier.exclusive {
            wipeMirror()
            PhoneDrafts.clear()
            keys.wipe()
            state.clear()
        }
    }

    /** Best effort: unlinking must work offline. */
    private suspend fun endServerSession() {
        val origin = state.serverOrigin ?: return
        val token = state.token() ?: return
        runCatching { withTimeoutOrNull(SERVER_TIMEOUT_MS) { api(origin) { token }.unlink() } }
    }

    companion object {
        private const val SERVER_TIMEOUT_MS = 10_000L

        @Volatile private var instance: CompanionUnlinker? = null

        fun get(context: Context): CompanionUnlinker = instance ?: synchronized(this) {
            val app = context.applicationContext
            instance ?: CompanionUnlinker(
                state = CompanionState.get(app),
                keys = AndroidCompanionKeys.get(app),
                barrier = CompanionBarrier.get(app),
                // Under the barrier, so nothing is posted after this.
                wipeMirror = {
                    runCatching { PhoneMessageNotifier(app).cancelAll() }
                    PhoneSpaceStore.get(app).clear()
                    PhoneMirrorDatabase.get(app).erase()
                },
                api = { origin, token -> CompanionApi(origin, token) },
            ).also { instance = it }
        }
    }
}
