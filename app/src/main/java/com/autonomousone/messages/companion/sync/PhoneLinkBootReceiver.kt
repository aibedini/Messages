package com.autonomousone.messages.companion.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Brings the link back after a reboot or an app update, both of which the system lets start a
 * foreground service. Does nothing without a link. The gateway has its own receiver.
 */
class PhoneLinkBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            PhoneLink.start(context)
        }
    }
}
