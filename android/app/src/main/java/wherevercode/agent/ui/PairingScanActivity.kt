package wherevercode.agent.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 扫码配对：Camera2 后置摄像头预览 + ZXing core 解码二维码。
 * 解出文本后以 extra [EXTRA_PAIRING_TEXT] 回传并 finish；不做任何连接动作
 * （redeem 流程在 MainActivity 里统一走）。
 */
class PairingScanActivity : Activity() {

    private var cameraDevice: CameraDevice? = null
    private var imageReader: ImageReader? = null
    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private val finished = AtomicBoolean(false)
    private lateinit var previewSurfaceView: SurfaceView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        previewSurfaceView = SurfaceView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            )
        }
        layout.addView(previewSurfaceView)
        layout.addView(TextView(this).apply {
            text = intent.getStringExtra(EXTRA_HINT_TEXT)?.takeIf { it.isNotBlank() }
                ?: "将配对二维码对准取景框"
            setPadding(32, 24, 32, 24)
        })
        setContentView(layout)
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
        } else {
            startCameraWhenReady()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CAMERA) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCameraWhenReady()
            else finish()
        }
    }

    private fun startCameraWhenReady() {
        previewSurfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = openCamera(holder.surface)
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {}
        })
        if (previewSurfaceView.holder.surface.isValid) openCamera(previewSurfaceView.holder.surface)
    }

    private fun openCamera(previewSurface: Surface) {
        if (cameraDevice != null) return
        backgroundThread = HandlerThread("pairing-camera").also { it.start() }
        backgroundHandler = Handler(backgroundThread!!.looper)
        val manager = getSystemService(CameraManager::class.java) ?: return
        val cameraId = manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: manager.cameraIdList.firstOrNull() ?: return
        imageReader = ImageReader.newInstance(1280, 720, ImageFormat.YUV_420_888, 2).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    if (!finished.get()) decode(image)
                } finally {
                    image.close()
                }
            }, backgroundHandler)
        }
        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    val surfaces = listOf(previewSurface, imageReader!!.surface)
                    device.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(previewSurface)
                                addTarget(imageReader!!.surface)
                            }
                            session.setRepeatingRequest(request.build(), null, backgroundHandler)
                        }
                        override fun onConfigureFailed(session: CameraCaptureSession) {}
                    }, backgroundHandler)
                }
                override fun onDisconnected(device: CameraDevice) { device.close() }
                override fun onError(device: CameraDevice, error: Int) { device.close() }
            }, backgroundHandler)
        } catch (_: Exception) {
            finish()
        }
    }

    private fun decode(image: android.media.Image) {
        val plane = image.planes.firstOrNull() ?: return
        val buffer = plane.buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        // YUV_420_888 的 Y 平面可能带 rowStride 填充；ZXing 需要紧凑数据时
        // 按行裁剪 stride（stride == width 时整段即紧凑）。
        val width = image.width
        val height = image.height
        val compact = if (plane.rowStride == width) bytes else {
            val out = ByteArray(width * height)
            for (row in 0 until height) {
                System.arraycopy(bytes, row * plane.rowStride, out, row * width, width)
            }
            out
        }
        val source = PlanarYUVLuminanceSource(compact, width, height, 0, 0, width, height, false)
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        val text = runCatching { MultiFormatReader().decode(bitmap).text }.getOrNull() ?: return
        if (finished.compareAndSet(false, true)) {
            runOnUiThread {
                setResult(RESULT_OK, Intent().putExtra(EXTRA_PAIRING_TEXT, text))
                finish()
            }
        }
    }

    override fun onDestroy() {
        cameraDevice?.close()
        imageReader?.close()
        backgroundThread?.quitSafely()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PAIRING_TEXT: String = "pairing_text"
        const val EXTRA_HINT_TEXT: String = "hint_text"
        private const val REQUEST_CAMERA: Int = 4711
    }
}
