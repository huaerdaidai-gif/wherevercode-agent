package wherevercode.agent.ui

import android.app.Activity
import android.webkit.WebView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import android.os.Looper

/**
 * 353 B4/GPT B2: real View-layer verification of the
 * background seat host geometry recovery (not only the
 * pure size policy). A zero-sized WebView in the host
 * container must come out of ensureGeometry with a real
 * size, forced recovery must run even when the native
 * size is already non-zero (page inner 0x0 shape), and
 * geometryCounts must name every layer for diagnostics.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp-xhdpi")
class WebSeatHostGeometryTest {

    @Test
    fun ensureGeometryRecoversZeroSizedWebView() {
        val activity = Robolectric.buildActivity(Activity::class.java)
            .create().start().resume().visible().get()
        val host = WebSeatHost(activity)
        val webView = host.createWebView()
        host.attachBackground(webView)
        // Simulate the install-restart zero geometry.
        webView.layout(0, 0, 0, 0)
        assertEquals(0, webView.width)
        host.ensureGeometry(webView)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(
            "counts=" + host.geometryCounts(webView) +
                " measured=" + webView.measuredWidth +
                "x" + webView.measuredHeight,
            webView.measuredWidth > 0 &&
                webView.measuredHeight > 0)
        // Forced recovery (inner 0x0, native non-zero) must
        // still re-layout instead of early-returning.
        webView.layout(0, 0, 10, 10)
        host.ensureGeometry(webView, force = true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(webView.measuredWidth > 10)
        assertTrue(webView.measuredHeight > 10)
        val counts = host.geometryCounts(webView)
        assertEquals(webView.width, counts["webview_w"])
        assertEquals(webView.height, counts["webview_h"])
        assertTrue((counts["container_w"] ?: -1) >= 0)
        assertTrue((counts["container_h"] ?: -1) >= 0)
        assertTrue(counts.containsKey("attached"))
        assertTrue((counts["display_w"] ?: 0) > 0)
        assertTrue((counts["display_h"] ?: 0) > 0)
    }
}
