package wherevercode.agent.ui

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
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
 * pure size policy).
 *
 * Robolectric's WebView shadow resets the actual frame
 * to 0x0 even immediately after layout() (evidence:
 * counts webview 0x0, container 720x1600, measured
 * 720x1600), so actual width/height cannot be asserted
 * on the WebView itself there. The geometry core
 * (ensureViewGeometry, the exact code path the seat
 * WebView runs on device) is therefore asserted on a
 * plain View for actual size + next layout pass, and
 * the WebView path asserts measured size + four-layer
 * diagnostic counts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp-xhdpi")
class WebSeatHostGeometryTest {

    @Test
    fun ensureGeometryRecoversZeroSizedWebView() {
        val activity = Robolectric.buildActivity(Activity::class.java)
            .create().start().resume().visible().get()
        val host = WebSeatHost(activity)

        // WebView path: measured size + diagnostic layers.
        val webView = host.createWebView()
        host.attachBackground(webView)
        shadowOf(Looper.getMainLooper()).idle()
        webView.layout(0, 0, 0, 0)
        host.ensureGeometry(webView)
        assertTrue(
            "counts=" + host.geometryCounts(webView) +
                " measured=" + webView.measuredWidth +
                "x" + webView.measuredHeight,
            webView.measuredWidth > 0 &&
                webView.measuredHeight > 0)
        val counts = host.geometryCounts(webView)
        assertTrue((counts["container_w"] ?: 0) > 0)
        assertTrue((counts["container_h"] ?: 0) > 0)
        assertTrue(counts.containsKey("attached"))
        assertTrue((counts["display_w"] ?: 0) > 0)
        assertTrue((counts["display_h"] ?: 0) > 0)

        // Actual-size contract on the shared geometry
        // core: zero-size recovery and force=true both
        // land real width/height and survive the next
        // container layout pass (GPT B2).
        val container = FrameLayout(activity)
        val view = View(activity)
        container.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT))
        container.measure(
            View.MeasureSpec.makeMeasureSpec(
                720, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(
                1600, View.MeasureSpec.EXACTLY))
        container.layout(0, 0, 720, 1600)
        view.layout(0, 0, 0, 0)
        assertEquals(0, view.width)
        host.ensureViewGeometry(view, force = false)
        assertTrue(
            "actual=" + view.width + "x" + view.height,
            view.width > 0 && view.height > 0)
        nextLayoutPass(container)
        assertTrue(
            "after next layout actual=" +
                view.width + "x" + view.height,
            view.width > 0 && view.height > 0)

        // Forced recovery (inner 0x0, native non-zero)
        // must still re-layout, not early-return.
        view.layout(0, 0, 10, 10)
        host.ensureViewGeometry(view, force = true)
        assertTrue(
            "force actual=" + view.width +
                "x" + view.height,
            view.width > 10 && view.height > 10)
        nextLayoutPass(container)
        assertTrue(
            "force after next layout actual=" +
                view.width + "x" + view.height,
            view.width > 10 && view.height > 10)
    }

    @Test
    fun zeroContainerRecoveryTracksResize() {
        val activity = Robolectric.buildActivity(Activity::class.java)
            .create().start().resume().visible().get()
        val host = WebSeatHost(activity)
        val container = FrameLayout(activity)
        val view = View(activity)
        container.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT))
        activity.setContentView(container)
        shadowOf(Looper.getMainLooper()).idle()

        // The 352 shape: container and seat both 0x0.
        container.layout(0, 0, 0, 0)
        view.layout(0, 0, 0, 0)
        assertEquals(0, container.width)
        assertEquals(0, view.width)
        host.ensureViewGeometry(view, force = false)
        assertTrue(
            "container=" + container.width + "x" +
                container.height + " view=" + view.width +
                "x" + view.height,
            container.width > 0 && container.height > 0 &&
                view.width > 0 && view.height > 0)
        // Counterfactual (Claude B3): MATCH_PARENT, not
        // explicit pixels — explicit params fail here
        // and stay stale across the resize below.
        assertEquals(
            ViewGroup.LayoutParams.MATCH_PARENT,
            view.layoutParams.width)
        assertEquals(
            ViewGroup.LayoutParams.MATCH_PARENT,
            view.layoutParams.height)
        container.measure(
            View.MeasureSpec.makeMeasureSpec(
                800, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(
                1700, View.MeasureSpec.EXACTLY))
        container.layout(0, 0, 800, 1700)
        assertEquals(800, view.width)
        assertEquals(1700, view.height)

        // Global-layout rescue, window-attached so it
        // really fires: params pinned 0x0 so no system
        // pass can be what restores the actual frame.
        host.ensureViewGeometry(view, force = true)
        view.layoutParams = FrameLayout.LayoutParams(0, 0)
        view.layout(0, 0, 0, 0)
        view.viewTreeObserver.dispatchOnGlobalLayout()
        assertTrue(
            "global-layout rescue actual=" + view.width +
                "x" + view.height,
            view.width > 0 && view.height > 0)

        // Post rescue, same isolation via the main looper.
        host.ensureViewGeometry(view, force = true)
        view.layoutParams = FrameLayout.LayoutParams(0, 0)
        view.layout(0, 0, 0, 0)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(
            "post rescue actual=" + view.width + "x" +
                view.height,
            view.width > 0 && view.height > 0)
    }

    /** Drive the container through a full
     * measure/layout pass at its real size. */
    private fun nextLayoutPass(container: ViewGroup) {
        val w = if (container.width > 0) container.width
            else 720
        val h = if (container.height > 0) container.height
            else 1600
        container.measure(
            View.MeasureSpec.makeMeasureSpec(
                w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(
                h, View.MeasureSpec.EXACTLY))
        container.layout(0, 0, w, h)
    }
}
