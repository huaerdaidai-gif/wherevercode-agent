package wherevercode.agent.core.webseat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 渲染进程内存守卫策略回归（2026-12-25：32 位单渲染进程
 * 扛四腿 RSS 1.1GB SIGTRAP）。纯 JVM，不碰 Android。
 */
class WebSeatRendererMemoryPolicyTest {
    private val policy = WebSeatRendererMemoryPolicy
    private val created = 1_000_000L

    @Test
    fun askingNeverRecyclesOrFreezes() {
        assertEquals(
            WebSeatRendererMemoryPolicy.Action.NONE,
            policy.decide(
                nowMs = created + policy.IDLE_RECYCLE_MS * 3,
                webViewCreatedAtMs = created,
                lastUseAtMs = created,
                asking = true,
                trimLevel = policy.TRIM_RUNNING_CRITICAL,
            ),
        )
    }

    @Test
    fun criticalPressureRecyclesIdleSeat() {
        assertEquals(
            WebSeatRendererMemoryPolicy.Action.RECYCLE,
            policy.decide(
                nowMs = created + 60_000L,
                webViewCreatedAtMs = created,
                lastUseAtMs = created + 60_000L,
                asking = false,
                trimLevel = policy.TRIM_RUNNING_CRITICAL,
            ),
        )
        assertEquals(
            WebSeatRendererMemoryPolicy.Action.RECYCLE,
            policy.decide(
                nowMs = created + 60_000L,
                webViewCreatedAtMs = created,
                lastUseAtMs = created + 60_000L,
                asking = false,
                trimLevel = policy.TRIM_COMPLETE,
            ),
        )
    }

    @Test
    fun uiHiddenNeverRecyclesDutySeat() {
        // 熄屏/退后台值班腿要答话，已通路径不动。
        assertEquals(
            WebSeatRendererMemoryPolicy.Action.NONE,
            policy.decide(
                nowMs = created + 60_000L,
                webViewCreatedAtMs = created,
                lastUseAtMs = created + 60_000L,
                asking = false,
                trimLevel = policy.TRIM_UI_HIDDEN,
            ),
        )
    }

    @Test
    fun moderatePressureFreezesOnly() {
        assertEquals(
            WebSeatRendererMemoryPolicy.Action.FREEZE,
            policy.decide(
                nowMs = created + 60_000L,
                webViewCreatedAtMs = created,
                lastUseAtMs = created + 60_000L,
                asking = false,
                trimLevel = policy.TRIM_RUNNING_LOW,
            ),
        )
    }

    @Test
    fun idleBeyondLimitRecyclesFreshUseKeeps() {
        assertEquals(
            WebSeatRendererMemoryPolicy.Action.RECYCLE,
            policy.decide(
                nowMs = created + policy.IDLE_RECYCLE_MS,
                webViewCreatedAtMs = created,
                lastUseAtMs = created,
                asking = false,
            ),
        )
        assertEquals(
            WebSeatRendererMemoryPolicy.Action.NONE,
            policy.decide(
                nowMs = created + policy.IDLE_RECYCLE_MS,
                webViewCreatedAtMs = created,
                lastUseAtMs = created + policy.IDLE_RECYCLE_MS - 1,
                asking = false,
            ),
        )
    }

    @Test
    fun noWebViewNoAction() {
        assertEquals(
            WebSeatRendererMemoryPolicy.Action.NONE,
            policy.decide(
                nowMs = created,
                webViewCreatedAtMs = 0L,
                lastUseAtMs = 0L,
                asking = false,
                trimLevel = policy.TRIM_RUNNING_CRITICAL,
            ),
        )
    }

    @Test
    fun uiHiddenStateExemptsLaterIdleRecycle() {
        // 审查 daf896c6：UI_HIDDEN 当拍不回收不够，熄屏
        // 持续期间心跳扫闲置（trim=0）同样必须豁免，
        // 否则值班腿熄屏 20 分钟后仍被回收。
        assertEquals(
            WebSeatRendererMemoryPolicy.Action.NONE,
            policy.decide(
                nowMs = created + policy.IDLE_RECYCLE_MS * 3,
                webViewCreatedAtMs = created,
                lastUseAtMs = created,
                asking = false,
                trimLevel = 0,
                uiHidden = true,
            ),
        )
        // 回前台清豁免后，同一闲置时长立即回收（后台
        // probe/心跳不刷新 lastUse，计时不被污染）。
        assertEquals(
            WebSeatRendererMemoryPolicy.Action.RECYCLE,
            policy.decide(
                nowMs = created + policy.IDLE_RECYCLE_MS * 3,
                webViewCreatedAtMs = created,
                lastUseAtMs = created,
                asking = false,
                trimLevel = 0,
                uiHidden = false,
            ),
        )
        // 系统杀进程边缘（CRITICAL）豁免不保命，仍回收。
        assertEquals(
            WebSeatRendererMemoryPolicy.Action.RECYCLE,
            policy.decide(
                nowMs = created + 60_000L,
                webViewCreatedAtMs = created,
                lastUseAtMs = created,
                asking = false,
                trimLevel = policy.TRIM_RUNNING_CRITICAL,
                uiHidden = true,
            ),
        )
    }

    @Test
    fun freezeThenPressureClearsBackToNone() {
        // 冻结恢复口径：MODERATE 冻结，压力解除且未闲置
        // 超限时不再冻结/回收，唤醒路径恢复 IMPORTANT。
        assertEquals(
            WebSeatRendererMemoryPolicy.Action.FREEZE,
            policy.decide(
                nowMs = created + 60_000L,
                webViewCreatedAtMs = created,
                lastUseAtMs = created + 60_000L,
                asking = false,
                trimLevel = policy.TRIM_RUNNING_MODERATE,
            ),
        )
        assertEquals(
            WebSeatRendererMemoryPolicy.Action.NONE,
            policy.decide(
                nowMs = created + 120_000L,
                webViewCreatedAtMs = created,
                lastUseAtMs = created + 60_000L,
                asking = false,
                trimLevel = 0,
            ),
        )
    }

    @Test
    fun afterAskAgeLimit() {
        assertFalse(
            policy.shouldRecycleAfterAsk(
                created + policy.MAX_AGE_AFTER_ASK_MS - 1, created))
        assertTrue(
            policy.shouldRecycleAfterAsk(
                created + policy.MAX_AGE_AFTER_ASK_MS, created))
        assertFalse(policy.shouldRecycleAfterAsk(created, 0L))
    }
}
