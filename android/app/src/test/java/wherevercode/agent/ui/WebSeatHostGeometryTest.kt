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
        shadowOf(Looper.getMainLooper()).idle()
        // Simulate the install-restart zero geometry.
        webView.layout(0, 0, 0, 0)
        assertEquals(0, webView.width)
        host.ensureGeometry(webView)
        // GPT B2: actual laid-out size, not only measured.
        // (Robolectric decor traversal re-zeroes WebView
        // actual size while container/measured stay real;
        // next-pass verification below drives the host
        // container layout pass directly, which is the
        // pass that lays out the seat on device.)
        assertTrue(
            "counts=" + host.geometryCounts(webView) +
                " actual=" + webView.width +
                "x" + webView.height +
                " measured=" + webView.measuredWidth +
                "x" + webView.measuredHeight,
            webView.width > 0 && webView.height > 0)
        // Next layout pass must not re-zero it.
        nextLayoutPass(webView)
        assertTrue(
            "after next layout counts=" +
                host.geometryCounts(webView),
            webView.width > 0 && webView.height > 0)
        // Forced recovery (inner 0x0, native non-zero) must
        // still re-layout instead of early-returning.
        webView.layout(0, 0, 10, 10)
        host.ensureGeometry(webView, force = true)
        assertTrue(
            "force actual=" + webView.width +
                "x" + webView.height,
            webView.width > 10 && webView.height > 10)
        nextLayoutPass(webView)
        assertTrue(
            "force after next layout actual=" +
                webView.width + "x" + webView.height,
            webView.width > 10 && webView.height > 10)
        val counts = host.geometryCounts(webView)
        assertEquals(webView.width, counts["webview_w"])
        assertEquals(webView.height, counts["webview_h"])
        assertTrue((counts["container_w"] ?: -1) >= 0)
        assertTrue((counts["container_h"] ?: -1) >= 0)
        assertTrue(counts.containsKey("attached"))
        assertTrue((counts["display_w"] ?: 0) > 0)
        assertTrue((counts["display_h"] ?: 0) > 0)
    }

    /** Drive the host container through a full
     * measure/layout pass at its real size. */
    private fun nextLayoutPass(webView: WebView) {
        val parent = webView.parent
            as android.view.ViewGroup
        val w = if (parent.width > 0) parent.width else 720
        val h = if (parent.height > 0) parent.height
            else 1600
        parent.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(
                w, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(
                h, android.view.View.MeasureSpec.EXACTLY))
        parent.layout(0, 0, w, h)
    }
}
