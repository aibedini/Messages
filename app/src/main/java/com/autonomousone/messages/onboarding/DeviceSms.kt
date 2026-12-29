package com.autonomousone.messages.onboarding

import android.content.Context
import android.content.pm.PackageManager
import android.telephony.TelephonyManager

/** Whether this device can hold the SMS role at all; a Wi-Fi or data-only tablet cannot. */
object DeviceSms {
    fun isCapable(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY) &&
            context.getSystemService(TelephonyManager::class.java)?.isSmsCapable == true
}
