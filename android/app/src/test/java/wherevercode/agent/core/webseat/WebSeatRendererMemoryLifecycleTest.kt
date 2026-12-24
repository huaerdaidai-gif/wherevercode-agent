package wherevercode.agent.core.webseat

import android.app.Activity
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebView
import android.widget.FrameLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Unconfined
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 渲染进程内存守卫会话级生命周期回归（审查 daf896c6
 * 2/3/5 项）：真实 WebSeatSession + 记录型 WebView 子类
 * （Robolectric shadow 无 JS 引擎，eval 回 canned probe
 * JSON），假单调时钟驱动。覆盖：连续心跳+后台 probe
 * 不刷新闲置计时、超限回收且心跳不重建；UI_HIDDEN
 * 超龄豁免、回前台恢复回收；冻结 WAIVED+onPause、
 * 心跳不解冻、真实探测恢复 IMPORTANT+onResume+
 * resumeTimers 后健康门 OK。完整提问成功需真 JS 引擎
 * （真机/模拟器 instrumented），不在此冒充。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class WebSeatRendererMemoryLifecycleTest {

    /** 记录生命周期调用顺序、eval 回 canned probe。 */
    private class RecordingWebView(
        activity: Activity,
    ) : WebView(activity) {
        val events = mutableListOf<String>()

        override fun evaluateJavascript(
            script: String,
            resultCallback: ValueCallback<String>?,
        ) {
            events += "eval"
            resultCallback?.onReceiveValue(
                JSONObject.quote(PROBE_JSON))
        }

        override fun onPause() {
            events += "onPause"
            super.onPause()
        }

        override fun onResume() {
            events += "onResume"
            super.onResume()
        }

        override fun resumeTimers() {
            events += "resumeTimers"
            super.resumeTimers()
        }

        override fun setRendererPriorityPolicy(
            priority: Int,
            waivedWhenNotVisible: Boolean,
        ) {
            events += "priority=$priority/" +
                waivedWhenNotVisible
            super.setRendererPriorityPolicy(
                priority, waivedWhenNotVisible)
        }

        override fun loadUrl(url: String) {
            events += "loadUrl=$url"
            super.loadUrl(url)
        }

        override fun destroy() {
            events += "destroy"
            super.destroy()
        }

        companion object {
            const val PROBE_JSON =
                "{\"href\":\"https://example.com/\"," +
                    "\"composer\":true,\"visComposer\":true," +
                    "\"anyComposer\":true,\"sendPresent\":true," +
                    "\"msgs\":0,\"msgsKnown\":true,\"path\":\"/\"," +
                    "\"iw\":390,\"ih\":844," +
                    "\"readyState\":\"complete\"}"
        }
    }

    private class FakeHost(
        private val activity: Activity,
    ) : WebSeatWebViewHost {
        val container = FrameLayout(activity)
        var createdCount = 0
            private set
        var lastCreated: RecordingWebView? = null
            private set

        override fun createWebView(): WebView {
            createdCount += 1
            return RecordingWebView(activity).also {
                lastCreated = it
            }
        }

        override fun attachBackground(webView: WebView) {
            detach(webView)
            container.addView(webView)
        }

        override fun detach(webView: WebView) {
            (webView.parent as? ViewGroup)?.removeView(webView)
        }
    }

    private var nowMs = 1_000_000L

    @Before
    fun setUp() {
        // 会话 suspend 路径切 Dispatchers.Main；Robolectric
        // 主 looper 暂停时 runBlocking 会死锁，换 Unconfined
        // 让主线程动作内联执行（动作本身仍是真代码）。
        Dispatchers.setMain(Unconfined)
        nowMs = 1_000_000L
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun session(host: FakeHost): WebSeatSession {
        val record = WebSeatRecord(
            seatId = "generic-web-a",
            driverId = "generic-web",
            displayName = "Generic",
            platformAgentId = "generic",
            providerId = "custom",
        )
        val resolved = ResolvedWebSeatSite(
            driverId = "generic-web",
            displayName = "Generic",
            homeUrl = "https://example.com/",
            loginUrl = "https://example.com/",
            mentionHandles = listOf("@Generic"),
            platformAgentId = "generic",
            isCustom = true,
        )
        return WebSeatSession(
            record, host, resolved,
            WebSeatScriptLibrary.builtinSet("generic-web"),
            monotonicMs = { nowMs },
        )
    }

    private fun activity(): Activity =
        Robolectric.buildActivity(Activity::class.java)
            .setup().get()

    @Test
    fun continuousHeartbeatAndProbeStillRecycleWhenIdle() =
        runBlocking {
            val host = FakeHost(activity())
            val seat = session(host)
            val t0 = nowMs
            seat.webViewOnMain()
            assertEquals(t0, seat.lastUseAtMs)
            val idle = WebSeatRendererMemoryPolicy.IDLE_RECYCLE_MS
            // 连续 19 分钟心跳拍（recycleIfIdle+wake，与
            // 引擎 beatOnce 同序）+ 后台 probe：lastUse
            // 永不刷新，未超限不回收。
            for (minute in 1..19) {
                nowMs = t0 + minute * 60_000L
                assertFalse(
                    "minute $minute must not recycle yet",
                    seat.recycleIfIdle())
                seat.wakeWebView()
                assertNotNull(seat.probe())
                assertEquals(
                    "probe/heartbeat refreshed idle timer",
                    t0, seat.lastUseAtMs)
                assertNotNull(seat.existingWebView())
            }
            // 第 20 分钟超限：心跳扫闲置回收。
            nowMs = t0 + idle
            assertTrue(seat.recycleIfIdle())
            assertNull(seat.existingWebView())
            assertEquals(1, seat.memoryRecycleCount)
            assertEquals(1, host.createdCount)
            // 回收后连续心跳不重建（懒重建只在提问/探测）。
            for (minute in 21..25) {
                nowMs = t0 + minute * 60_000L
                assertFalse(seat.recycleIfIdle())
                seat.wakeWebView()
                assertNull(seat.existingWebView())
                assertEquals(1, host.createdCount)
            }
        }

    @Test
    fun uiHiddenOverAgeExemptUntilForeground() = runBlocking {
        val host = FakeHost(activity())
        val seat = session(host)
        val t0 = nowMs
        seat.webViewOnMain()
        // 熄屏/退后台锁存：超龄 3 倍仍不回收值班腿。
        seat.uiHidden = true
        nowMs = t0 +
            WebSeatRendererMemoryPolicy.IDLE_RECYCLE_MS * 3
        assertFalse(seat.recycleIfIdle())
        assertNotNull(seat.existingWebView())
        assertEquals(0, seat.memoryRecycleCount)
        // 回前台清豁免：同一闲置时长立即回收。
        seat.uiHidden = false
        assertTrue(seat.recycleIfIdle())
        assertNull(seat.existingWebView())
        assertEquals(1, seat.memoryRecycleCount)
    }

    @Test
    fun freezeHeartbeatKeepsFrozenProbeThawsHealthOk() =
        runBlocking {
            val host = FakeHost(activity())
            val seat = session(host)
            seat.webViewOnMain()
            val view = host.lastCreated!!
            view.events.clear()

            // MODERATE 压力冻结：WAIVED 降级 + onPause。
            seat.applyMemoryAction(
                WebSeatRendererMemoryPolicy.Action.FREEZE,
                "trim_5")
            assertTrue(seat.memoryFrozen)
            assertEquals(1, seat.memoryFreezeCount)
            assertEquals(
                listOf(
                    "priority=" +
                        "${WebView.RENDERER_PRIORITY_WAIVED}/true",
                    "onPause",
                ),
                view.events,
            )

            // 心跳唤醒不解冻（否则冻结 15 秒即被撤销）。
            view.events.clear()
            seat.wakeWebView()
            assertTrue(seat.memoryFrozen)
            assertEquals(0, seat.memoryThawCount)
            assertFalse(view.events.contains("onResume"))

            // 真实探测恢复：IMPORTANT + onResume +
            // resumeTimers 顺序明确，probe 成功。
            view.events.clear()
            assertNotNull(seat.probe())
            assertFalse(seat.memoryFrozen)
            assertEquals(1, seat.memoryThawCount)
            val important = view.events.indexOf(
                "priority=" +
                    "${WebView.RENDERER_PRIORITY_IMPORTANT}/false")
            val resumed = view.events.indexOf("onResume")
            val timers = view.events.indexOf("resumeTimers")
            assertTrue(
                "thaw order events=${view.events}",
                important >= 0 && resumed > important &&
                    timers > resumed)

            // 解冻后健康门实际判定 OK（同站+输入框+视口）。
            assertEquals(
                WebSeatSession.Health.OK, seat.healthGate())

            // 冻结后被回收：冻结标记随实例清掉，心跳不重建。
            seat.applyMemoryAction(
                WebSeatRendererMemoryPolicy.Action.FREEZE,
                "trim_10")
            assertTrue(seat.memoryFrozen)
            seat.applyMemoryAction(
                WebSeatRendererMemoryPolicy.Action.RECYCLE,
                "trim_15")
            assertNull(seat.existingWebView())
            assertFalse(seat.memoryFrozen)
            seat.wakeWebView()
            assertNull(seat.existingWebView())
            assertEquals(1, host.createdCount)
        }
}
