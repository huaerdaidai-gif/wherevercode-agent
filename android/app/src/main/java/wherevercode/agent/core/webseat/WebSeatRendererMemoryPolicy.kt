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

object WebSeatRendererMemoryPolicy {
    /** 闲置超过此值回收 WebView（心跳唤醒不算使用）。 */
    const val IDLE_RECYCLE_MS: Long = 20 * 60_000L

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
     *   UI_HIDDEN（熄屏/退后台）不回收——值班腿熄屏要答话，
     *   这是已通路径，不动；且 UI_HIDDEN 状态持续期间，
     *   后续心跳的闲置回收同样豁免（uiHidden=true），
     *   否则熄屏 20 分钟后心跳扫闲置仍会回收值班腿，
     *   豁免形同虚设。回前台/提问清 uiHidden 后恢复闲置
     *   回收计时（lastUse 不被后台 probe/心跳刷新）。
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
        if (uiHidden || trimLevel == TRIM_UI_HIDDEN) {
            return Action.NONE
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
