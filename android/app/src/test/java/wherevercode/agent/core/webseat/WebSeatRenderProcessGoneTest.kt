package wherevercode.agent.core.webseat

import android.app.Activity
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 渲染进程崩溃隔离回归（2026-12-24 小米 12 369 包闪退：
 * CrRendererMain SIGTRAP、未处理 onRenderProcessGone，
 * Chromium 杀整个 App）。回调须恒返回 true、只销毁崩的
 * 那条腿、其他腿保留、销毁后下次取用重建新实例；迟到的
 * 旧实例回调不误杀已重建的新实例。Robolectric，CI 跑。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class WebSeatRenderProcessGoneTest {

    private class FakeHost(
        private val activity: Activity,
    ) : WebSeatWebViewHost {
        val container = FrameLayout(activity)
        var createdCount = 0
            private set

        override fun createWebView(): WebView {
            createdCount += 1
            return WebView(activity)
        }

        override fun attachBackground(webView: WebView) {
            detach(webView)
            container.addView(webView)
        }

        override fun detach(webView: WebView) {
            (webView.parent as? ViewGroup)?.removeView(webView)
        }
    }

    private fun session(
        host: FakeHost,
        seatId: String,
    ): WebSeatSession {
        val record = WebSeatRecord(
            seatId = seatId,
            driverId = "claude-web",
            displayName = "Claude",
            platformAgentId = "claude",
            providerId = "claude",
        )
        val resolved = ResolvedWebSeatSite(
            driverId = "claude-web",
            displayName = "Claude",
            homeUrl = "about:blank",
            loginUrl = "about:blank",
            mentionHandles = listOf("@Claude"),
            platformAgentId = "claude",
            isCustom = false,
        )
        return WebSeatSession(
            record, host, resolved,
            WebSeatScriptLibrary.builtinSet("claude-web"),
        )
    }

    @Test
    fun `render process gone destroys only crashed seat and rebuilds`() {
        val activity = Robolectric.buildActivity(Activity::class.java)
            .setup().get()
        val hostA = FakeHost(activity)
        val hostB = FakeHost(activity)
        val seatA = session(hostA, "claude-web-a")
        val seatB = session(hostB, "claude-web-b")
        val viewA = seatA.webViewOnMain()
        val viewB = seatB.webViewOnMain()
        assertSame(viewA, seatA.existingWebView())
        assertSame(viewB, seatB.existingWebView())

        // 崩 A 腿：回调返回 true（App 不陪葬），只销毁 A。
        val handled = viewA.webViewClient
            .onRenderProcessGone(viewA, null)
        assertTrue("callback must return true", handled)
        assertEquals(1, seatA.renderProcessGoneCount)
        assertNull("crashed seat view destroyed/cleared",
            seatA.existingWebView())
        assertNull("crashed view removed from hierarchy",
            viewA.parent)

        // 其他腿原样保留：同一实例、仍挂在宿主容器。
        assertEquals(0, seatB.renderProcessGoneCount)
        assertSame(viewB, seatB.existingWebView())
        assertSame(hostB.container, viewB.parent)

        // 下次取用懒重建：新实例、重新挂载，B 仍不受影响。
        val rebuiltA = seatA.webViewOnMain()
        assertNotSame(viewA, rebuiltA)
        assertSame(rebuiltA, seatA.existingWebView())
        assertSame(hostA.container, rebuiltA.parent)
        assertEquals(2, hostA.createdCount)
        assertSame(viewB, seatB.existingWebView())

        // 迟到的旧实例回调：返回 true 但不误杀新实例。
        val staleHandled = viewA.webViewClient
            .onRenderProcessGone(viewA, null)
        assertTrue(staleHandled)
        assertSame(rebuiltA, seatA.existingWebView())
        assertEquals(1, seatA.renderProcessGoneCount)

        // null view 回调：返回 true、不销毁当前实例。
        val nullHandled = rebuiltA.webViewClient
            .onRenderProcessGone(null, null)
        assertTrue(nullHandled)
        assertSame(rebuiltA, seatA.existingWebView())
    }
}
