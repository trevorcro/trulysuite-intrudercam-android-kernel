package com.trulysuite.intrudercam

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CameraCaptureSession
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Records one short clip from the front (or back) camera to [outFile], with no
 * preview on the screen, using camera2 + MediaRecorder. Blocking: it returns
 * only once the clip is written (or it has failed). No text is drawn here;
 * CaptureService burns the date and time in afterwards with FFmpeg.
 *
 * MediaRecorder gives its own input surface, so nothing has to be shown — the
 * camera feeds straight into the encoder. The camera is opened only for this
 * clip and let go at the end.
 */
object Capturer {
    private const val TAG = "IntruderCam"

    fun record(context: Context, outFile: File, lengthMs: Long, front: Boolean): Boolean {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = pickCamera(manager, front) ?: run {
            Log.w(TAG, "no ${if (front) "front" else "back"} camera")
            return false
        }
        val chars = manager.getCameraCharacteristics(cameraId)
        val size = pickSize(chars)
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0

        val thread = HandlerThread("intrudercam-cap").apply { start() }
        val handler = Handler(thread.looper)

        var recorder: MediaRecorder? = null
        var camera: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var started = false
        var success = false

        try {
            recorder = buildRecorder(context, outFile, size, front, sensorOrientation)
            recorder.prepare()
            val recorderSurface = recorder.surface

            val opened = CountDownLatch(1)
            val openError = arrayOf<String?>(null)
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) { camera = device; opened.countDown() }
                override fun onDisconnected(device: CameraDevice) { device.close(); openError[0] = "disconnected"; opened.countDown() }
                override fun onError(device: CameraDevice, error: Int) { device.close(); openError[0] = "error $error"; opened.countDown() }
            }, handler)
            if (!opened.await(5, TimeUnit.SECONDS) || camera == null || openError[0] != null) {
                Log.w(TAG, "camera open failed: ${openError[0]}")
                return false
            }

            val configured = CountDownLatch(1)
            val configError = arrayOf<String?>(null)
            @Suppress("DEPRECATION")
            camera!!.createCaptureSession(listOf(recorderSurface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) { session = s; configured.countDown() }
                override fun onConfigureFailed(s: CameraCaptureSession) { configError[0] = "configure failed"; configured.countDown() }
            }, handler)
            if (!configured.await(5, TimeUnit.SECONDS) || session == null || configError[0] != null) {
                Log.w(TAG, "session failed: ${configError[0]}")
                return false
            }

            val request = camera!!.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(recorderSurface)
                set(CaptureRequest.CONTROL_MODE, CameraMetadataAuto)
            }.build()
            session!!.setRepeatingRequest(request, null, handler)

            // Let auto-exposure settle, then record for the asked length.
            Thread.sleep(400)
            recorder.start()
            started = true
            Thread.sleep(lengthMs)

            success = true
        } catch (e: Exception) {
            Log.w(TAG, "record failed: ${e.message}")
        } finally {
            try { session?.stopRepeating() } catch (_: Exception) {}
            if (started) {
                try { recorder?.stop() } catch (e: Exception) { Log.w(TAG, "recorder stop: ${e.message}"); success = false }
            }
            try { recorder?.reset() } catch (_: Exception) {}
            try { recorder?.release() } catch (_: Exception) {}
            try { session?.close() } catch (_: Exception) {}
            try { camera?.close() } catch (_: Exception) {}
            thread.quitSafely()
        }
        return success && outFile.exists() && outFile.length() > 0L
    }

    private const val CameraMetadataAuto = CaptureRequest.CONTROL_MODE_AUTO

    private fun buildRecorder(
        context: Context, outFile: File, size: Size, front: Boolean, sensorOrientation: Int,
    ): MediaRecorder {
        // No audio: the clip is silent, so the app needs no microphone (the
        // user asked, 2026-11-23). A camera-only service also survives the
        // phone being locked better than one holding the mic.
        val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        r.setVideoSize(size.width, size.height)
        r.setVideoFrameRate(24)
        r.setVideoEncodingBitRate(4_000_000)
        // Phone assumed upright at an unlock. The sensor orientation is the
        // hint that gives an upright clip on the test device (front and back);
        // the earlier mirror-correction left the front clip upside down.
        r.setOrientationHint(sensorOrientation % 360)
        r.setOutputFile(outFile.absolutePath)
        return r
    }

    private fun pickCamera(manager: CameraManager, front: Boolean): String? {
        val want = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        for (id in manager.cameraIdList) {
            if (manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == want) return id
        }
        return manager.cameraIdList.firstOrNull()
    }

    /** A sensible recording size: 1280x720 when offered, else the largest at or below it, else the smallest. */
    private fun pickSize(chars: CameraCharacteristics): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(MediaRecorder::class.java)
            ?: map?.getOutputSizes(ImageFormat.YUV_420_888)
            ?: return Size(1280, 720)
        val target = 1280 * 720
        sizes.firstOrNull { it.width == 1280 && it.height == 720 }?.let { return it }
        val atOrBelow = sizes.filter { it.width.toLong() * it.height <= target }.maxByOrNull { it.width.toLong() * it.height }
        return atOrBelow ?: sizes.minByOrNull { it.width.toLong() * it.height } ?: Size(1280, 720)
    }
}
