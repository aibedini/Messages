package com.autonomousone.messages.companion.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.autonomousone.messages.MainActivity
import com.autonomousone.messages.R
import com.autonomousone.messages.companion.CompanionBarrier
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.data.PhoneMirrorDatabase
import com.autonomousone.messages.messaging.SpamFilterSettings
import com.autonomousone.messages.navigation.AppLaunchIntent
import com.autonomousone.messages.utils.QuietHoursPreferences

/**
 * Notifications for the phone's messages, on their own channel and marked as from the phone.
 *
 * As the app's own SMS notifications: private on the lock screen and silent in quiet hours. There is
 * no reply action; the tap opens the thread behind the app lock.
 */
class PhoneMessageNotifier(context: Context) : PhoneNotificationSurface {
    private val context = context.applicationContext
    private val manager = this.context.getSystemService(NotificationManager::class.java)

    override fun shown(): Map<String, List<String>> = ours().associate {
        it.tag.removePrefix(TAG) to it.notification.extras.getStringArray(EXTRA_IDS)?.toList().orEmpty()
    }

    override fun post(notice: PhoneNotice) {
        if (!allowed()) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.phone_notif_channel), NotificationManager.IMPORTANCE_HIGH)
                .apply { description = context.getString(R.string.phone_notif_channel_desc) },
        )
        val from = context.getString(R.string.phone_notif_from_phone)
        val quiet = !notice.alert || QuietHoursPreferences(context).isInQuietWindow()
        val body = notice.lines.joinToString("\n") { it.body }
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(notice.title.ifBlank { from })
            .setContentText(notice.lines.lastOrNull()?.body.orEmpty())
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSubText(from)
            .setWhen(notice.lines.lastOrNull()?.dateMs ?: System.currentTimeMillis())
            .setShowWhen(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(if (quiet) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)
            .setDefaults(if (quiet) 0 else NotificationCompat.DEFAULT_ALL)
            .setSilent(quiet)
            .setOnlyAlertOnce(!notice.alert)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(lockScreenVersion(from))
            .setAutoCancel(true)
            .setContentIntent(tap(notice.conversationId))
            .addExtras(android.os.Bundle().apply {
                putStringArray(EXTRA_IDS, notice.lines.map { it.messageId }.toTypedArray())
            })
            .build()
        try {
            NotificationManagerCompat.from(context).notify(TAG + notice.conversationId, ID, notification)
        } catch (e: SecurityException) {
            // The permission was withdrawn just now.
        }
    }

    override fun cancel(conversationId: String) = manager.cancel(TAG + conversationId, ID)

    fun cancelAll() = ours().forEach { manager.cancel(it.tag, it.id) }

    private fun ours() = runCatching { manager.activeNotifications.filter { it.tag?.startsWith(TAG) == true } }
        .getOrDefault(emptyList())

    private fun allowed(): Boolean =
        (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED) && NotificationManagerCompat.from(context).areNotificationsEnabled()

    /** No sender and no text. */
    private fun lockScreenVersion(from: String): Notification = NotificationCompat.Builder(context, CHANNEL)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setContentTitle(context.getString(R.string.phone_notif_hidden_title))
        .setSubText(from)
        .build()

    private fun tap(conversationId: String): PendingIntent = PendingIntent.getActivity(
        context,
        conversationId.hashCode(),
        Intent(context, MainActivity::class.java).apply {
            action = AppLaunchIntent.ACTION_OPEN_PHONE_CONVERSATION
            data = "messages://phone/${Uri.encode(conversationId)}".toUri()
            putExtra(AppLaunchIntent.EXTRA_PHONE_CONVERSATION_ID, conversationId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    companion object {
        private const val CHANNEL = "phone_messages"
        private const val TAG = "phone:"
        private const val ID = 7301
        private const val EXTRA_IDS = "phone_message_ids"

        fun announcer(context: Context): PhoneAnnouncer {
            val app = context.applicationContext
            val dao = PhoneMirrorDatabase.get(app).dao()
            return PhoneAnnouncer(
                barrier = CompanionBarrier.get(app),
                store = dao,
                conversation = dao::conversation,
                surface = PhoneMessageNotifier(app),
                openConversation = { OpenPhoneThread.id },
                deviceId = { CompanionState.get(app).takeIf { it.isLinked }?.deviceId },
                spamPolicy = { SpamFilterSettings(app).policy() },
            )
        }
    }
}
