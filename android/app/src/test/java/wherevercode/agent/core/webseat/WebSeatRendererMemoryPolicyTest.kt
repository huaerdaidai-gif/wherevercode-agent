package wherevercode.agent.core.webseat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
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
    fun uiHiddenFreshSeatKeepsIdleSeatRecycles() {
        // 373 教训：UI_HIDDEN 豁免让守卫 0 触发。退后台
        // trim 非提问腿即时回收（串行上限1），值班靠
        // @ 唤醒串行重建；apply 层守 holder/visible。
        assertEquals(
            WebSeatRendererMemoryPolicy.Action.RECYCLE,
            policy.decide(
                nowMs = created + 60_000L,
                webViewCreatedAtMs = created,
                lastUseAtMs = created + 60_000L,
                asking = false,
                trimLevel = policy.TRIM_UI_HIDDEN,
                uiHidden = true,
            ),
        )
        assertEquals(
            WebSeatRendererMemoryPolicy.Action.RECYCLE,
            policy.decide(
                nowMs = created + policy.IDLE_RECYCLE_MS,
                webViewCreatedAtMs = created,
                lastUseAtMs = created,
                asking = false,
                trimLevel = policy.TRIM_UI_HIDDEN,
                uiHidden = true,
            ),
        )
        for (level in listOf(
            policy.TRIM_BACKGROUND, policy.TRIM_MODERATE)) {
            assertEquals(
                WebSeatRendererMemoryPolicy.Action.RECYCLE,
                policy.decide(
                    nowMs = created + 60_000L,
                    webViewCreatedAtMs = created,
                    lastUseAtMs = created + 60_000L,
                    asking = false,
                    trimLevel = level,
                ),
            )
        }
        // 提问中熄屏永不回收。
        assertEquals(
            WebSeatRendererMemoryPolicy.Action.NONE,
            policy.decide(
                nowMs = created + policy.IDLE_RECYCLE_MS * 3,
                webViewCreatedAtMs = created,
                lastUseAtMs = created,
                asking = true,
                trimLevel = policy.TRIM_UI_HIDDEN,
                uiHidden = true,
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
    fun freshProbeRebuiltPageNotIdleRecycled() {
        // 374真机: probe 懒重建新页后 lastUse 回滚旧值
        // (idle 22min/页龄 11s)，心跳不得立刻误杀；
        // 页龄满宽限仍无真实使用照常回收。
        val rebuiltAt = created + 22 * 60_000L
        assertEquals(
            WebSeatRendererMemoryPolicy.Action.NONE,
            policy.decide(
                nowMs = rebuiltAt + 11_000L,
                webViewCreatedAtMs = rebuiltAt,
                lastUseAtMs = created,
                asking = false,
            ),
        )
        assertEquals(
            WebSeatRendererMemoryPolicy.Action.RECYCLE,
            policy.decide(
                nowMs = rebuiltAt +
                    policy.FRESH_PAGE_IDLE_GRACE_MS,
                webViewCreatedAtMs = rebuiltAt,
                lastUseAtMs = created,
                asking = false,
            ),
        )
        // Gemini EXTRACT 窗口放宽 (374): 冷启动生成
        // 慢于 20 poll 不得 fail-fast 放弃已提交问题。
        assertTrue(
            SiteSeatScripts.scriptSet("gemini").extract
                .contains("emptyPolls: 150"))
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
    fun uiHiddenHeartbeatSweepStillRecyclesIdle() {
        // 熄屏持续期间心跳扫闲置（trim=0, uiHidden=true）
        // 必须回收非提问腿，否则四腿常驻重演 373。
        // 后台 probe/心跳不刷新 lastUse，计时不被污染。
        assertEquals(
            WebSeatRendererMemoryPolicy.Action.RECYCLE,
            policy.decide(
                nowMs = created + policy.IDLE_RECYCLE_MS * 3,
                webViewCreatedAtMs = created,
                lastUseAtMs = created,
                asking = false,
                trimLevel = 0,
                uiHidden = true,
            ),
        )
        // 系统杀进程边缘（CRITICAL）仍回收。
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
    @Test
    fun activationGateSerializesHeavyLegs() = runBlocking {
        // 串行激活：四腿同时抢闸门，任一时刻只一腿在内，
        // 答完释放下一腿（顺序完成、无并发重叠）。
        val gate = WebSeatActivationGate()
        var inside = 0
        var maxInside = 0
        val order = mutableListOf<Int>()
        val jobs = (1..4).map { leg ->
            async {
                gate.run {
                    inside += 1
                    maxInside = maxOf(maxInside, inside)
                    delay(20)
                    order += leg
                    inside -= 1
                }
            }
        }
        jobs.forEach { it.await() }
        assertEquals(1, maxInside)
        assertEquals(4, order.size)
        assertEquals(0, gate.waitingCount)
        assertEquals(0, gate.activeCount)
    }

    // round3 缺口5：已提交未知宽限。
    @Test
    fun submittedUnknownGrace() {
        assertFalse(policy.inSubmittedUnknownGrace(created, 0L))
        assertTrue(policy.inSubmittedUnknownGrace(
            created + 59_999L, created))
        assertFalse(policy.inSubmittedUnknownGrace(
            created + 60_000L, created))
        // 宽限窗内硬回收理由仍可回收（asking 守卫另测）。
        for (reason in listOf(
            "background", "memory_warning",
            "disabled", "deleted", "trim_40")) {
            assertTrue(reason,
                policy.isHardRecycleReason(reason))
        }
        for (reason in listOf(
            "idle", "activation_evict", "after_ask_age")) {
            assertFalse(reason,
                policy.isHardRecycleReason(reason))
        }
    }

    // round3 缺口4：等待者按席取消、关闸、任务取消摘除。
    @Test
    fun gateWaiterCancelCloseOwner() = runBlocking {
        val gate = WebSeatActivationGate()
        val holder = async {
            gate.run("seat-holder") { delay(300) }
        }
        delay(30)
        val waiter = async {
            try {
                gate.run("seat-a") { 1 }
                "ran"
            } catch (e: CancellationException) {
                "cancelled"
            }
        }
        delay(30)
        assertEquals(1, gate.waitingCount)
        gate.cancelWaiters("seat-a")
        assertEquals("cancelled", waiter.await())
        assertEquals(0, gate.waitingCount)
        holder.await()
        // 关闸新入队抛错，reopen 后可入。
        gate.close()
        assertTrue(gate.isClosed)
        var closedThrew = false
        try {
            gate.run { 2 }
        } catch (e: CancellationException) {
            closedThrew = true
        }
        assertTrue(closedThrew)
        gate.reopen()
        assertEquals(3, gate.run { 3 })
        // 等待者任务取消摘除，不留僵尸、不卡 busy。
        val gate2 = WebSeatActivationGate()
        val holder2 = async {
            gate2.run("h") { delay(300) }
        }
        delay(30)
        val waiter2 = async {
            gate2.run("seat-b") { 1 }
        }
        delay(30)
        assertEquals(1, gate2.waitingCount)
        waiter2.cancel()
        var waiterCancelled = false
        try {
            waiter2.await()
        } catch (e: CancellationException) {
            waiterCancelled = true
        }
        assertTrue(waiterCancelled)
        holder2.await()
        assertEquals(0, gate2.waitingCount)
        assertEquals(0, gate2.activeCount)
        assertEquals(4, gate2.run { 4 })
    }
    // 闸门竞态回归（双端同口径）：holder 释放移交
    // 所有权后、block 前取消/关闸，busy 释放或移交
    // 下一等待者，永不卡死。钩子同步触发，时序确定。
    @Test
    fun gateGrantThenCancelOrCloseReleasesBusy() =
        runBlocking {
            // 取消变体：waiter 移交后被取消，next 接棒。
            val gate = WebSeatActivationGate()
            var grants = 0
            lateinit var waiter:
                kotlinx.coroutines.Deferred<Int>
            gate.onOwnershipAcquiredForTest = {
                grants += 1
                if (grants == 2) waiter.cancel()
            }
            val holder = async {
                gate.run("h") { delay(300) }
            }
            delay(30)
            // 任务本体被取消：await 必抛
            // CancellationException（捕获后返回值
            // 也会被取消的 Deferred 丢弃）。
            waiter = async { gate.run("seat-a") { 1 } }
            val next = async { gate.run("seat-b") { 2 } }
            delay(30)
            assertEquals(2, gate.waitingCount)
            holder.await()
            var waiterCancelled = false
            try {
                waiter.await()
            } catch (e: CancellationException) {
                waiterCancelled = true
            }
            assertTrue(waiterCancelled)
            assertEquals(2, next.await())
            assertEquals(0, gate.waitingCount)
            assertEquals(0, gate.activeCount)
            gate.onOwnershipAcquiredForTest = null
            assertEquals(3, gate.run { 3 })
            assertEquals(0, gate.activeCount)

            // 关闸变体：waiter 移交后关闸抛错，排队者
            // 被关闸取消，busy 归零，reopen 后可跑。
            val gate2 = WebSeatActivationGate()
            var grants2 = 0
            gate2.onOwnershipAcquiredForTest = {
                grants2 += 1
                if (grants2 == 2) gate2.close()
            }
            val holder2 = async {
                gate2.run("h") { delay(300) }
            }
            delay(30)
            val waiter2 = async {
                try {
                    gate2.run("seat-a") { "ran" }
                } catch (e: CancellationException) {
                    "cancelled"
                }
            }
            val queued2 = async {
                try {
                    gate2.run("seat-b") { "ran" }
                } catch (e: CancellationException) {
                    "cancelled"
                }
            }
            delay(30)
            assertEquals(2, gate2.waitingCount)
            holder2.await()
            assertEquals("cancelled", waiter2.await())
            assertEquals("cancelled", queued2.await())
            assertEquals(0, gate2.waitingCount)
            assertEquals(0, gate2.activeCount)
            assertTrue(gate2.isClosed)
            gate2.onOwnershipAcquiredForTest = null
            gate2.reopen()
            assertEquals(3, gate2.run { 3 })
            assertEquals(0, gate2.activeCount)
        }

}
