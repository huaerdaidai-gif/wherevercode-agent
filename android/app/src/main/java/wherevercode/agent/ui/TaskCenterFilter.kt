package wherevercode.agent.ui

import wherevercode.agent.rustcore.RustTaskBucket
import wherevercode.agent.rustcore.RustTaskStateRules

/**
 * 任务中心筛选口径，与 iOS TaskCenterFilter 保持一致。
 * 平台状态判定先经 Rust wc-task-core（RustTaskStateRules），
 * 核心无判定才回退本文件旧集合，避免页面和数据源各自维护一套状态集合。
 */
enum class TaskCenterScope(val label: String) {
    LOCAL("本地任务"),
    PLATFORM("平台任务"),
}

enum class TaskCenterFilter(val label: String) {
    ALL("全部"),
    QUEUE("队列"),
    PENDING_APPROVAL("待审批"),
    HISTORY("历史");

    fun matchesLocal(state: String): Boolean = when (this) {
        ALL -> true
        QUEUE -> state in setOf("queued", "assigned", "requeued", "working")
        PENDING_APPROVAL -> state in setOf("review", "rework", "blocked")
        HISTORY -> state in setOf("completed", "failed", "cancelled")
    }

    fun matchesPlatform(status: String): Boolean {
        if (this == ALL) return true
        // 真实任务路径先经 Rust wc-task-core 判定（parse + is_terminal，
        // 见 RustTaskStateRules）；核心无判定（旧壳状态/原生库不可用/
        // 绑定错误）才回退下面的旧 Kotlin 集合，新旧并存对照。
        // approved = 已批准未合 main（待合），归待审批突出，不埋历史。
        RustTaskStateRules.classifyPlatform(status)?.let { bucket ->
            return when (this) {
                QUEUE -> bucket == RustTaskBucket.QUEUE
                PENDING_APPROVAL -> bucket == RustTaskBucket.PENDING_APPROVAL
                HISTORY -> bucket == RustTaskBucket.HISTORY
                ALL -> true
            }
        }
        return when (this) {
            ALL -> true
            PENDING_APPROVAL -> status in setOf("needs_decision", "reviewing", "blocked", "approved")
            QUEUE -> status in setOf("queued", "claimed", "working", "in_progress")
            HISTORY -> status in setOf("completed", "done", "failed", "cancelled")
        }
    }

    companion object {
        /** 陈旧阈值：queued/reviewing/needs_decision/approved 超 24h 未推进。 */
        const val STALE_AFTER_SECONDS: Long = 24 * 60 * 60

        fun isStalePlatform(status: String, updatedAtEpochSeconds: Long, nowEpochSeconds: Long): Boolean {
            // 陈旧资格同样先问 Rust 核心，无判定回退旧集合。
            val eligible = RustTaskStateRules.staleEligible(status)
                ?: (status in setOf("queued", "reviewing", "needs_decision", "approved"))
            return eligible &&
                updatedAtEpochSeconds > 0 && nowEpochSeconds - updatedAtEpochSeconds > STALE_AFTER_SECONDS
        }

        /**
         * 标识文案：approved 待合状态始终可见（未超 24h、无时间戳也标待合），
         * 超 24h 再叠陈旧；其余状态仅陈旧时返回文案，否则 null。
         */
        fun staleLabel(status: String, updatedAtEpochSeconds: Long, nowEpochSeconds: Long): String? {
            if (!isStalePlatform(status, updatedAtEpochSeconds, nowEpochSeconds)) {
                return if (status == "approved") "待合" else null
            }
            val days = (nowEpochSeconds - updatedAtEpochSeconds) / 86400
            val age = if (days >= 1) "陈旧 ${days}天" else "陈旧超24h"
            return if (status == "approved") "待合 · $age" else age
        }
    }
}