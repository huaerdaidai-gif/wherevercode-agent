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
import java.util.concurrent.atomic.AtomicLong

/** Pure, unit-testable clamping/sizing rules for the capture tools. */
object ScreenCaptureLogic {
    /** Hard cap on the Base64-encoded payload (NO_WRAP), in bytes. */
    const val MAX_BASE64_BYTES = 8 * 1024 * 1024
    /** Hard cap for a screenshot PNG before Base64 (~5.6 MiB encoded). */
    const val MAX_SCREENSHOT_PNG_BYTES = 4 * 1024 * 1024
    const val MAX_SCREENSHOT_DOWNSAMPLES = 3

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

    fun recordingFileName(nowMs: Long, uniqueSuffix: String = ""): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US)
            .format(Date(nowMs))
        val suffix = uniqueSuffix.filter { it.isLetterOrDigit() || it == '-' }
        return if (suffix.isEmpty()) "screen-$stamp.mp4"
            else "screen-$stamp-$suffix.mp4"
    }

    fun screenshotFitsCap(pngBytes: Int): Boolean =
        pngBytes in 1..MAX_SCREENSHOT_PNG_BYTES

    /** Bounded downsampling: retry only while over cap and attempts remain. */
    fun shouldDownsampleScreenshot(pngBytes: Int, attemptsDone: Int): Boolean =
        pngBytes > MAX_SCREENSHOT_PNG_BYTES &&
            attemptsDone < MAX_SCREENSHOT_DOWNSAMPLES

    fun downsampledSize(width: Int, height: Int): Pair<Int, Int> =
        even((width * 7 / 10).coerceAtLeast(2)) to
            even((height * 7 / 10).coerceAtLeast(2))

    /**
     * NO_WRAP Base64 length for [sizeBytes] raw bytes: 4 per 3-byte group.
     * Overflow-safe: saturates at [Long.MAX_VALUE] instead of wrapping,
     * so huge sizes can never be misjudged as fitting the cap.
     */
    fun base64EncodedBytes(sizeBytes: Long): Long {
        if (sizeBytes <= 0L) return 0L
        val groups = sizeBytes / 3L + if (sizeBytes % 3L == 0L) 0L else 1L
        return if (groups > Long.MAX_VALUE / 4L) Long.MAX_VALUE else groups * 4L
    }

    fun shouldIncludeBase64(requested: Boolean, sizeBytes: Long): Boolean =
        requested && sizeBytes >= 1L &&
            base64EncodedBytes(sizeBytes) <= MAX_BASE64_BYTES.toLong()

    /** Elapsed recording time; never negative on clock skew. */
    fun recordingElapsedMs(startedAtMs: Long, nowMs: Long): Long =
        if (startedAtMs <= 0L) 0L else (nowMs - startedAtMs).coerceAtLeast(0L)

    /** Time left before the auto-stop cap; 0 once the cap is hit. */
    fun recordingRemainingMs(
        startedAtMs: Long,
        maxDurationMs: Long,
        nowMs: Long,
    ): Long = if (maxDurationMs <= 0L) 0L else
        (maxDurationMs - recordingElapsedMs(startedAtMs, nowMs))
            .coerceAtLeast(0L)
}

/**
 * Android 14+ allows only one VirtualDisplay per MediaProjection.
 * This slot decides create-vs-reuse so screenshot/record sequences
 * share the single display and only switch its surface.
 */
class VirtualDisplaySlot {
    enum class Action { CREATE, REUSE }
    private var created = false
    fun action(): Action = if (created) Action.REUSE else Action.CREATE
    fun markCreated() { created = true }
    fun isCreated(): Boolean = created
    /** Returns true when a display existed and must be released. */
    fun reset(): Boolean { val had = created; created = false; return had }
}

/**
 * Gate between starting the mediaProjection foreground service and
 * calling getMediaProjection(): projection creation is allowed only
 * after the service reports startForeground() succeeded, exactly
 * once per consent, and never after failure/timeout.
 */
class ServiceReadyGate {
    private var token = 0
    private var waitingToken = 0
    fun begin(): Int { token += 1; waitingToken = token; return token }
    fun onServiceReady(t: Int, success: Boolean): Boolean {
        if (t != waitingToken) return false
        waitingToken = 0
        return success
    }
    /** True when [t] was still waiting and has now timed out. */
    fun onTimeout(t: Int): Boolean {
        if (t != waitingToken) return false
        waitingToken = 0
        return true
    }
    fun isWaiting(): Boolean = waitingToken != 0
}

/** What a system MediaProjection stop must clean up. */
object CaptureCleanupLogic {
    data class Plan(
        val stopRecorder: Boolean,
        val releaseDisplay: Boolean,
        val clearProjection: Boolean,
        val stopService: Boolean,
    )
    fun onSystemStop(recording: Boolean, displayCreated: Boolean): Plan =
        Plan(recording, displayCreated, true, true)
}

/**
 * MediaProjection screenshot + screen recording for the screen leg.
 *
 * Consent is a system dialog: the first capture action launches
 * [ScreenCaptureConsentActivity] and returns
 * `screen_capture_consent_required`; once the human grants it, the
 * projection is held here (created only after the mediaProjection
 * foreground service confirms startForeground(), as Android 14+
 * requires) and capture actions run against it. One VirtualDisplay
 * is created per projection and reused across screenshot/record by
 * switching its surface. The projection is dropped on system stop
 * (recording/display/state cleaned up together), on
 * `screen_capture_release`, or when display creation is refused,
 * in which case consent is requested again.
 * Nothing here bypasses the system consent or a PIN lock: a locked
 * device captures the lock screen, exactly as the system shows it.
 */
object ScreenCaptureManager {
    private val lock = Any()
    private var projection: MediaProjection? = null
    private var consentRequestedAtMs: Long = 0L
    private var recorder: MediaRecorder? = null
    /** The single VirtualDisplay for the current projection (Android
     *  14+ allows only one); screenshot/record switch its surface. */
    private var sharedDisplay: VirtualDisplay? = null
    private val displaySlot = VirtualDisplaySlot()
    private val serviceGate = ServiceReadyGate()
    private var captureInFlight = false
    private var recordFile: File? = null
    private var recordStartedAtMs: Long = 0L
    private var recordMaxDurationMs: Long = 0L
    private var lastRecordingFile: String? = null
    private var lastRecordingError: String? = null
    private var lastRecordingBytes: Long = 0L
    private var lastRecordingDurationMs: Long = 0L
    private var lastRecordingValid: Boolean = false
    private val fileCounter = AtomicLong(0L)
    private val mainHandler = Handler(Looper.getMainLooper())

    fun statusJson(): JSONObject = synchronized(lock) {
        val now = System.currentTimeMillis()
        JSONObject()
            .put("consent_granted", projection != null)
            .put("display_created", displaySlot.isCreated())
            .put("recording", recorder != null)
            .put("recording_file", recordFile?.absolutePath ?: JSONObject.NULL)
            .put("recording_started_at_ms",
                if (recorder != null) recordStartedAtMs else JSONObject.NULL)
            .put("recording_elapsed_ms",
                if (recorder != null) ScreenCaptureLogic
                    .recordingElapsedMs(recordStartedAtMs, now)
                else JSONObject.NULL)
            .put("recording_max_duration_ms",
                if (recorder != null) recordMaxDurationMs else JSONObject.NULL)
            .put("recording_remaining_ms",
                if (recorder != null) ScreenCaptureLogic
                    .recordingRemainingMs(
                        recordStartedAtMs, recordMaxDurationMs, now)
                else JSONObject.NULL)
            .put("last_recording_file", lastRecordingFile ?: JSONObject.NULL)
            .put("last_recording_bytes",
                if (lastRecordingFile != null) lastRecordingBytes
                else JSONObject.NULL)
            .put("last_recording_duration_ms",
                if (lastRecordingFile != null) lastRecordingDurationMs
                else JSONObject.NULL)
            .put("last_recording_valid",
                if (lastRecordingFile != null) lastRecordingValid
                else JSONObject.NULL)
            .put("last_recording_error", lastRecordingError ?: JSONObject.NULL)
    }

    internal fun onConsentGranted(context: Context, resultCode: Int, data: Intent) {
        // Android 14+: getMediaProjection() must wait until the
        // mediaProjection FGS has actually run startForeground();
        // startForegroundService() returning is not that signal.
        val token = synchronized(lock) { serviceGate.begin() }
        ScreenCaptureService.start(context) { ready ->
            val mayCreate = synchronized(lock) {
                serviceGate.onServiceReady(token, ready)
            }
            if (mayCreate) {
                createProjection(context, resultCode, data)
            } else if (!ready) {
                synchronized(lock) { consentRequestedAtMs = 0L }
                if (synchronized(lock) { projection == null }) {
                    ScreenCaptureService.stop(context)
                }
            }
        }
        mainHandler.postDelayed({
            val timedOut = synchronized(lock) { serviceGate.onTimeout(token) }
            if (timedOut) {
                synchronized(lock) { consentRequestedAtMs = 0L }
                if (synchronized(lock) { projection == null }) {
                    ScreenCaptureService.stop(context)
                }
            }
        }, 5_000L)
    }

    private fun createProjection(context: Context, resultCode: Int, data: Intent) {
        val manager = context.getSystemService(MediaProjectionManager::class.java)
        val created = try {
            manager.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            null
        }
        if (created == null) {
            synchronized(lock) { consentRequestedAtMs = 0L }
            if (synchronized(lock) { projection == null }) {
                ScreenCaptureService.stop(context)
            }
            return
        }
        created.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() = onProjectionStopped(context, created)
        }, mainHandler)
        val old = synchronized(lock) {
            if (recorder != null) recordStopLocked(false)
            releaseSharedDisplayLocked()
            val previous = projection
            projection = created
            consentRequestedAtMs = 0L
            previous
        }
        try { old?.stop() } catch (_: Exception) {}
    }

    /** System revoked/stopped the projection: stop any recording,
     *  release the shared display and clear all capture state so
     *  status never keeps reporting recording=true. */
    private fun onProjectionStopped(context: Context, stopped: MediaProjection) {
        val plan = synchronized(lock) {
            if (projection !== stopped) return
            val p = CaptureCleanupLogic.onSystemStop(
                recording = recorder != null,
                displayCreated = displaySlot.isCreated())
            if (p.stopRecorder) recordStopLocked(false)
            if (p.releaseDisplay) releaseSharedDisplayLocked()
            if (p.clearProjection) projection = null
            consentRequestedAtMs = 0L
            p
        }
        if (plan.stopService) ScreenCaptureService.stop(context)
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

    /**
     * Create the projection's only VirtualDisplay on first use, then
     * reuse it (resize + setSurface) for every later screenshot or
     * recording. Creating a second display per projection fails on
     * Android 14+.
     */
    private fun ensureDisplay(
        proj: MediaProjection,
        width: Int,
        height: Int,
        densityDpi: Int,
        surface: android.view.Surface,
        handler: Handler,
    ): VirtualDisplay = synchronized(lock) {
        val existing = sharedDisplay
        if (existing != null &&
            displaySlot.action() == VirtualDisplaySlot.Action.REUSE) {
            try {
                existing.resize(width, height, densityDpi)
                existing.setSurface(surface)
                return@synchronized existing
            } catch (e: Exception) {
                releaseSharedDisplayLocked()
                throw e
            }
        }
        val created = proj.createVirtualDisplay(
            "wherevercode-capture", width, height, densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface, null, handler)
            ?: throw IllegalStateException("createVirtualDisplay returned null")
        sharedDisplay = created
        displaySlot.markCreated()
        created
    }

    private fun detachSurface(display: VirtualDisplay?) {
        if (display == null) return
        synchronized(lock) {
            if (sharedDisplay === display) {
                try { display.setSurface(null) } catch (_: Exception) {}
            }
        }
    }

    /** Caller must hold [lock]. */
    private fun releaseSharedDisplayLocked() {
        val display = sharedDisplay
        sharedDisplay = null
        if (displaySlot.reset()) {
            try { display?.setSurface(null) } catch (_: Exception) {}
            try { display?.release() } catch (_: Exception) {}
        }
    }

    fun screenshot(context: Context, maxDimension: Int): JSONObject {
        val proj = requireProjection(context) ?: return consentRequired()
        synchronized(lock) {
            if (recorder != null || captureInFlight) {
                return JSONObject()
                    .put("error", "screen_capture_busy")
                    .put("message", "正在录屏或截图，先等当前动作完成")
            }
            captureInFlight = true
        }
        try {
            return screenshotLocked(context, proj, maxDimension)
        } finally {
            synchronized(lock) { captureInFlight = false }
        }
    }

    private fun screenshotLocked(
        context: Context,
        proj: MediaProjection,
        maxDimension: Int,
    ): JSONObject {
        val (rawW, rawH) = displaySize(context)
        val (width, height) = ScreenCaptureLogic.scaledSize(
            rawW, rawH, ScreenCaptureLogic.clampMaxDimension(maxDimension))
        val thread = HandlerThread("screen-capture").apply { start() }
        val reader = ImageReader.newInstance(
            width, height, PixelFormat.RGBA_8888, 2)
        var display: VirtualDisplay? = null
        var displayPhase = true
        try {
            val latch = CountDownLatch(1)
            reader.setOnImageAvailableListener(
                { latch.countDown() }, Handler(thread.looper))
            display = ensureDisplay(
                proj, width, height,
                context.resources.displayMetrics.densityDpi,
                reader.surface, Handler(thread.looper))
            displayPhase = false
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
                return encodeScreenshot(context, bitmap)
            } finally {
                image.close()
            }
        } catch (e: Exception) {
            if (!displayPhase) {
                return JSONObject()
                    .put("error", "screen_screenshot_failed")
                    .put("message", "截图失败（${e.message}）")
            }
            // Display creation refused (stopped/single-use projection):
            // drop it and ask for fresh consent.
            dropProjection(context)
            requireProjection(context)
            return JSONObject()
                .put("error", "screen_capture_consent_required")
                .put("message",
                    "录屏授权已失效（${e.message}），已重新弹出系统授权，请允许后重试")
        } finally {
            detachSurface(display)
            reader.close()
            thread.quitSafely()
        }
    }

    /** PNG with a hard byte cap: bounded downsampling retries, then
     *  an explicit too-large error with the file path, never an
     *  unbounded Base64 payload. */
    private fun encodeScreenshot(context: Context, source: Bitmap): JSONObject {
        var bitmap = source
        var attempts = 0
        while (true) {
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            val bytes = out.toByteArray()
            if (ScreenCaptureLogic.screenshotFitsCap(bytes.size)) {
                return JSONObject()
                    .put("format", "png")
                    .put("width", bitmap.width)
                    .put("height", bitmap.height)
                    .put("bytes", bytes.size)
                    .put("max_bytes", ScreenCaptureLogic.MAX_SCREENSHOT_PNG_BYTES)
                    .put("downsampled", attempts > 0)
                    .put("png_base64",
                        Base64.encodeToString(bytes, Base64.NO_WRAP))
            }
            if (!ScreenCaptureLogic.shouldDownsampleScreenshot(
                    bytes.size, attempts)) {
                val dir = File(
                    context.getExternalFilesDir(null) ?: context.filesDir,
                    "screen-screenshots").apply { mkdirs() }
                val file = uniqueFile(dir, "png")
                file.writeBytes(bytes)
                return JSONObject()
                    .put("error", "screen_screenshot_too_large")
                    .put("message",
                        "截图 PNG ${bytes.size} 字节超过上限 " +
                            "${ScreenCaptureLogic.MAX_SCREENSHOT_PNG_BYTES}，" +
                            "已降采样 $attempts 次仍超限，只回文件路径")
                    .put("file", file.absolutePath)
                    .put("bytes", bytes.size)
                    .put("max_bytes", ScreenCaptureLogic.MAX_SCREENSHOT_PNG_BYTES)
                    .put("width", bitmap.width)
                    .put("height", bitmap.height)
            }
            val (nextW, nextH) = ScreenCaptureLogic.downsampledSize(
                bitmap.width, bitmap.height)
            bitmap = Bitmap.createScaledBitmap(bitmap, nextW, nextH, true)
            attempts += 1
        }
    }

    /** Reserve a fresh file (CREATE_NEW semantics) so same-second
     *  recordings/screenshots never overwrite an existing file. */
    private fun uniqueFile(dir: File, extension: String): File {
        repeat(100) {
            val suffix = fileCounter.incrementAndGet().toString() + "-" +
                (System.nanoTime() and 0xFFFF).toString(16)
            val name = if (extension == "mp4") {
                ScreenCaptureLogic.recordingFileName(
                    System.currentTimeMillis(), suffix)
            } else {
                "screen-" + SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US)
                    .format(Date()) + "-" + suffix + "." + extension
            }
            val file = File(dir, name)
            if (file.createNewFile()) return file
        }
        throw IllegalStateException("cannot allocate unique capture file")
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
            if (captureInFlight) {
                return JSONObject()
                    .put("error", "screen_capture_busy")
                    .put("message", "正在截图，等截图完成再录屏")
            }
            captureInFlight = true
        }
        try {
            return recordStartLocked(context, proj, maxDimension, fps, maxDurationMs)
        } finally {
            synchronized(lock) { captureInFlight = false }
        }
    }

    private fun recordStartLocked(
        context: Context,
        proj: MediaProjection,
        maxDimension: Int,
        fps: Int,
        maxDurationMs: Long,
    ): JSONObject {
        val (rawW, rawH) = displaySize(context)
        val (width, height) = ScreenCaptureLogic.scaledSize(
            rawW, rawH, ScreenCaptureLogic.clampMaxDimension(maxDimension))
        val frameRate = ScreenCaptureLogic.clampFps(fps)
        val duration = ScreenCaptureLogic.clampDurationMs(maxDurationMs)
        val dir = File(
            context.getExternalFilesDir(null) ?: context.filesDir,
            "screen-recordings").apply { mkdirs() }
        val file = uniqueFile(dir, "mp4")
        val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION") MediaRecorder()
        }
        var display: VirtualDisplay? = null
        var displayPhase = false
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
            displayPhase = true
            display = ensureDisplay(
                proj, width, height,
                context.resources.displayMetrics.densityDpi,
                rec.surface, mainHandler)
            displayPhase = false
            rec.start()
        } catch (e: Exception) {
            detachSurface(display)
            try { rec.release() } catch (_: Exception) {}
            try { file.delete() } catch (_: Exception) {}
            if (displayPhase) {
                dropProjection(context)
                requireProjection(context)
                return JSONObject()
                    .put("error", "screen_capture_consent_required")
                    .put("message",
                        "录屏授权已失效（${e.message}），已重新弹出系统授权，请允许后重试")
            }
            return JSONObject()
                .put("error", "screen_record_start_failed")
                .put("message", "录屏启动失败（${e.message}）")
        }
        synchronized(lock) {
            recorder = rec
            recordFile = file
            recordStartedAtMs = System.currentTimeMillis()
            recordMaxDurationMs = duration
            lastRecordingError = null
        }
        // Hard cap: auto-stop so a forgotten recording cannot run on.
        mainHandler.postDelayed({
            synchronized(lock) {
                if (recorder === rec) recordStopLocked(false)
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
        synchronized(lock) { recordStopLocked(includeBase64) }

    /** Caller must hold [lock]. Detaches (never releases) the shared
     *  display so a later screenshot/record reuses it. */
    private fun recordStopLocked(includeBase64: Boolean): JSONObject {
        val rec = recorder ?: return JSONObject()
            .put("error", "screen_record_not_running")
            .put("message", "当前没有在录屏")
        val file = recordFile
        val startedAt = recordStartedAtMs
        var stopError: String? = null
        try {
            rec.stop()
        } catch (e: Exception) {
            // Stopping too early / system stop can leave an invalid
            // file; report it instead of pretending it is good.
            stopError = e.message ?: e.javaClass.simpleName
        }
        try { rec.release() } catch (_: Exception) {}
        try { sharedDisplay?.setSurface(null) } catch (_: Exception) {}
        recorder = null
        recordFile = null
        recordStartedAtMs = 0L
        recordMaxDurationMs = 0L
        val size = file?.length() ?: 0L
        val invalid = stopError != null || size <= 0L
        val durationMs = ScreenCaptureLogic
            .recordingElapsedMs(startedAt, System.currentTimeMillis())
        lastRecordingFile = file?.absolutePath
        lastRecordingBytes = size
        lastRecordingDurationMs = durationMs
        lastRecordingValid = !invalid
        lastRecordingError = when {
            stopError != null -> "screen_record_invalid: $stopError"
            size <= 0L -> "screen_record_invalid: empty file"
            else -> null
        }
        val result = JSONObject()
            .put("recording", false)
            .put("file", file?.absolutePath ?: JSONObject.NULL)
            .put("bytes", size)
            .put("duration_ms", durationMs)
            .put("format", "mp4")
            .put("valid", !invalid)
        if (invalid) {
            result.put("error", "screen_record_invalid")
            result.put("stop_error", stopError ?: "empty file")
        }
        if (!invalid && file != null &&
            ScreenCaptureLogic.shouldIncludeBase64(includeBase64, size)) {
            result.put("mp4_base64", Base64.encodeToString(
                file.readBytes(), Base64.NO_WRAP))
        } else if (includeBase64) {
            result.put("base64_omitted",
                "文件无效、为空或 Base64 编码后超过 ${ScreenCaptureLogic.MAX_BASE64_BYTES} 字节，只回路径")
        }
        return result
    }

    fun release(context: Context): JSONObject {
        dropProjection(context)
        return JSONObject().put("released", true)
    }

    private fun dropProjection(context: Context) {
        val old = synchronized(lock) {
            if (recorder != null) recordStopLocked(false)
            releaseSharedDisplayLocked()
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
 *  while a projection is held on Android 14+. [start] reports back
 *  only after startForeground() has actually succeeded (or failed),
 *  so callers never race getMediaProjection() against it. */
class ScreenCaptureService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        return try {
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
            drainReadyCallbacks(true)
            START_STICKY
        } catch (e: Exception) {
            drainReadyCallbacks(false)
            stopSelf()
            START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        drainReadyCallbacks(false)
        super.onDestroy()
    }

    companion object {
        private const val NOTIFICATION_ID = 4102
        private val readyCallbacks = mutableListOf<(Boolean) -> Unit>()

        fun start(context: Context, onReady: ((Boolean) -> Unit)? = null) {
            if (onReady != null) {
                synchronized(readyCallbacks) { readyCallbacks.add(onReady) }
            }
            try {
                val intent = Intent(context, ScreenCaptureService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                if (onReady != null) {
                    synchronized(readyCallbacks) { readyCallbacks.remove(onReady) }
                    onReady(false)
                }
            }
        }

        private fun drainReadyCallbacks(success: Boolean) {
            val callbacks = synchronized(readyCallbacks) {
                val copy = readyCallbacks.toList()
                readyCallbacks.clear()
                copy
            }
            callbacks.forEach { try { it(success) } catch (_: Exception) {} }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScreenCaptureService::class.java))
        }
    }
}
