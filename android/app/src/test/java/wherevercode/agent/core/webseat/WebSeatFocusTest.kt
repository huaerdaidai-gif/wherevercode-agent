package wherevercode.agent.core.webseat

import android.app.Activity
import android.widget.EditText
import android.widget.LinearLayout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import wherevercode.agent.ui.WebSeatHost

/**
 * 键盘/焦点真实行为：隐藏托管席位不可聚焦，发送兜底回车
 * 不得抢宿主输入框焦点。Robolectric，CI 跑。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class WebSeatFocusTest {

    @Test
    fun `background hosted seat webview is not focusable`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val host = WebSeatHost(activity)
        val webView = host.createWebView()
        assertFalse(webView.isFocusable)
        assertFalse(webView.isFocusableInTouchMode)

        // Even after the visible login browser enabled focus,
        // returning to background hosting revokes it.
        webView.isFocusable = true
        webView.isFocusableInTouchMode = true
        host.attachBackground(webView)
        assertFalse(webView.isFocusable)
        assertFalse(webView.isFocusableInTouchMode)
        assertFalse(webView.hasFocus())
    }

    @Test
    fun `send fallback enter does not steal host composer focus`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val host = WebSeatHost(activity)
        val webView = host.createWebView()
        host.attachBackground(webView)

        val composer = EditText(activity)
        val root = LinearLayout(activity).apply {
            addView(composer)
        }
        activity.setContentView(root)
        assertTrue(composer.requestFocus())
        assertTrue(composer.hasFocus())

        dispatchEnterWithoutFocus(webView)

        assertTrue("host composer must keep focus", composer.hasFocus())
        assertFalse("hidden seat must not take focus", webView.hasFocus())
    }
}
