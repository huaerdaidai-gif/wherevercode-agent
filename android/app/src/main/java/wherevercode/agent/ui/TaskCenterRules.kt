package wherevercode.agent.ui

import wherevercode.agent.core.task.TaskRecord
import wherevercode.agent.core.task.TaskStates

/**
 * 271 任务中心合一页规则（安卓与 iOS 对齐）：一页内本地/平台分段，
 * 每段含队列/待审批/历史三筛选。纯 JVM，可直接单测。
 *
 * 待审批口径（双端一致）：本地 = 工具审批待决（pendingApproval）
 * + 处于 review（待审核）的本地任务；平台 = 服务端 needs_decision
 * 计数（platformSummary.needsDecisionTasks），不拿本地数冒充。
 */
object TaskCenterRules {

    enum class Segment(val label: String) {
        LOCAL("本地"),
        PLATFORM("平台"),
    }

    enum class Filter(val label: String) {
        QUEUE("队列"),
        PENDING("待审批"),
        HISTORY("历史"),
    }

    /** 历史态：已结束的任务。 */
    val HISTORY_STATES: Set<String> = setOf("completed", "failed", "cancelled")

    /** 队列态：可认领（queued/requeued/rework）+ 进行中（assigned/working/blocked）。 */
    fun isQueueState(state: String): Boolean =
        TaskStates.isClaimable(state) || state in setOf("assigned", "working", "blocked")

    /** 待审批态（任务侧）：review 待审核。工具审批待决单独计数。 */
    fun isPendingState(state: String): Boolean = state == "review"

    fun localTasks(tasks: List<TaskRecord>, filter: Filter): List<TaskRecord> =
        tasks.filter { task ->
            when (filter) {
                Filter.QUEUE -> isQueueState(task.state)
                Filter.PENDING -> isPendingState(task.state)
                Filter.HISTORY -> task.state in HISTORY_STATES
            }
        }

    /** 本地待审批总数 = 工具审批待决（0/1）+ review 任务数。 */
    fun localPendingCount(tasks: List<TaskRecord>, hasPendingApproval: Boolean): Int =
        (if (hasPendingApproval) 1 else 0) + tasks.count { isPendingState(it.state) }

    /** 平台段计数：只认平台汇总；未拉到返回 null 显示「—」，不冒充。 */
    fun platformCount(
        summary: ConsoleSnapshot.PlatformSummary?,
        filter: Filter,
    ): Int? = summary?.let {
        when (filter) {
            Filter.QUEUE -> it.queuedTasks + it.workingTasks
            Filter.PENDING -> it.needsDecisionTasks + it.reviewingTasks
            // 平台历史总数服务端汇总未提供，诚实返回 null。
            Filter.HISTORY -> null
        }
    }
}

/**
 * 271 Webhook 页双段规则：控制 → Webhook 一页，入站/出站两段。
 *
 * 服务端登记接口尚未提供（已向协调席先报）：页面只展示双段结构与
 * 登记入口，登记动作诚实提示待服务端，绝不伪造登记成功或编造
 * 入站地址。接口就绪后把 [registrationAvailable] 翻转并接线。
 */
object WebhookPageRules {

    /** 服务端登记接口是否已就绪。 */
    const val registrationAvailable: Boolean = false

    data class Section(
        val title: String,
        val subtitle: String,
        val actionLabel: String,
        val pendingMessage: String,
    )

    val sections: List<Section> = listOf(
        Section(
            title = "入站 Webhook",
            subtitle = "外部系统回调平台，唤醒指定席位或频道",
            actionLabel = "新增入站登记",
            pendingMessage = "入站登记待服务端接口：登记接口尚未提供，暂不能生成入站地址",
        ),
        Section(
            title = "出站 Webhook",
            subtitle = "任务/频道事件回调到外部系统",
            actionLabel = "新增出站登记",
            pendingMessage = "出站登记待服务端接口：登记接口尚未提供，暂不能保存回调地址",
        ),
    )
}
