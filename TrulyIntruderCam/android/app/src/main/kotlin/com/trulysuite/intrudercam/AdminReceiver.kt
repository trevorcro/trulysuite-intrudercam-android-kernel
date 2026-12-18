package com.trulysuite.intrudercam

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent

/**
 * The Device Administrator. The one thing it is here for: Android calls
 * [onPasswordFailed] on a wrong PIN / pattern / password at the lock screen,
 * and [onPasswordSucceeded] on a right one. A wrong try is handed to
 * CaptureService to record who is trying. It never locks the phone or touches
 * the PIN; its policy (res/xml/device_admin.xml) is only "watch-login".
 */
class AdminReceiver : DeviceAdminReceiver() {
    override fun onPasswordFailed(context: Context, intent: Intent) {
        super.onPasswordFailed(context, intent)
        val on = context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE)
        if (on.getBoolean(Prefs.ENABLED, false) && on.getBoolean(Prefs.ON_WRONG_PIN, true)) {
            CaptureService.capture(context, CaptureService.REASON_WRONG_PIN)
        }
    }

    override fun onDisabled(context: Context, intent: Intent) {
        super.onDisabled(context, intent)
    }
}
