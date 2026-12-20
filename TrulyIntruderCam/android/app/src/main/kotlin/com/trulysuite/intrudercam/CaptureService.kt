package com.trulysuite.intrudercam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import androidx.core.app.ServiceCompat
import com.antonkarpenko.ffmpegkit.FFmpegKit
import com.antonkarpenko.ffmpegkit.ReturnCode
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The guard. While protection is on it runs as a foreground service (the
 * ongoing notice / green dot the user accepted) and listens for the phone
 * being unlocked (ACTION_USER_PRESENT, registered at runtime because an
 * unlock no longer reaches a manifest receiver in the background). On an
 * unlock — or, through AdminReceiver, a wrong PIN — it records a short
 * front-camera clip (Capturer) and burns the date and time into it with
 * FFmpeg's drawtext. Clips go to the app's private files/captures.
 */
class CaptureService : Service() {
    private val capturing = AtomicBoolean(false)
    private var unlockReceiver: BroadcastReceiver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        running = true
        startAsForeground()
        unlockReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_USER_PRESENT) {
                    val p = prefs()
                    if (p.getBoolean(Prefs.ENABLED, false) && p.getBoolean(Prefs.ON_UNLOCK, true)) {
                        triggerCapture(REASON_UNLOCK)
                    }
                }
            }
        }
        registerReceiver(unlockReceiver, IntentFilter(Intent.ACTION_USER_PRESENT))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        when (intent?.action) {
            ACTION_ENABLE -> prefs().edit().putBoolean(Prefs.ENABLED, true).apply()
            ACTION_CAPTURE -> triggerCapture(intent.getStringExtra(EXTRA_REASON) ?: REASON_UNLOCK)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        unlockReceiver?.let { runCatching { unregisterReceiver(it) } }
        unlockReceiver = null
        running = false
        instance = null
        super.onDestroy()
    }

    private fun prefs() = getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE)

    private fun startAsForeground() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // Low, not min, since 2026-12-13 (Google Play: an app that films
            // whoever holds the phone must not hide that it watches): silent,
            // but with its icon in the status bar and unfolded in the shade.
            // A channel's importance cannot be raised, so it has a new id and
            // the old, hidden one is deleted.
            mgr.deleteNotificationChannel(OLD_CHANNEL)
            val chan = NotificationChannel(
                CHANNEL, "Protection", NotificationManager.IMPORTANCE_LOW,
            ).apply { setShowBadge(false); description = "Shown while Intruder Cam by Truly Suite is watching." }
            mgr.createNotificationChannel(chan)
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif: Notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("Protection on")
            .setContentText("Watching for who unlocks this phone.")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, notif, type)
    }

    /** Records one clip unless one is already being taken. Runs off the main thread. */
    private fun triggerCapture(reason: String) {
        if (!capturing.compareAndSet(false, true)) return
        Thread {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "intrudercam:capture")
            wake.acquire(60_000L)
            try {
                recordAndStamp(reason)
            } catch (e: Exception) {
                android.util.Log.w(TAG, "capture failed: ${e.message}")
            } finally {
                if (wake.isHeld) wake.release()
                capturing.set(false)
            }
        }.start()
    }

    private fun recordAndStamp(reason: String) {
        val p = prefs()
        val lengthSec = p.getInt(Prefs.LENGTH, 10).coerceIn(3, 60)
        val front = p.getBoolean(Prefs.FRONT, true)

        val startedAt = Date()
        val raw = File(cacheDir, "raw_${System.currentTimeMillis()}.mp4")
        val ok = Capturer.record(this, raw, lengthSec * 1000L, front)
        if (!ok || !raw.exists() || raw.length() == 0L) {
            raw.delete()
            return
        }

        val dir = capturesDir(this)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(startedAt)
        val out = File(dir, "intruder_${stamp}_${reason}.mp4")
        val burned = burnTimestamp(raw, out, startedAt, reason)
        if (!burned) {
            // If the burn failed, keep the plain clip rather than lose it.
            raw.copyToOrNull(out)
        }
        raw.delete()
        prune(dir, p.getInt(Prefs.KEEP, 50).coerceIn(5, 500))
        // Auto-backup: copy the new clip to the phone's Downloads so it is
        // never lost to an uninstall (the user asked, 2026-11-24, after clips
        // were lost). Best effort; a failure never loses the private copy.
        if (out.exists()) exportToDownloads(this, out)
    }

    /** Draws two lines (label + date/time, and a ticking elapsed clock) into every frame. */
    private fun burnTimestamp(raw: File, out: File, startedAt: Date, reason: String): Boolean {
        val label = when (reason) {
            REASON_WRONG_PIN -> "WRONG PIN"
            REASON_TEST -> "TEST"
            else -> "UNLOCKED"
        }
        // Colons in the text would end a drawtext option, so the time uses
        // dots (17.45.03) to avoid any escaping.
        val when1 = SimpleDateFormat("yyyy-MM-dd  HH.mm.ss", Locale.US).format(startedAt)
        val font = systemFont()
        val fontOpt = if (font != null) "fontfile=$font:" else ""
        val common = "${fontOpt}fontcolor=white:box=1:boxcolor=black@0.55:boxborderw=10:shadowcolor=black:shadowx=1:shadowy=1"
        val line1 = "drawtext=${common}:fontsize=30:x=20:y=h-th-20:text='$label   $when1'"
        // A ticking +MM.SS so the clip cannot look like a single frozen frame.
        val line2 = "drawtext=${common}:fontsize=22:x=20:y=20:text='Intruder Cam by Truly Suite   +%{pts\\:hms}'"
        // mpeg4 is a built-in encoder (no x264/openh264 needed); good enough for
        // a short clip and plays back on Android.
        val cmd = "-y -i ${q(raw.absolutePath)} -vf \"$line1,$line2\" -c:v mpeg4 -q:v 5 -pix_fmt yuv420p -an -movflags +faststart ${q(out.absolutePath)}"
        return try {
            val session = FFmpegKit.execute(cmd)
            ReturnCode.isSuccess(session.returnCode) && out.exists() && out.length() > 0L
        } catch (e: Exception) {
            android.util.Log.w(TAG, "ffmpeg burn failed: ${e.message}")
            false
        }
    }

    private fun prune(dir: File, keep: Int) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".mp4") }?.sortedByDescending { it.lastModified() }
            ?: return
        files.drop(keep).forEach { it.delete() }
    }

    companion object {
        private const val TAG = "IntruderCam"
        private const val CHANNEL = "intruder_guard_shown"
        private const val OLD_CHANNEL = "intruder_guard"
        private const val NOTIF_ID = 7301
        const val ACTION_START = "com.trulysuite.intrudercam.START"
        const val ACTION_ENABLE = "com.trulysuite.intrudercam.ENABLE"
        const val ACTION_CAPTURE = "com.trulysuite.intrudercam.CAPTURE"
        const val EXTRA_REASON = "reason"
        const val REASON_UNLOCK = "unlock"
        const val REASON_WRONG_PIN = "wrongpin"
        const val REASON_TEST = "test"

        @Volatile var running = false
            private set
        @Volatile private var instance: CaptureService? = null

        fun capturesDir(context: Context): File =
            File(context.filesDir, "captures").apply { mkdirs() }

        /** The folder under the phone's Downloads where clips are backed up. */
        const val DOWNLOAD_FOLDER = "TrulyIntruderCam"

        /**
         * Copies [f] to the phone's public Downloads/TrulyIntruderCam (shared
         * storage, so it survives an uninstall and shows over USB), skipping
         * one already there. Returns true if it copied. Best effort.
         */
        fun exportToDownloads(context: Context, f: File): Boolean {
            if (!f.exists() || f.length() == 0L) return false
            val resolver = context.contentResolver
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val already = resolver.query(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        arrayOf(MediaStore.Downloads._ID),
                        "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                        arrayOf(f.name, "%$DOWNLOAD_FOLDER%"),
                        null,
                    )?.use { it.moveToFirst() } ?: false
                    if (already) return false
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, f.name)
                        put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
                        put(
                            MediaStore.Downloads.RELATIVE_PATH,
                            "${Environment.DIRECTORY_DOWNLOADS}/$DOWNLOAD_FOLDER",
                        )
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val uri = resolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values,
                    ) ?: return false
                    resolver.openOutputStream(uri)?.use { output ->
                        f.inputStream().use { it.copyTo(output) }
                    }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    true
                } else {
                    // Pre-Android 10: needs WRITE_EXTERNAL_STORAGE; best effort.
                    val dir = File(
                        Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS,
                        ),
                        DOWNLOAD_FOLDER,
                    ).apply { mkdirs() }
                    val dst = File(dir, f.name)
                    if (dst.exists() && dst.length() == f.length()) return false
                    f.inputStream().use { input -> dst.outputStream().use { input.copyTo(it) } }
                    true
                }
            } catch (e: Exception) {
                android.util.Log.w(TAG, "export ${f.name}: ${e.message}")
                false
            }
        }

        /** Copies every saved clip to Downloads; returns how many it copied. */
        fun exportAll(context: Context): Int {
            val clips = capturesDir(context)
                .listFiles { file -> file.isFile && file.name.endsWith(".mp4") }
                ?.sortedBy { it.name } ?: return 0
            return clips.count { exportToDownloads(context, it) }
        }

        /** Turns protection on. [enable] writes the on flag; boot restart passes false (already set). */
        fun start(context: Context, enable: Boolean) {
            if (enable) {
                context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE)
                    .edit().putBoolean(Prefs.ENABLED, true).apply()
            }
            val intent = Intent(context, CaptureService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            android.util.Log.w(TAG, "stop() called (protection turned off)", Throwable())
            context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(Prefs.ENABLED, false).apply()
            context.stopService(Intent(context, CaptureService::class.java))
        }

        /** Records now. Uses the running service if there is one, else starts it to capture. */
        fun capture(context: Context, reason: String) {
            val live = instance
            if (live != null) {
                live.triggerCapture(reason)
            } else {
                val intent = Intent(context, CaptureService::class.java)
                    .setAction(ACTION_CAPTURE).putExtra(EXTRA_REASON, reason)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
                else context.startService(intent)
            }
        }

        fun testCapture(context: Context) = capture(context, REASON_TEST)

        private fun systemFont(): String? = listOf(
            "/system/fonts/Roboto-Regular.ttf",
            "/system/fonts/DroidSans.ttf",
            "/system/fonts/NotoSans-Regular.ttf",
        ).firstOrNull { File(it).exists() }

        /** Quote a path for the FFmpegKit command parser. */
        internal fun q(path: String): String = "'" + path.replace("'", "\\'") + "'"
    }
}

private fun File.copyToOrNull(dest: File) {
    try {
        this.copyTo(dest, overwrite = true)
    } catch (_: Exception) {
    }
}
