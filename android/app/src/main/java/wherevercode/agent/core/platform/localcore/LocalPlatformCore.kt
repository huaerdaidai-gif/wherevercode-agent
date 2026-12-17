package wherevercode.agent.core.platform.localcore

import java.util.UUID

/**
 * 平台集成阶段1·安卓本地平台核心（2026-12-18 Funk 令双端同期）。
 *
 * 现状复用：频道/任务的进程内账本已有 [wherevercode.agent.core.platform.LocalChannelService]
 * 与 TaskDispatchService（JSON 文件持久化），本核心不替代它们、不改其
 * 行为；它补的是方案阶段1要求的 SQLite 本地库底座——频道/消息/任务/
 * 席位/审计五表 + 建频道/发帖/派单/领单/approve 最小闭环，审批门与
 * 领单门原样移植服务端（server/platform.py）语义：
 *
 * - 审查单不许公开池自领：只有 assigned_reviewer 本人，或 coordinator
 *   正式派单（designated，pool_claimed=0）领取的席位才能领；
 *   coordinator 本人领取无指定审查人的审查单 = 正式自指派（落戳）。
 * - approve/changes_requested 只有 assigned_reviewer，或 coordinator
 *   正式派单领取者（pool_claimed=0 且为 assignee/claimed_by）可交；
 *   公开池领取不产生审查授权。执行者不能审自己交付的任务。
 * - 席位 tool_profile 字段保留（空=全量；worker_core/worker_review/
 *   worker_code/worker_chat/worker_full，与服务端 _WORKER_PROFILES 同名）。
 *
 * 本文件纯 Kotlin、无 Android 依赖：存储走 [LocalCoreStore] 接口，
 * 安卓实现是 [SqliteLocalCoreStore]（framework SQLite，无 Chaquopy、
 * 无新依赖）；[InMemoryLocalCoreStore] 供单测与契约对齐（iOS 同规格
 * Swift 实现以同一套契约测试为准）。
 *
 * 未做（阶段2+）：MCP 入站、UI 直连切换、旧 JSON 账本/小米12 数据
 * 迁移、令牌签发。身份只认调用方传入的 seatId——本机进程内调用的
 * 信任边界与 LocalPlatform.LOCAL_TOKEN 同口径，网络入站必须先经
 * 阶段2的鉴权层把外部凭证换成本地 seatId，不许直传。
 */

/** 本地核心错误：status/code 与服务端 PlatformError 同口径。 */
class LocalCoreException(
    message: String,
    val status: Int = 409,
    val code: String = "platform_error",
) : Exception(message)

object LocalCoreSpec {
    /** 工具档（与服务端 _WORKER_PROFILES 同名；空字符串=全量）。 */
    val TOOL_PROFILES = setOf(
        "", "worker_core", "worker_review", "worker_code",
        "worker_chat", "worker_full",
    )
    val SCOPES = setOf("agent", "coordinator", "owner")

    const val KIND_WORK = "work"
    const val KIND_REVIEW = "review"

    // 状态名与 TaskDispatchSpec / 服务端一致。
    const val QUEUED = "queued"
    const val CLAIMED = "claimed"
    const val REVIEWING = "reviewing"
    const val APPROVED = "approved"
    const val DONE = "done"
    const val CANCELLED = "cancelled"

    const val VERDICT_APPROVE = "approve"
    const val VERDICT_CHANGES = "changes_requested"
}

data class SeatRecord(
    val id: String,
    var name: String,
    /** 逗号分隔 scopes：agent / coordinator / owner。 */
    var scopes: String = "agent",
    var roles: String = "",
    /** 工具档：空=全量，其余见 [LocalCoreSpec.TOOL_PROFILES]。 */
    var toolProfile: String = "",
    var enabled: Boolean = true,
    val createdAt: Double,
) {
    fun hasScope(scope: String): Boolean =
        scopes.split(",").any { it.trim() == scope }
}

data class ChannelRecord(
    val id: String,
    var name: String,
    var kind: String = "channel",
    var joinPolicy: String = "restricted",
    var archived: Boolean = false,
    val createdBy: String,
    val createdAt: Double,
)

data class ChannelMemberRecord(
    val channelId: String,
    val seatId: String,
    var role: String = "member",
    val joinedAt: Double,
)

data class MessageRecord(
    val id: String,
    val channelId: String,
    val authorId: String,
    val authorName: String,
    val text: String,
    val replyTo: String? = null,
    val createdAt: Double,
)

data class CoreTaskRecord(
    val taskId: String,
    var channelId: String? = null,
    var kind: String = LocalCoreSpec.KIND_WORK,
    var parentId: String? = null,
    var title: String,
    var goal: String,
    var state: String = LocalCoreSpec.QUEUED,
    /** 正式派单的执行席位；null=公开池任务（work 可自领，review 不可）。 */
    var assigneeId: String? = null,
    var claimedById: String? = null,
    /** 指定审查人（审批门认这个，不认 claimed_by）。 */
    var assignedReviewerId: String? = null,
    /** 正式派单的 coordinator/owner；公开池任务为 null。 */
    var dispatchedById: String? = null,
    /** 1=公开池自领（不产生审查授权），0=正式派单领取。 */
    var poolClaimed: Boolean = false,
    var summary: String? = null,
    var verdict: String? = null,
    var feedback: String? = null,
    var reviewerId: String? = null,
    val createdBy: String,
    val createdAt: Double,
    var updatedAt: Double,
    var version: Int = 1,
)

data class AuditRecord(
    val seq: Long,
    val at: Double,
    val actorId: String?,
    val kind: String,
    val targetId: String?,
    val text: String,
)

/**
 * 存储接口：行级 CRUD + 事务。实现必须保证 [transaction] 内多步写
 * 原子（SQLite 实现用真事务；内存实现用同步块）。
 */
interface LocalCoreStore {
    fun <T> transaction(block: () -> T): T

    fun putSeat(seat: SeatRecord)
    fun seat(id: String): SeatRecord?
    fun seats(): List<SeatRecord>

    fun putChannel(channel: ChannelRecord)
    fun channel(id: String): ChannelRecord?
    fun channels(): List<ChannelRecord>

    fun putMember(member: ChannelMemberRecord)
    fun member(channelId: String, seatId: String): ChannelMemberRecord?
    fun members(channelId: String): List<ChannelMemberRecord>

    fun putMessage(message: MessageRecord)
    fun messages(channelId: String, limit: Int): List<MessageRecord>

    fun putTask(task: CoreTaskRecord)
    fun task(taskId: String): CoreTaskRecord?
    fun tasks(): List<CoreTaskRecord>

    fun appendAudit(at: Double, actorId: String?, kind: String, targetId: String?, text: String)
    fun audit(limit: Int): List<AuditRecord>
}

/** 内存实现：单测与契约对齐用，语义与 SQLite 实现一致（存副本防外改）。 */
class InMemoryLocalCoreStore : LocalCoreStore {
    private val lock = Any()
    private val seatRows = linkedMapOf<String, SeatRecord>()
    private val channelRows = linkedMapOf<String, ChannelRecord>()
    private val memberRows = linkedMapOf<Pair<String, String>, ChannelMemberRecord>()
    private val messageRows = mutableListOf<MessageRecord>()
    private val taskRows = linkedMapOf<String, CoreTaskRecord>()
    private val auditRows = mutableListOf<AuditRecord>()
    private var auditSeq = 0L

    override fun <T> transaction(block: () -> T): T = synchronized(lock) { block() }
    override fun putSeat(seat: SeatRecord) { synchronized(lock) { seatRows[seat.id] = seat.copy() } }
    override fun seat(id: String): SeatRecord? = synchronized(lock) { seatRows[id]?.copy() }
    override fun seats(): List<SeatRecord> = synchronized(lock) { seatRows.values.map { it.copy() } }
    override fun putChannel(channel: ChannelRecord) { synchronized(lock) { channelRows[channel.id] = channel.copy() } }
    override fun channel(id: String): ChannelRecord? = synchronized(lock) { channelRows[id]?.copy() }
    override fun channels(): List<ChannelRecord> = synchronized(lock) { channelRows.values.map { it.copy() } }
    override fun putMember(member: ChannelMemberRecord) {
        synchronized(lock) { memberRows[member.channelId to member.seatId] = member.copy() }
    }
    override fun member(channelId: String, seatId: String): ChannelMemberRecord? =
        synchronized(lock) { memberRows[channelId to seatId]?.copy() }
    override fun members(channelId: String): List<ChannelMemberRecord> =
        synchronized(lock) { memberRows.values.filter { it.channelId == channelId }.map { it.copy() } }
    override fun putMessage(message: MessageRecord) { synchronized(lock) { messageRows.add(message.copy()) } }
    override fun messages(channelId: String, limit: Int): List<MessageRecord> = synchronized(lock) {
        messageRows.filter { it.channelId == channelId }
            .sortedWith(compareBy({ it.createdAt }, { it.id })).takeLast(limit).map { it.copy() }
    }
    override fun putTask(task: CoreTaskRecord) { synchronized(lock) { taskRows[task.taskId] = task.copy() } }
    override fun task(taskId: String): CoreTaskRecord? = synchronized(lock) { taskRows[taskId]?.copy() }
    override fun tasks(): List<CoreTaskRecord> = synchronized(lock) { taskRows.values.map { it.copy() } }
    override fun appendAudit(at: Double, actorId: String?, kind: String, targetId: String?, text: String) {
        synchronized(lock) { auditRows.add(AuditRecord(++auditSeq, at, actorId, kind, targetId, text)) }
    }
    override fun audit(limit: Int): List<AuditRecord> =
        synchronized(lock) { auditRows.takeLast(limit).map { it.copy() } }
}

/**
 * 本地平台核心服务：建频道/发帖/派单/领单/提交/approve 最小闭环。
 * 所有写操作进审计表；拒绝路径（领单门/审批门）同样落审计再抛错，
 * 与服务端 _pending_claim_audit 口径一致。
 */
class LocalPlatformCore(
    private val store: LocalCoreStore,
    private val nowSeconds: () -> Double = { System.currentTimeMillis() / 1000.0 },
    private val newId: () -> String = { UUID.randomUUID().toString().replace("-", "") },
) {
    // ---- 席位 ----------------------------------------------------------

    @Synchronized
    fun registerSeat(
        id: String,
        name: String,
        scopes: String = "agent",
        toolProfile: String = "",
        roles: String = "",
    ): SeatRecord {
        val seatId = id.trim()
        require(seatId.isNotEmpty()) { "seat id 不能为空" }
        val profile = toolProfile.trim().lowercase()
        if (profile !in LocalCoreSpec.TOOL_PROFILES) {
            throw LocalCoreException(
                "tool_profile 只能是 " +
                    LocalCoreSpec.TOOL_PROFILES.filter { it.isNotEmpty() }.sorted().joinToString(" / ") +
                    " 或空（全量）",
                400, "invalid_tool_profile",
            )
        }
        val scopeSet = scopes.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if (scopeSet.isEmpty() || scopeSet.any { it !in LocalCoreSpec.SCOPES }) {
            throw LocalCoreException("scopes 无效：$scopes", 400, "invalid_scopes")
        }
        return tx {
            val existing = store.seat(seatId)
            val seat = SeatRecord(
                id = seatId,
                name = name.trim().ifEmpty { seatId },
                scopes = scopeSet.joinToString(","),
                roles = roles,
                toolProfile = profile,
                enabled = existing?.enabled ?: true,
                createdAt = existing?.createdAt ?: nowSeconds(),
            )
            store.putSeat(seat)
            audit(seatId, "seat_registered", seatId, "席位登记：${seat.name} scopes=${seat.scopes} tool_profile=${profile.ifEmpty { "(full)" }}")
            seat
        }
    }

    fun seat(id: String): SeatRecord? = store.seat(id)
    fun seats(): List<SeatRecord> = store.seats()

    private fun requireSeat(id: String): SeatRecord {
        val seat = store.seat(id)
            ?: throw LocalCoreException("席位不存在：$id", 404, "seat_not_found")
        if (!seat.enabled) throw LocalCoreException("席位已禁用：$id", 403, "seat_disabled")
        return seat
    }

    private fun isCoordinator(seat: SeatRecord): Boolean =
        seat.hasScope("coordinator") || seat.hasScope("owner")

    // ---- 频道 / 消息 -----------------------------------------------------

    @Synchronized
    fun createChannel(creatorId: String, name: String): ChannelRecord {
        val creator = requireSeat(creatorId)
        val channelName = name.trim()
        if (channelName.isEmpty()) throw LocalCoreException("频道名不能为空", 400, "invalid_name")
        return tx {
            val channel = ChannelRecord(
                id = newId(), name = channelName,
                createdBy = creator.id, createdAt = nowSeconds(),
            )
            store.putChannel(channel)
            store.putMember(ChannelMemberRecord(channel.id, creator.id, "owner", nowSeconds()))
            audit(creator.id, "channel_created", channel.id, "建频道：$channelName")
            channel
        }
    }

    @Synchronized
    fun addMember(actorId: String, channelId: String, seatId: String, role: String = "member"): ChannelMemberRecord {
        val actor = requireSeat(actorId)
        requireSeat(seatId)
        store.channel(channelId) ?: throw LocalCoreException("频道不存在", 404, "channel_not_found")
        val actorMember = store.member(channelId, actor.id)
        val privileged = isCoordinator(actor) || actorMember?.role in setOf("owner", "admin")
        if (!privileged) {
            throw LocalCoreException("只有频道 owner/admin 或 coordinator 能加成员", 403, "channel_member_forbidden")
        }
        return tx {
            val member = ChannelMemberRecord(channelId, seatId, role, nowSeconds())
            store.putMember(member)
            audit(actor.id, "channel_member_added", channelId, "加成员 $seatId role=$role")
            member
        }
    }

    fun channels(): List<ChannelRecord> = store.channels()
    fun members(channelId: String): List<ChannelMemberRecord> = store.members(channelId)

    @Synchronized
    fun postMessage(authorId: String, channelId: String, text: String, replyTo: String? = null): MessageRecord {
        val author = requireSeat(authorId)
        val body = text.trim()
        if (body.isEmpty()) throw LocalCoreException("消息不能为空", 400, "invalid_text")
        store.channel(channelId) ?: throw LocalCoreException("频道不存在", 404, "channel_not_found")
        if (store.member(channelId, author.id) == null && !isCoordinator(author)) {
            throw LocalCoreException("不在该频道内，不能发帖", 403, "channel_member_required")
        }
        return tx {
            val message = MessageRecord(
                id = newId(), channelId = channelId,
                authorId = author.id, authorName = author.name,
                text = body, replyTo = replyTo, createdAt = nowSeconds(),
            )
            store.putMessage(message)
            audit(author.id, "message_posted", channelId, "发帖 ${message.id}")
            message
        }
    }

    fun messages(channelId: String, limit: Int = 100): List<MessageRecord> =
        store.messages(channelId, limit.coerceIn(1, 500))

    // ---- 派单 ------------------------------------------------------------

    /**
     * 派单。assigneeId 非空 = 正式派单，只有 coordinator/owner 能派；
     * assigneeId 为空 = 公开池 work 任务，普通席可自领（pool_claimed=1）。
     * assignedReviewerId 在派单时落戳，审批门认它。
     */
    @Synchronized
    fun dispatchTask(
        dispatcherId: String,
        title: String,
        goal: String,
        assigneeId: String? = null,
        assignedReviewerId: String? = null,
        channelId: String? = null,
    ): CoreTaskRecord {
        val dispatcher = requireSeat(dispatcherId)
        if (title.trim().isEmpty() || goal.trim().isEmpty()) {
            throw LocalCoreException("title/goal 不能为空", 400, "invalid_task")
        }
        if (assigneeId != null) {
            requireSeat(assigneeId)
            if (!isCoordinator(dispatcher)) {
                throw LocalCoreException(
                    "正式派单只有 coordinator/owner 能派；普通席只能发公开池任务",
                    403, "dispatch_not_authorized",
                )
            }
        }
        if (assignedReviewerId != null) requireSeat(assignedReviewerId)
        if (channelId != null) {
            store.channel(channelId) ?: throw LocalCoreException("频道不存在", 404, "channel_not_found")
        }
        return tx {
            val task = CoreTaskRecord(
                taskId = newId(), channelId = channelId,
                kind = LocalCoreSpec.KIND_WORK,
                title = title.trim(), goal = goal.trim(),
                assigneeId = assigneeId,
                assignedReviewerId = assignedReviewerId,
                dispatchedById = if (assigneeId != null) dispatcher.id else null,
                createdBy = dispatcher.id,
                createdAt = nowSeconds(), updatedAt = nowSeconds(),
            )
            store.putTask(task)
            audit(
                dispatcher.id, "task_dispatched", task.taskId,
                "派单「${task.title}」assignee=${assigneeId ?: "(public pool)"} " +
                    "assigned_reviewer=${assignedReviewerId ?: "(none)"}",
            )
            task
        }
    }

    /**
     * coordinator 正式派审查：给 reviewing 的 work 任务指定审查人，
     * 落 assigned_reviewer 并开/更新 designated 审查子任务
     * （pool_claimed=0）。这是 approve 第二条合法路径的来源。
     */
    @Synchronized
    fun dispatchReview(coordinatorId: String, workTaskId: String, reviewerId: String): CoreTaskRecord {
        val coordinator = requireSeat(coordinatorId)
        requireSeat(reviewerId)
        if (!isCoordinator(coordinator)) {
            throw LocalCoreException("正式派审查只有 coordinator/owner 能派", 403, "dispatch_not_authorized")
        }
        return tx {
            val work = requireTask(workTaskId)
            if (work.kind != LocalCoreSpec.KIND_WORK || work.state != LocalCoreSpec.REVIEWING) {
                throw LocalCoreException("任务不在待审查状态，不能派审查", 409, "task_not_reviewing")
            }
            if (reviewerId == work.claimedById || reviewerId == work.assigneeId) {
                throw LocalCoreException("不能派执行者审查自己交付的任务（防自审）", 409, "self_review_forbidden")
            }
            work.assignedReviewerId = reviewerId
            touch(work)
            store.putTask(work)
            val review = openReviewLocked(work, reviewerId, coordinator.id)
            audit(coordinator.id, "review_dispatched", review.taskId, "coordinator 正式派审查给 $reviewerId（work=${work.taskId}）")
            review
        }
    }

    /** 开审查子任务（调用方须已在事务内）。已有未结审查子任务则复用并改派。 */
    private fun openReviewLocked(work: CoreTaskRecord, reviewerId: String, dispatchedBy: String?): CoreTaskRecord {
        val existing = store.tasks().firstOrNull {
            it.parentId == work.taskId && it.kind == LocalCoreSpec.KIND_REVIEW &&
                it.state in setOf(LocalCoreSpec.QUEUED, LocalCoreSpec.CLAIMED)
        }
        if (existing != null) {
            existing.assigneeId = reviewerId
            existing.assignedReviewerId = reviewerId
            existing.dispatchedById = dispatchedBy
            existing.poolClaimed = false
            if (existing.claimedById != null && existing.claimedById != reviewerId) {
                existing.claimedById = null
                existing.state = LocalCoreSpec.QUEUED
            }
            touch(existing)
            store.putTask(existing)
            return existing
        }
        val review = CoreTaskRecord(
            taskId = newId(), channelId = work.channelId,
            kind = LocalCoreSpec.KIND_REVIEW, parentId = work.taskId,
            title = "审查：${work.title}", goal = work.goal,
            assigneeId = reviewerId, assignedReviewerId = reviewerId,
            dispatchedById = dispatchedBy,
            createdBy = dispatchedBy ?: work.createdBy,
            createdAt = nowSeconds(), updatedAt = nowSeconds(),
        )
        store.putTask(review)
        return review
    }

    // ---- 领单 --------------------------------------------------------------

    @Synchronized
    fun claimTask(seatId: String, taskId: String): CoreTaskRecord {
        val seat = requireSeat(seatId)
        return tx {
            val task = requireTask(taskId)
            if (task.state == LocalCoreSpec.CLAIMED) {
                if (task.claimedById == seat.id) return@tx task // 幂等重领
                throw LocalCoreException("任务已被别人领走", 409, "task_state_claimed")
            }
            if (task.state != LocalCoreSpec.QUEUED) {
                throw LocalCoreException("任务不在可领取状态：${task.state}", 409, "task_not_claimable")
            }
            when (task.kind) {
                LocalCoreSpec.KIND_REVIEW -> claimReviewLocked(seat, task)
                else -> {
                    if (task.assigneeId != null && task.assigneeId != seat.id) {
                        audit(seat.id, "claim_refused_designated", task.taskId, "正式派单任务只有被派席位能领")
                        throw LocalCoreException("正式派单任务只有被派席位能领取", 403, "claim_not_authorized")
                    }
                    task.poolClaimed = task.assigneeId == null
                }
            }
            task.state = LocalCoreSpec.CLAIMED
            task.claimedById = seat.id
            touch(task)
            store.putTask(task)
            audit(seat.id, "task_claimed", task.taskId, "领单 kind=${task.kind} pool_claimed=${if (task.poolClaimed) 1 else 0}")
            task
        }
    }

    /** 审查单领单门（服务端 claim gate 原样）：防自审 + 公开池自领拒绝。 */
    private fun claimReviewLocked(seat: SeatRecord, task: CoreTaskRecord) {
        val parent = task.parentId?.let { store.task(it) }
            ?: run {
                audit(seat.id, "claim_refused_orphan_review", task.taskId, "审查单找不到父任务，fail closed")
                throw LocalCoreException("审查单找不到父任务，无法证明不是自审，已拒绝领取", 409, "orphan_review")
            }
        if (seat.id == parent.assigneeId || seat.id == parent.claimedById) {
            audit(seat.id, "claim_refused_self_review", task.taskId, "不能审查自己交付的任务（防自审）")
            throw LocalCoreException("不能领取自己交付的审查单（防自审）", 409, "self_review_forbidden")
        }
        val assigned = setOfNotNull(task.assignedReviewerId, parent.assignedReviewerId)
        val designated = task.assigneeId == seat.id && task.dispatchedById != null
        if (seat.id in assigned || designated) {
            task.poolClaimed = false
            return
        }
        if (isCoordinator(seat) && assigned.isEmpty()) {
            // coordinator 正式自指派：落戳 assigned_reviewer，不是公开池自领。
            task.assignedReviewerId = seat.id
            task.assigneeId = seat.id
            task.dispatchedById = seat.id
            task.poolClaimed = false
            parent.assignedReviewerId = seat.id
            touch(parent)
            store.putTask(parent)
            audit(seat.id, "review_coordinator_self_assigned", task.taskId, "coordinator 正式自指派为审查人")
            return
        }
        audit(
            seat.id, "claim_refused_review_not_authorized", task.taskId,
            "公开池自领不许，只有指定审查人或 coordinator 正式派单才能领",
        )
        throw LocalCoreException(
            "审查单不许公开池自领：只有指定审查人或经 coordinator 正式派单的席位才能领取",
            403, "review_claim_not_authorized",
        )
    }

    // ---- 提交 / approve -----------------------------------------------------

    /** 执行者提交 work：有指定审查人则进 reviewing 并开审查子任务，否则 done。 */
    @Synchronized
    fun submitTask(seatId: String, taskId: String, summary: String): CoreTaskRecord {
        val seat = requireSeat(seatId)
        if (summary.trim().isEmpty()) throw LocalCoreException("summary 不能为空", 400, "invalid_summary")
        return tx {
            val task = requireTask(taskId)
            if (task.kind != LocalCoreSpec.KIND_WORK) {
                throw LocalCoreException("审查单请用 approve 交 verdict，不要用 submit", 409, "use_verdict_for_review_tasks")
            }
            if (task.state != LocalCoreSpec.CLAIMED || task.claimedById != seat.id) {
                throw LocalCoreException("只有领取者能提交进行中的任务", 409, "task_not_owned")
            }
            task.summary = summary.trim()
            val reviewer = task.assignedReviewerId
            if (reviewer != null) {
                task.state = LocalCoreSpec.REVIEWING
                touch(task)
                store.putTask(task)
                val review = openReviewLocked(task, reviewer, task.dispatchedById)
                audit(seat.id, "task_submitted", task.taskId, "提交进审查，审查单=${review.taskId} assigned_reviewer=$reviewer")
            } else {
                task.state = LocalCoreSpec.DONE
                task.claimedById = null
                touch(task)
                store.putTask(task)
                audit(seat.id, "task_submitted", task.taskId, "提交完成（无指定审查人）")
            }
            task
        }
    }

    /**
     * 交审查结论。审批门：只有 assigned_reviewer 本人，或 coordinator
     * 正式派单领取者（pool_claimed=0 且为 assignee/claimed_by）可交；
     * 公开池领取、频道成员身份、coordinator scope 本身都不构成授权。
     */
    @Synchronized
    fun approveTask(
        seatId: String,
        reviewTaskId: String,
        verdict: String = LocalCoreSpec.VERDICT_APPROVE,
        feedback: String = "",
    ): CoreTaskRecord {
        val seat = requireSeat(seatId)
        if (verdict !in setOf(LocalCoreSpec.VERDICT_APPROVE, LocalCoreSpec.VERDICT_CHANGES)) {
            throw LocalCoreException("verdict 只能是 approve 或 changes_requested", 400, "invalid_verdict")
        }
        return tx {
            val review = requireTask(reviewTaskId)
            if (review.kind != LocalCoreSpec.KIND_REVIEW) {
                throw LocalCoreException("开发任务请用 submit 交 summary，不要用 verdict", 409, "use_submit_for_work_tasks")
            }
            if (review.state != LocalCoreSpec.CLAIMED || review.claimedById != seat.id) {
                throw LocalCoreException("只有已领取该审查单的席位能交结论", 409, "task_not_owned")
            }
            val work = review.parentId?.let { store.task(it) }
                ?: throw LocalCoreException("审查单找不到父任务，已拒绝结论", 409, "orphan_review")
            if (seat.id == work.assigneeId || seat.id == work.claimedById) {
                audit(seat.id, "verdict_refused_self_review", review.taskId, "执行者不能给自己交付的任务交结论")
                throw LocalCoreException("不能审查自己交付的任务（防自审）", 409, "self_review_forbidden")
            }
            val assigned = setOfNotNull(review.assignedReviewerId, work.assignedReviewerId)
            val designated = !review.poolClaimed &&
                seat.id in setOfNotNull(review.assigneeId, review.claimedById)
            if (seat.id !in assigned && !designated) {
                audit(
                    seat.id, "verdict_refused_not_authorized", review.taskId,
                    "没有本任务的审查授权：公开池领取不产生审查授权",
                )
                throw LocalCoreException(
                    "没有本任务的审查授权：只有指定审查人或经 coordinator 正式派单领取的审查席位才能提交结论",
                    403, "review_not_authorized",
                )
            }
            review.state = LocalCoreSpec.DONE
            review.verdict = verdict
            review.feedback = feedback
            review.reviewerId = seat.id
            review.claimedById = null
            touch(review)
            store.putTask(review)
            if (work.state == LocalCoreSpec.REVIEWING) {
                work.verdict = verdict
                work.feedback = feedback
                work.reviewerId = seat.id
                if (verdict == LocalCoreSpec.VERDICT_APPROVE) {
                    work.state = LocalCoreSpec.APPROVED
                    work.claimedById = null
                } else {
                    // 打回返工：回 queued，保留原执行者为 assignee 以便重领。
                    work.state = LocalCoreSpec.QUEUED
                    work.assigneeId = work.claimedById ?: work.assigneeId
                    work.claimedById = null
                    work.poolClaimed = false
                }
                touch(work)
                store.putTask(work)
            }
            audit(seat.id, "verdict", review.taskId, "审查结论：$verdict（work=${work.taskId}）$feedback")
            review
        }
    }

    fun task(taskId: String): CoreTaskRecord? = store.task(taskId)
    fun tasks(): List<CoreTaskRecord> = store.tasks()
    fun auditTrail(limit: Int = 200): List<AuditRecord> = store.audit(limit.coerceIn(1, 1000))


    // 拒绝审计不能随事务回滚消失（服务端 _pending_claim_audit 同口径）：
    // 事务内 audit 先排队，成功时在事务内落盘，抛错回滚后只补落
    // *_refused_* 审计。公开写方法 @Synchronized 保证排队不串话。
    private data class PendingAudit(val actorId: String?, val kind: String, val targetId: String?, val text: String)
    private val pendingAudits = mutableListOf<PendingAudit>()
    private var inTx = false

    private fun <T> tx(block: () -> T): T {
        check(!inTx) { "LocalPlatformCore 事务不可嵌套" }
        inTx = true
        try {
            val result = store.transaction {
                val r = block()
                pendingAudits.forEach {
                    store.appendAudit(nowSeconds(), it.actorId, it.kind, it.targetId, it.text)
                }
                pendingAudits.clear()
                r
            }
            return result
        } catch (e: Exception) {
            pendingAudits.filter { "_refused_" in it.kind }.forEach {
                store.appendAudit(nowSeconds(), it.actorId, it.kind, it.targetId, it.text)
            }
            pendingAudits.clear()
            throw e
        } finally {
            inTx = false
        }
    }

    private fun requireTask(taskId: String): CoreTaskRecord =
        store.task(taskId) ?: throw LocalCoreException("任务不存在", 404, "task_not_found")

    private fun touch(task: CoreTaskRecord) {
        task.updatedAt = nowSeconds()
        task.version += 1
    }

    private fun audit(actorId: String?, kind: String, targetId: String?, text: String) {
        if (inTx) pendingAudits.add(PendingAudit(actorId, kind, targetId, text))
        else store.appendAudit(nowSeconds(), actorId, kind, targetId, text)
    }
}
