package wherevercode.agent.core.screenleg

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Pure, unit-testable clamping/sizing rules for the capture tools. */
object ScreenCaptureLogic {
    const val MAX_BASE64_BYTES = 8 * 1024 * 1024

    fun clampMaxDimension(value: Int): Int =
        if (value <= 0) 1280 else value.coerceIn(320, 2560)

    fun clampFps(value: Int): Int =
        if (value <= 0) 15 else value.coerceIn(5, 30)

    fun clampDurationMs(value: Long): Long =
        if (value <= 0) 30_000L else value.coerceIn(1_000L, 120_000L)

    /** Scale (w,h) so the long edge is at most [maxDimension]; keep even
     *  dimensions (H.264 requires them) and never upscale. */
    fun scaledSize(width: Int, height: Int, maxDimension: Int): Pair<Int, Int> {
        val w = width.coerceAtLeast(2)
        val h = height.coerceAtLeast(2)
        val longEdge = maxOf(w, h)
        if (longEdge <= maxDimension) return even(w) to even(h)
        val scale = maxDimension.toDouble() / longEdge.toDouble()
        return even((w * scale).toInt()) to even((h * scale).toInt())
    }

    private fun even(v: Int): Int = (v.coerceAtLeast(2) / 2) * 2

    fun recordingFileName(nowMs: Long): String =
        "screen-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
            .format(Date(nowMs)) + ".mp4"

    fun shouldIncludeBase64(requested: Boolean, sizeBytes: Long): Boolean =
        requested && sizeBytes in 1..MAX_BASE64_BYTES.toLong()
}

/**
 * MediaProjection screenshot + screen recording for the screen leg.
 *
 * Consent is a system dialog: the first capture action launches
 * [ScreenCaptureConsentActivity] and returns
 * `screen_capture_consent_required`; once the human grants it, the
 * projection is held here (with a mediaProjection foreground service
 * running, as Android 14+ requires) and capture actions run against
 * it. The projection is dropped on system stop, on
 * `screen_capture_release`, or when the platform refuses to reuse it
 * (single-use tokens), in which case consent is requested again.
 * Nothing here bypasses the system consent or a PIN lock: a locked
 * device captures the lock screen, exactly as the system shows it.
 */
object ScreenCaptureManager {
    private val lock = Any()
    private var projection: MediaProjection? = null
    private var consentRequestedAtMs: Long = 0L
    private var recorder: MediaRecorder? = null
    private var recordDisplay: VirtualDisplay? = null
    private var recordFile: File? = null
    private var recordStartedAtMs: Long = 0L
    private var recordMaxDurationMs: Long = 0L
    private val mainHandler = Handler(Looper.getMainLooper())

    fun statusJson(): JSONObject = synchronized(lock) {
        JSONObject()
            .put("consent_granted", projection != null)
            .put("recording", recorder != null)
            .put("recording_file", recordFile?.absolutePath ?: JSONObject.NULL)
            .put("recording_started_at_ms",
                if (recorder != null) recordStartedAtMs else JSONObject.NULL)
    }

    internal fun onConsentGranted(context: Context, resultCode: Int, data: Intent) {
        // Android 14+: the mediaProjection FGS must be running before
        // the projection is used to create a VirtualDisplay.
        ScreenCaptureService.start(context)
        val manager = context.getSystemService(MediaProjectionManager::class.java)
        val created = try {
            manager.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            null
        } ?: return
        created.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                val stillHeld = synchronized(lock) {
                    if (projection === created) projection = null
                    projection != null
                }
                if (!stillHeld) ScreenCaptureService.stop(context)
            }
        }, mainHandler)
        synchronized(lock) {
            projection?.stop()
            projection = created
            consentRequestedAtMs = 0L
        }
    }

    internal fun onConsentDenied() {
        synchronized(lock) { consentRequestedAtMs = 0L }
    }

    private fun requireProjection(context: Context): MediaProjection? {
        synchronized(lock) { projection?.let { return it } }
        val now = System.currentTimeMillis()
        val shouldLaunch = synchronized(lock) {
            if (now - consentRequestedAtMs < 10_000L) false
            else {
                consentRequestedAtMs = now
                true
            }
        }
        if (shouldLaunch) {
            context.startActivity(
                Intent(context, ScreenCaptureConsentActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        return null
    }

    private fun consentRequired(): JSONObject = JSONObject()
        .put("error", "screen_capture_consent_required")
        .put("message",
            "已弹出系统录屏授权，请在手机上点允许后重试本动作")

    private fun displaySize(context: Context): Pair<Int, Int> {
        val metrics = context.resources.displayMetrics
        return metrics.widthPixels.coerceAtLeast(2) to
            metrics.heightPixels.coerceAtLeast(2)
    }

    fun screenshot(context: Context, maxDimension: Int): JSONObject {
        val proj = requireProjection(context) ?: return consentRequired()
        synchronized(lock) {
            if (recorder != null) {
                return JSONObject()
                    .put("error", "screen_capture_busy")
                    .put("message", "正在录屏，先 screen_record_stop 再截图")
            }
        }
        val (rawW, rawH) = displaySize(context)
        val (width, height) = ScreenCaptureLogic.scaledSize(
            rawW, rawH, ScreenCaptureLogic.clampMaxDimension(maxDimension))
        val thread = HandlerThread("screen-capture").apply { start() }
        val reader = ImageReader.newInstance(
            width, height, PixelFormat.RGBA_8888, 2)
        var display: VirtualDisplay? = null
        try {
            val latch = CountDownLatch(1)
            reader.setOnImageAvailableListener(
                { latch.countDown() }, Handler(thread.looper))
            display = proj.createVirtualDisplay(
                "wherevercode-screenshot", width, height,
                context.resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface, null, Handler(thread.looper))
            if (!latch.await(3, TimeUnit.SECONDS)) {
                return JSONObject()
                    .put("error", "screen_screenshot_timeout")
                    .put("message", "3 秒内未收到屏幕帧")
            }
            val image = reader.acquireLatestImage()
                ?: return JSONObject()
                    .put("error", "screen_screenshot_empty")
                    .put("message", "未取得屏幕帧")
            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val rowPadding = plane.rowStride - plane.pixelStride * width
                val padded = Bitmap.createBitmap(
                    width + rowPadding / plane.pixelStride, height,
                    Bitmap.Config.ARGB_8888)
                padded.copyPixelsFromBuffer(buffer)
                val bitmap = if (rowPadding == 0) padded
                    else Bitmap.createBitmap(padded, 0, 0, width, height)
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                val bytes = out.toByteArray()
                return JSONObject()
                    .put("format", "png")
                    .put("width", width)
                    .put("height", height)
                    .put("bytes", bytes.size)
                    .put("png_base64",
                        Base64.encodeToString(bytes, Base64.NO_WRAP))
            } finally {
                image.close()
            }
        } catch (e: Exception) {
            // Single-use projection token (Android 14+) or a stopped
            // projection: drop it and ask for fresh consent.
            dropProjection(context)
            return JSONObject()
                .put("error", "screen_capture_consent_required")
                .put("message",
                    "录屏授权已失效（${e.message}），已重新弹出系统授权，请允许后重试")
                .also { requireProjection(context) }
        } finally {
            display?.release()
            reader.close()
            thread.quitSafely()
        }
    }

    fun recordStart(
        context: Context,
        maxDimension: Int,
        fps: Int,
        maxDurationMs: Long,
    ): JSONObject {
        val proj = requireProjection(context) ?: return consentRequired()
        synchronized(lock) {
            if (recorder != null) {
                return JSONObject()
                    .put("error", "screen_record_already_running")
                    .put("message", "已在录屏，先 screen_record_stop")
                    .put("recording_file",
                        recordFile?.absolutePath ?: JSONObject.NULL)
            }
        }
        val (rawW, rawH) = displaySize(context)
        val (width, height) = ScreenCaptureLogic.scaledSize(
            rawW, rawH, ScreenCaptureLogic.clampMaxDimension(maxDimension))
        val frameRate = ScreenCaptureLogic.clampFps(fps)
        val duration = ScreenCaptureLogic.clampDurationMs(maxDurationMs)
        val dir = File(
            context.getExternalFilesDir(null) ?: context.filesDir,
            "screen-recordings").apply { mkdirs() }
        val file = File(dir,
            ScreenCaptureLogic.recordingFileName(System.currentTimeMillis()))
        val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION") MediaRecorder()
        }
        var display: VirtualDisplay? = null
        try {
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            rec.setVideoSize(width, height)
            rec.setVideoFrameRate(frameRate)
            rec.setVideoEncodingBitRate(
                (width * height * frameRate / 4).coerceIn(500_000, 8_000_000))
            rec.setOutputFile(file.absolutePath)
            rec.prepare()
            display = proj.createVirtualDisplay(
                "wherevercode-record", width, height,
                context.resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                rec.surface, null, mainHandler)
            rec.start()
        } catch (e: Exception) {
            display?.release()
            try { rec.release() } catch (_: Exception) {}
            dropProjection(context)
            requireProjection(context)
            return JSONObject()
                .put("error", "screen_capture_consent_required")
                .put("message",
                    "录屏启动失败（${e.message}），已重新弹出系统授权，请允许后重试")
        }
        synchronized(lock) {
            recorder = rec
            recordDisplay = display
            recordFile = file
            recordStartedAtMs = System.currentTimeMillis()
            recordMaxDurationMs = duration
        }
        // Hard cap: auto-stop so a forgotten recording cannot run on.
        mainHandler.postDelayed({
            synchronized(lock) {
                if (recorder === rec) recordStopLocked(context, false)
            }
        }, duration)
        return JSONObject()
            .put("recording", true)
            .put("file", file.absolutePath)
            .put("width", width)
            .put("height", height)
            .put("fps", frameRate)
            .put("max_duration_ms", duration)
    }

    fun recordStop(context: Context, includeBase64: Boolean): JSONObject =
        synchronized(lock) { recordStopLocked(context, includeBase64) }

    private fun recordStopLocked(
        context: Context,
        includeBase64: Boolean,
    ): JSONObject {
        val rec = recorder ?: return JSONObject()
            .put("error", "screen_record_not_running")
            .put("message", "当前没有在录屏")
        val file = recordFile
        val startedAt = recordStartedAtMs
        var stopError: String? = null
        try {
            rec.stop()
        } catch (e: Exception) {
            // Stopping too early can leave an invalid file; report it
            // instead of pretending the recording is good.
            stopError = e.message
        }
        try { rec.release() } catch (_: Exception) {}
        recordDisplay?.release()
        recorder = null
        recordDisplay = null
        recordFile = null
        recordStartedAtMs = 0L
        recordMaxDurationMs = 0L
        val size = file?.length() ?: 0L
        val result = JSONObject()
            .put("recording", false)
            .put("file", file?.absolutePath ?: JSONObject.NULL)
            .put("bytes", size)
            .put("duration_ms",
                (System.currentTimeMillis() - startedAt).coerceAtLeast(0L))
            .put("format", "mp4")
        if (stopError != null) result.put("stop_error", stopError)
        if (file != null &&
            ScreenCaptureLogic.shouldIncludeBase64(includeBase64, size)) {
            result.put("mp4_base64", Base64.encodeToString(
                file.readBytes(), Base64.NO_WRAP))
        } else if (includeBase64) {
            result.put("base64_omitted",
                "文件为空或超过 ${ScreenCaptureLogic.MAX_BASE64_BYTES} 字节，只回路径")
        }
        return result
    }

    fun release(context: Context): JSONObject {
        synchronized(lock) {
            if (recorder != null) recordStopLocked(context, false)
        }
        dropProjection(context)
        return JSONObject().put("released", true)
    }

    private fun dropProjection(context: Context) {
        val old = synchronized(lock) {
            val p = projection
            projection = null
            consentRequestedAtMs = 0L
            p
        }
        try { old?.stop() } catch (_: Exception) {}
        ScreenCaptureService.stop(context)
    }
}

/** Transparent trampoline that shows the system MediaProjection
 *  consent dialog and hands the grant to [ScreenCaptureManager]. */
class ScreenCaptureConsentActivity : Activity() {
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        val manager = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST && resultCode == RESULT_OK && data != null) {
            ScreenCaptureManager.onConsentGranted(this, resultCode, data)
        } else {
            ScreenCaptureManager.onConsentDenied()
        }
        finish()
    }

    private companion object { const val REQUEST = 4101 }
}

/** Foreground service (mediaProjection type) that must be running
 *  while a projection is held on Android 14+. */
class ScreenCaptureService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val channelId = "screen-capture"
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(
            channelId, "屏幕截图录屏", NotificationManager.IMPORTANCE_LOW))
        val notification = Notification.Builder(this, channelId)
            .setContentTitle("WhereverCode 屏幕截图录屏已授权")
            .setContentText("录屏授权保持中，可在屏幕腿里释放")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_STICKY
    }

    companion object {
        private const val NOTIFICATION_ID = 4102

        fun start(context: Context) {
            val intent = Intent(context, ScreenCaptureService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScreenCaptureService::class.java))
        }
    }
}
