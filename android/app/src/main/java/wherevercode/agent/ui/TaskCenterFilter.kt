package wherevercode.agent.ui

/**
 * 任务中心筛选口径，与 iOS TaskCenterFilter 保持一致。
 * 纯函数，避免页面和数据源各自维护一套状态集合。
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

    fun matchesPlatform(status: String): Boolean = when (this) {
        ALL -> true
        PENDING_APPROVAL -> status in setOf("needs_decision", "reviewing", "blocked")
        QUEUE -> status in setOf("queued", "claimed", "working", "in_progress")
        HISTORY -> status in setOf("completed", "done", "approved", "failed", "cancelled")
    }
}
