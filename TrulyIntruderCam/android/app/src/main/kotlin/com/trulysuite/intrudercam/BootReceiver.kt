package com.trulysuite.intrudercam

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * After a reboot, if protection was on. Up to Android 13 it is turned back
 * on here. Android 14+ refuses a camera foreground service started from
 * BOOT_COMPLETED, so there the phone is told plainly instead (2026-12-13,
 * for Google Play: it used to fail silently): "Protection is off since the
 * restart", a tap opening the app, which turns it back on.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED
        ) {
            return
        }
        val on = context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE)
            .getBoolean(Prefs.ENABLED, false)
        if (!on) return
        if (Build.VERSION.SDK_INT >= 34) {
            if (action == Intent.ACTION_BOOT_COMPLETED) tellOff(context)
            return
        }
        try {
            CaptureService.start(context, enable = false)
        } catch (_: Exception) {
            tellOff(context)
        }
    }

    private fun tellOff(context: Context) {
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            mgr.createNotificationChannel(
                NotificationChannel(CHANNEL, "After a restart", NotificationManager.IMPORTANCE_DEFAULT)
                    .apply { description = "Says when protection needs the app opened again." },
            )
        }
        val open = PendingIntent.getActivity(
            context, 1, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            android.app.Notification.Builder(context, CHANNEL)
        } else {
            @Suppress("DEPRECATION") android.app.Notification.Builder(context)
        }
        val n = builder
            .setContentTitle("Protection is off since the restart")
            .setContentText("Open Intruder Cam by Truly Suite to turn it back on.")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            mgr.notify(NOTIF_ID, n)
        } catch (_: SecurityException) {
            // No notification permission: nothing more to do.
        }
    }

    private companion object {
        const val CHANNEL = "intruder_restart"
        const val NOTIF_ID = 7302
    }
}
