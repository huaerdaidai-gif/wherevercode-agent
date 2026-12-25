// WhereverCode Agent — Android
//
// 网页腿渲染进程内存守卫（2026-12-25 小米 12 实查）：系统
// WebView 32 位单渲染进程承载四腿重型 SPA，RSS 涨到 1.1GB
// 触发 Chromium 内部 CHECK 自杀（SIGTRAP）。370 隔离只保证
// App 不陪葬，本策略压渲染进程本身的内存峰值：闲置腿回收
// （销毁 WebView，下次提问/探测懒重建，登录态在系统 Cookie
// 仓不丢）、系统内存压力时先冻结后回收、提问后超龄主动重建。
// 每腿独立 Android 进程需独立 data 目录、登录态互不共享，
// 不可行；完整浏览器内核与四腿独立不缩水。

package wherevercode.agent.core.webseat

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object WebSeatRendererMemoryPolicy {
    /** 闲置超过此值回收 WebView（心跳唤醒不算使用）。 */
    const val IDLE_RECYCLE_MS: Long = 5 * 60_000L

    /** 新建页闲置回收宽限：probe 懒重建后 lastUse
     * 回滚旧值，页龄未满此值不闲置回收，等健康门
     * 后的 ask 到达（374真机页龄 11s 被误杀）。 */
    const val FRESH_PAGE_IDLE_GRACE_MS: Long = 120_000L

    /** 提问结束时 WebView 年龄超过此值主动回收，下次懒重建。 */
    const val MAX_AGE_AFTER_ASK_MS: Long = 30 * 60_000L

    // ComponentCallbacks2 trim levels (ints kept local so the
    // policy stays pure JVM-testable without Android shadows).
    const val TRIM_RUNNING_MODERATE = 5
    const val TRIM_RUNNING_LOW = 10
    const val TRIM_RUNNING_CRITICAL = 15
    const val TRIM_UI_HIDDEN = 20
    const val TRIM_BACKGROUND = 40
    const val TRIM_MODERATE = 60
    const val TRIM_COMPLETE = 80

    enum class Action { NONE, FREEZE, RECYCLE }

    /**
     * 决策口径：
     * - 正在提问永不回收/冻结（回复不能断）。
     * - RUNNING_CRITICAL / COMPLETE：闲置腿立即回收（系统
     *   已在杀进程边缘，豁免也不保命）。
     *   UI_HIDDEN（熄屏/退后台）不再豁免：373 真机证明
     *   豁免+无 trim 让守卫全程 0 触发、四腿常驻把 32 位
     *   单渲染进程 RSS 推到 1.4GB SIGTRAP。非提问腿闲置
     *   超限一律回收，值班靠 @ 唤醒串行重建+Cookie 仓
     *   登录态保留，不靠四腿常驻。uiHidden 只进日志。
     * - RUNNING_MODERATE/LOW：冻结（onPause + 渲染优先级降级）。
     * - 无压力时闲置超 [IDLE_RECYCLE_MS] 回收，压常驻 RSS。
     * 时间全是单调时钟（elapsedRealtime），墙钟跳变不影响。
     */
    fun decide(
        nowMs: Long,
        webViewCreatedAtMs: Long,
        lastUseAtMs: Long,
        asking: Boolean,
        trimLevel: Int = 0,
        uiHidden: Boolean = false,
    ): Action {
        if (asking || webViewCreatedAtMs <= 0L) return Action.NONE
        if (trimLevel == TRIM_RUNNING_CRITICAL ||
            trimLevel == TRIM_UI_HIDDEN ||
            trimLevel == TRIM_BACKGROUND ||
            trimLevel == TRIM_MODERATE ||
            trimLevel >= TRIM_COMPLETE
        ) {
            // UI_HIDDEN/退后台/系统 moderate：非提问腿
            // 即时回收（apply 层守 holder/visible/grace）。
            return Action.RECYCLE
        }
        if (trimLevel == TRIM_RUNNING_MODERATE ||
            trimLevel == TRIM_RUNNING_LOW
        ) {
            return Action.FREEZE
        }
        // probe 重建恢复会把 lastUse 恢复为旧值：以
        // lastUse 为准（创建时 lastUse=created 保基线），
        // 不用新 created 续命闲置期。但 374真机证明
        // 回滚后 idle 可达 22min、页龄仅 11s，心跳
        // 立刻误杀健康门刚建的新页，ask 被迫二次
        // 重建。闲置回收须页龄满宽限：新页驻留
        // 120s 等 ask 到达，期满仍无真实使用照常
        // 回收，不驻留满闲置期。
        val lastUse = if (lastUseAtMs > 0L) {
            lastUseAtMs
        } else {
            webViewCreatedAtMs
        }
        if (nowMs - lastUse >= IDLE_RECYCLE_MS &&
            nowMs - webViewCreatedAtMs >=
                FRESH_PAGE_IDLE_GRACE_MS
        ) {
            return Action.RECYCLE
        }
        return Action.NONE
    }

    /** 提问刚结束：超龄则回收，下一问用新鲜渲染进程。 */
    fun shouldRecycleAfterAsk(
        nowMs: Long,
        webViewCreatedAtMs: Long,
    ): Boolean =
        webViewCreatedAtMs > 0L &&
            nowMs - webViewCreatedAtMs >= MAX_AGE_AFTER_ASK_MS

    /** 已提交未知宽限（与 iOS 同口径）：SEND 已确认但
     * EXTRACT 未知时宽限内不串行交接回收；答完成功
     * 无宽限，有等待者交接、无等待者闲置回收。 */
    const val SUBMITTED_UNKNOWN_GRACE_MS: Long = 60_000L

    fun inSubmittedUnknownGrace(
        nowMs: Long,
        submittedUnknownAtMs: Long,
    ): Boolean =
        submittedUnknownAtMs > 0L &&
            nowMs - submittedUnknownAtMs in
            0 until SUBMITTED_UNKNOWN_GRACE_MS

    /** 硬回收理由：宽限不挡退后台/内存警告/停用删除/
     * trim；askingNow 守卫在调用方，提问中永不回收。 */
    fun isHardRecycleReason(reason: String): Boolean =
        reason in setOf(
            "background", "memory_warning",
            "disabled", "deleted") ||
            reason.startsWith("trim_")
}

/**
 * 串行激活闸门（双端同口径）：同一时刻只许一腿处于重型
 * 加载/探测/提问，其余排队。373 启动峰值根源是四腿
 * probeLogin 并发各建 WebView 加载重型 SPA；闸门把启动
 * 探测、健康门、提问串成一条队列，配合激活时回收其他
 * 非提问腿（存活上限 1），32 位单渲染进程只扛一腿。
 * 只做并发协调，不碰各家提取/脚本。
 */
class WebSeatActivationGate {
    private val lock = Any()
    private var busy = false
    private var closed = false

    private class Waiter(
        val owner: String?,
        val cont: CancellableContinuation<Unit>,
    ) {
        @Volatile var granted: Boolean = false
    }

    private val waiters = ArrayDeque<Waiter>()
    @Volatile var waitingCount: Int = 0
        private set
    @Volatile var activeCount: Int = 0
        private set
    val isClosed: Boolean get() = synchronized(lock) { closed }

    /** 确定性回归缝：取得所有权后、block 前同步回调，
     * 测试在此取消/关闸复现移交后竞态。生产 null。 */
    internal var onOwnershipAcquiredForTest: (() -> Unit)? =
        null

    /** 取消等待者（退后台/停用，可按席）：立刻抛
     * CancellationException 摘除，不等 holder、不留僵尸。
     * holder 本人不受影响（提问永不打断）。 */
    fun cancelWaiters(owner: String? = null) {
        val hit: List<Waiter>
        synchronized(lock) {
            hit = waiters.filter {
                owner == null || it.owner == owner
            }
            waiters.removeAll(hit.toSet())
            waitingCount = waiters.size
        }
        hit.forEach {
            if (it.cont.isActive) {
                it.cont.resumeWithException(
                    CancellationException(
                        "gate waiter cancelled"))
            }
        }
    }

    /** 关闸（退后台）：取消全部等待者且新入队直接抛错，
     * 回前台 reopen。holder 跑完后 busy 正常释放。 */
    fun close() {
        synchronized(lock) { closed = true }
        cancelWaiters()
    }

    fun reopen() {
        synchronized(lock) { closed = false }
    }

    private fun releaseNext() {
        while (true) {
            val next: Waiter?
            synchronized(lock) {
                activeCount = 0
                next = waiters.removeFirstOrNull()
                waitingCount = waiters.size
                if (next == null) {
                    busy = false
                    return
                }
                next.granted = true
                activeCount = 1
            }
            if (next!!.cont.isActive) {
                next.cont.resume(Unit)
                return
            }
            // 等待者已取消且未被摘除竞态：继续放下一位，
            // 绝不让 busy 卡死。
        }
    }

    suspend fun <T> run(
        owner: String? = null,
        block: suspend () -> T,
    ): T {
        var waiter: Waiter? = null
        val needWait = synchronized(lock) {
            if (closed) {
                throw CancellationException("gate closed")
            }
            if (!busy) {
                busy = true
                activeCount = 1
                false
            } else {
                true
            }
        }
        if (needWait) {
            try {
                suspendCancellableCoroutine<Unit> { cont ->
                    val w = Waiter(owner, cont)
                    waiter = w
                    synchronized(lock) {
                        if (closed) {
                            cont.resumeWithException(
                                CancellationException(
                                    "gate closed"))
                        } else if (!busy &&
                            waiters.isEmpty()
                        ) {
                            // holder 恰在判 busy 与入队之间
                            // 释放：直接取得，不入队挂死。
                            busy = true
                            activeCount = 1
                            w.granted = true
                            cont.resume(Unit)
                        } else {
                            waiters.addLast(w)
                            waitingCount = waiters.size
                            cont.invokeOnCancellation {
                                synchronized(lock) {
                                    if (waiters.remove(w)) {
                                        waitingCount =
                                            waiters.size
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                // 已放行后被取消：归还所有权放下一位，
                // 不留 busy 僵尸。未放行取消已摘除。
                if (waiter?.granted == true) releaseNext()
                throw t
            }
        }
        try {
            onOwnershipAcquiredForTest?.invoke()
            // 移交后、block 前取消/关闸（与 iOS 同口径）：
            // 抛错走 finally releaseNext 释放/移交下一位，
            // busy 永不卡死，也不带病跑 block。
            if (isClosed ||
                !currentCoroutineContext().isActive
            ) {
                throw CancellationException(
                    "gate ownership revoked before block")
            }
            return block()
        } finally {
            releaseNext()
        }
    }
}

/** 整轮租约标记（协程上下文）：健康门→claim→提问同一
 * 租约，内层入口凭标记跳过重复取闸，防非重入死锁。 */
class WebSeatActivationLease(val seatId: String) :
    AbstractCoroutineContextElement(Key) {
    companion object Key :
        CoroutineContext.Key<WebSeatActivationLease>
}
