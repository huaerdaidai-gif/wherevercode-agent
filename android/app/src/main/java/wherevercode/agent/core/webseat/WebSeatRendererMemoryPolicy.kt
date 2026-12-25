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

import kotlinx.coroutines.sync.Mutex
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.sync.withLock

object WebSeatRendererMemoryPolicy {
    /** 闲置超过此值回收 WebView（心跳唤醒不算使用）。 */
    const val IDLE_RECYCLE_MS: Long = 5 * 60_000L

    /** 提问结束时 WebView 年龄超过此值主动回收，下次懒重建。 */
    const val MAX_AGE_AFTER_ASK_MS: Long = 30 * 60_000L

    // ComponentCallbacks2 trim levels (ints kept local so the
    // policy stays pure JVM-testable without Android shadows).
    const val TRIM_RUNNING_MODERATE = 5
    const val TRIM_RUNNING_LOW = 10
    const val TRIM_RUNNING_CRITICAL = 15
    const val TRIM_UI_HIDDEN = 20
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
            trimLevel >= TRIM_COMPLETE
        ) {
            return Action.RECYCLE
        }
        if (trimLevel == TRIM_RUNNING_MODERATE ||
            trimLevel == TRIM_RUNNING_LOW
        ) {
            return Action.FREEZE
        }
        val lastUse = maxOf(lastUseAtMs, webViewCreatedAtMs)
        if (nowMs - lastUse >= IDLE_RECYCLE_MS) {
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
    private val mutex = Mutex()
    @Volatile var waitingCount: Int = 0
        private set
    @Volatile var activeCount: Int = 0
        private set

    suspend fun <T> run(block: suspend () -> T): T {
        waitingCount += 1
        var acquired = false
        try {
            return mutex.withLock {
                acquired = true
                waitingCount -= 1
                activeCount += 1
                try {
                    block()
                } finally {
                    activeCount -= 1
                }
            }
        } catch (t: Throwable) {
            // 未取得锁就取消：只扣自己的等待计数，不误扣他人。
            if (!acquired && waitingCount > 0) waitingCount -= 1
            throw t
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
