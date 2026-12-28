package com.autonomousone.messages.companion.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import com.autonomousone.messages.MainActivity
import com.autonomousone.messages.R
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.CompanionUnlinker
import com.autonomousone.messages.companion.net.CompanionApi
import com.autonomousone.messages.navigation.AppLaunchIntent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Holds the one event stream of a linked tablet and runs the coordinator on its news. It holds no
 * wake lock, and stops as soon as the link ends.
 */
class PhoneLinkService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val host by lazy {
        PhoneLinkHost(
            status = CompanionState.get(this).status,
            scope = scope,
            show = ::show,
            stopSelf = { stopSelf(it) },
            runLink = ::runLink,
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        if (host.onStart(startId)) START_STICKY else START_NOT_STICKY

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun runLink(): Unit = coroutineScope {
        val state = CompanionState.get(this@PhoneLinkService)
        val deviceId = state.deviceId
        val origin = state.serverOrigin
        if (deviceId == null || origin == null) return@coroutineScope
        val news = Channel<Unit>(Channel.CONFLATED)
        val coordinator = PhoneLinkCoordinator.get(this@PhoneLinkService)
        val runs = launch { for (signal in news) coordinator.run("sse") }
        val api = CompanionApi(origin, state::token)
        SseClient(open = api::openSse, networkChanges = networkChanges(), elapsed = SystemClock::elapsedRealtime)
            .run { news.trySend(Unit) }
        // Only a revocation ends the client. Unlinking cancels this, so it must not be cut short.
        runs.cancel()
        withContext(NonCancellable) {
            runCatching { CompanionUnlinker.get(applicationContext).unlink(deviceId, notifyServer = false) }
        }
    }

    private fun networkChanges(): Flow<Unit> = callbackFlow {
        val manager = getSystemService(ConnectivityManager::class.java)
        var current: Network? = manager.activeNetwork
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (network != current) {
                    current = network
                    trySend(Unit)
                }
            }

            override fun onLost(network: Network) {
                current = null
            }
        }
        manager.registerDefaultNetworkCallback(callback)
        awaitClose { manager.unregisterNetworkCallback(callback) }
        // Without the callback the backoff alone reconnects.
    }.catch { }

    /** A started foreground service has to show itself, so the untyped form is tried too. */
    private fun show(): Boolean {
        val notification = notification()
        // The SDK check beside the policy's is for lint, which cannot see into it.
        val typed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            PhoneLinkStartPolicy.namesType(Build.VERSION.SDK_INT) && PhoneLinkStartPolicy.attempt {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING)
            }
        return typed || PhoneLinkStartPolicy.attempt { startForeground(NOTIFICATION_ID, notification) }
    }

    /** Says what is running and opens the link screen. It offers no action that would stop the link. */
    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.phone_link_channel), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) },
        )
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                action = AppLaunchIntent.ACTION_OPEN_PHONE_LINK
                data = "messages://phone-link".toUri()
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.phone_link_running_title))
            .setContentText(getString(R.string.phone_link_running_text))
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private companion object {
        const val CHANNEL = "phone_link"
        const val NOTIFICATION_ID = 7300
    }
}
