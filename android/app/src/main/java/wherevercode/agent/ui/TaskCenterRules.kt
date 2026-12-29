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

    fun localTasks(tasks: List<TaskRecord>, filter: Filter): List<TaskRecord> {
        val shown = tasks.filter { task ->
            when (filter) {
                Filter.QUEUE -> isQueueState(task.state)
                Filter.PENDING -> isPendingState(task.state)
                Filter.HISTORY -> task.state in HISTORY_STATES
            }
        }
        // 陈旧单不沉底：队列/待审批最旧优先，历史最新优先。
        return if (filter == Filter.HISTORY) shown.sortedByDescending { it.updatedAt }
        else shown.sortedBy { it.updatedAt }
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
 * Webhook 页双段规则：控制 → Webhook 一页，入站/出站两段。
 *
 * 入站走平台既有 `agent_channel_create_webhook` /
 * `agent_channel_list_webhooks` / `agent_channel_delete_webhook`；
 * 出站走服务端 `register_webhook_seat`（项目负责人专用）。
 * 本机入帖监听端口默认 [DEFAULT_PORT]，只接受
 * [MIN_PORT]–[MAX_PORT]（避开系统特权端口与 65535 以上无效值）。
 */
object WebhookPageRules {

    /** 登记接口已就绪（入站频道 Webhook + 出站席位登记）。 */
    const val registrationAvailable: Boolean = true

    const val DEFAULT_PORT: Int = 18745
    const val MIN_PORT: Int = 1024
    const val MAX_PORT: Int = 65535

    /** 出站事件范围（与服务端 register_webhook_seat 的 event_scopes 同词）。 */
    val eventScopes: List<Pair<String, String>> = listOf(
        "dispatch" to "派单",
        "review" to "审查",
        "rework" to "返工",
        "mention" to "提及",
    )

    fun isValidPort(port: Int): Boolean = port in MIN_PORT..MAX_PORT

    /** 表单端口文本 → 端口；空白回落默认端口，非法返回 null。 */
    fun parsePort(raw: String?): Int? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return DEFAULT_PORT
        val port = text.toIntOrNull() ?: return null
        return port.takeIf { isValidPort(it) }
    }

    /**
     * 出站端口文本 → 可选端口：空白 = null（不带端口，公网地址
     * 用默认 443/80；2026-12-12 实机默认补内网端口致唤醒必失败），
     * 非法返回 -1 哨兵由调用方报错。
     */
    fun parseOptionalPort(raw: String?): Int? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val port = text.toIntOrNull() ?: return -1
        return if (isValidPort(port)) port else -1
    }

    data class Section(
        val title: String,
        val subtitle: String,
        val actionLabel: String,
        val note: String,
    )

    val sections: List<Section> = listOf(
        Section(
            title = "入站 Webhook",
            subtitle = "外部系统往频道入帖（POST + HMAC 签名）",
            actionLabel = "新增入站登记",
            note = "创建后显示 POST 地址与一次性密钥；密钥只显示这一次。",
        ),
        Section(
            title = "出站 Webhook",
            subtitle = "任务/频道事件回调到外部系统（席位唤醒）",
            actionLabel = "新增出站登记",
            note = "登记走 register_webhook_seat；公网地址（如 Manus）端口留空，内网地址才填端口。",
        ),
    )
}
