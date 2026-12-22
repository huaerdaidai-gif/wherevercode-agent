package wherevercode.agent.ui

import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout

/** 363: doubao/gemini seat WebView. Reports its window as visible
 *  so Chromium keeps the page visible after the Activity stops. */
class SeatWebView(context: Context) : WebView(context) {
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(View.VISIBLE)
    }
}

/** 363 fallback surface: a private virtual display keeps producing
 *  frames independently of the physical screen. */
class SeatOffscreenDisplay(private val activity: Activity) {
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var root: FrameLayout? = null

    fun holds(webView: WebView): Boolean =
        root != null && webView.parent === root

    /** Best-effort: on failure the WebView stays where it was. */
    fun take(webView: WebView) {
        val target = try {
            ensureRoot()
        } catch (e: Exception) {
            Log.w("WebSeatVD", "virtual display failed: ${e.javaClass.simpleName}: ${e.message}")
            release()
            return
        }
        (webView.parent as? ViewGroup)?.removeView(webView)
        target.addView(webView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT))
        Log.i("WebSeatVD", "seat moved to virtual display")
    }

    private fun ensureRoot(): FrameLayout {
        root?.let { return it }
        val metrics = activity.resources.displayMetrics
        val images = ImageReader.newInstance(
            metrics.widthPixels, metrics.heightPixels, PixelFormat.RGBA_8888, 2)
        reader = images
        // Frames must be drained or the producer stalls.
        images.setOnImageAvailableListener(
            { it.acquireLatestImage()?.close() }, Handler(Looper.getMainLooper()))
        val manager = activity.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val virtual = manager.createVirtualDisplay(
            "webseat", metrics.widthPixels, metrics.heightPixels,
            metrics.densityDpi, images.surface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION)
            ?: throw IllegalStateException("createVirtualDisplay returned null")
        display = virtual
        val frame = FrameLayout(activity)
        val window = Presentation(activity, virtual.display)
        window.setContentView(frame)
        window.show()
        presentation = window
        root = frame
        return frame
    }

    fun release() {
        root?.let { frame ->
            while (frame.childCount > 0) {
                val child = frame.getChildAt(0)
                frame.removeViewAt(0)
                (child as? WebView)?.destroy()
            }
        }
        try { presentation?.dismiss() } catch (_: Exception) {}
        display?.release()
        reader?.close()
        presentation = null
        display = null
        reader = null
        root = null
    }
}
