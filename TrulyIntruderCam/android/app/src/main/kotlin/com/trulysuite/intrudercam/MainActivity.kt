package com.trulysuite.intrudercam

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.NonNull
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import java.io.File

/**
 * Truly Intruder Cam's one method channel. The Dart UI uses it to turn
 * protection on and off, read and delete the clips, run a test capture, and
 * turn the Device Administrator (wrong-PIN catching) on and off. The capture
 * itself is all in CaptureService; this only starts it and reads the folder.
 */
class MainActivity : FlutterActivity() {
    private val channel = "trulysuite/intrudercam"

    override fun configureFlutterEngine(@NonNull flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, channel).setMethodCallHandler { call, result ->
            when (call.method) {
                "setOptions" -> {
                    val p = getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE).edit()
                    (call.argument<Int>("lengthSec"))?.let { p.putInt(Prefs.LENGTH, it) }
                    (call.argument<Boolean>("useFront"))?.let { p.putBoolean(Prefs.FRONT, it) }
                    (call.argument<Int>("keepN"))?.let { p.putInt(Prefs.KEEP, it) }
                    (call.argument<Boolean>("onUnlock"))?.let { p.putBoolean(Prefs.ON_UNLOCK, it) }
                    (call.argument<Boolean>("onWrongPin"))?.let { p.putBoolean(Prefs.ON_WRONG_PIN, it) }
                    p.apply()
                    result.success(true)
                }
                "start" -> { CaptureService.start(this, enable = true); result.success(true) }
                "ensure" -> { CaptureService.start(this, enable = false); result.success(true) }
                "stop" -> { CaptureService.stop(this); result.success(true) }
                "isRunning" -> result.success(CaptureService.running)
                "isEnabled" -> result.success(
                    getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE).getBoolean(Prefs.ENABLED, false),
                )
                "capturesDir" -> result.success(CaptureService.capturesDir(this).absolutePath)
                "testCapture" -> { CaptureService.testCapture(this); result.success(true) }
                "delete" -> {
                    val path = call.argument<String>("path")
                    if (path != null) {
                        for (end in listOf(".jpg", "_mid.jpg")) {
                            File(File(cacheDir, "thumbs"), File(path).nameWithoutExtension + end).delete()
                        }
                    }
                    result.success(path != null && File(path).delete())
                }
                // A clip's picture for the list (the user asked, 2026-11-28):
                // a frame a second in, kept as a small JPEG in the cache so
                // it is made once. Off the main thread.
                "thumbnail" -> {
                    val path = call.argument<String>("path")
                    // "middle": the frame halfway through (the Review tab,
                    // the user asked, 2026-12-11); else a second in.
                    val middle = call.argument<Boolean>("middle") == true
                    if (path == null) { result.success(null) } else {
                        Thread {
                            val out = thumbnail(File(path), middle)
                            runOnUiThread { result.success(out) }
                        }.start()
                    }
                }
                "isAdminActive" -> result.success(adminActive())
                "requestAdmin" -> { requestAdmin(); result.success(true) }
                "removeAdmin" -> { removeAdmin(); result.success(true) }
                // Copy every clip to the phone's public Downloads so it is
                // never lost to an uninstall and can be pulled off over USB
                // (the user asked, 2026-11-24, after clips were lost).
                "exportAll" -> result.success(CaptureService.exportAll(this))
                else -> result.notImplemented()
            }
        }
    }

    /** The cached thumbnail's path for [clip], made now if missing; null on failure. */
    private fun thumbnail(clip: File, middle: Boolean = false): String? {
        val dir = File(cacheDir, "thumbs").apply { mkdirs() }
        val out = File(dir, clip.nameWithoutExtension + (if (middle) "_mid" else "") + ".jpg")
        if (out.exists() && out.length() > 0) return out.absolutePath
        // The Review grid's tiles are a third of the screen: sharper.
        val w = if (middle) 400 else 240
        // The phone's own reader first; it gave nothing for the clips FFmpeg
        // writes (MPEG-4 Part 2) on the user's Moto (2026-12-11), so FFmpeg
        // itself takes the frame when it fails.
        return retrieverThumb(clip, middle, w, out) ?: ffmpegThumb(clip, middle, w, out)
    }

    private fun ffmpegThumb(clip: File, middle: Boolean, w: Int, out: File): String? {
        val lengthSec = try {
            val r = android.media.MediaMetadataRetriever()
            try {
                r.setDataSource(clip.absolutePath)
                (r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L) / 1000.0
            } finally { r.release() }
        } catch (_: Throwable) { 0.0 }
        val at = if (middle && lengthSec > 0) lengthSec / 2 else minOf(1.0, lengthSec / 2)
        val cmd = "-y -ss ${"%.2f".format(java.util.Locale.US, at)} -i ${CaptureService.q(clip.absolutePath)} " +
            "-frames:v 1 -vf scale=$w:-2 -q:v 4 ${CaptureService.q(out.absolutePath)}"
        return try {
            val session = com.antonkarpenko.ffmpegkit.FFmpegKit.execute(cmd)
            if (com.antonkarpenko.ffmpegkit.ReturnCode.isSuccess(session.returnCode) && out.exists() && out.length() > 0) {
                out.absolutePath
            } else {
                android.util.Log.w("IntruderThumb", "ffmpeg thumbnail of ${clip.name} failed: ${session.returnCode}")
                out.delete()
                null
            }
        } catch (e: Throwable) {
            android.util.Log.w("IntruderThumb", "ffmpeg thumbnail of ${clip.name} failed", e)
            null
        }
    }

    private fun retrieverThumb(clip: File, middle: Boolean, w: Int, out: File): String? {
        val r = android.media.MediaMetadataRetriever()
        return try {
            r.setDataSource(clip.absolutePath)
            val lengthMs = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val atUs = if (middle && lengthMs > 0) lengthMs * 1000L / 2 else 1_000_000L
            // The exact frame for the middle (a key frame could be the start).
            val frame = (if (middle) r.getFrameAtTime(atUs, android.media.MediaMetadataRetriever.OPTION_CLOSEST) else null)
                ?: r.getFrameAtTime(atUs, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: r.getFrameAtTime(atUs, android.media.MediaMetadataRetriever.OPTION_CLOSEST)
                ?: r.getFrameAtTime(0)
                ?: r.getFrameAtTime()
                ?: (if (android.os.Build.VERSION.SDK_INT >= 28) r.getFrameAtIndex(0) else null)
            if (frame == null) {
                android.util.Log.w("IntruderThumb", "no frame in ${clip.name}")
                return null
            }
            val h = (frame.height * w / frame.width.coerceAtLeast(1)).coerceAtLeast(1)
            val small = android.graphics.Bitmap.createScaledBitmap(frame, w, h, true)
            out.outputStream().use { small.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it) }
            out.absolutePath
        } catch (e: Throwable) {
            android.util.Log.w("IntruderThumb", "thumbnail of ${clip.name} failed", e)
            null
        } finally {
            try { r.release() } catch (_: Exception) {}
        }
    }

    private fun dpm() = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private fun adminComponent() = ComponentName(this, AdminReceiver::class.java)
    private fun adminActive() = dpm().isAdminActive(adminComponent())

    private fun requestAdmin() {
        val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent())
            putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "Intruder Cam by Truly Suite uses this only to notice a wrong PIN, pattern or password at the lock screen, so it can record who tried. It never locks your phone or changes your PIN.",
            )
        }
        startActivity(intent)
    }

    private fun removeAdmin() {
        if (adminActive()) {
            try {
                dpm().removeActiveAdmin(adminComponent())
            } catch (_: SecurityException) {
            }
        }
    }
}
