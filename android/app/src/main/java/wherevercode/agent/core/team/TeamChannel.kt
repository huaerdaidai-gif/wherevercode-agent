package wherevercode.agent.core.team

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import wherevercode.agent.brain.BrainKind
import wherevercode.agent.core.agent.AgentRecord
import wherevercode.agent.core.agent.ChannelParticipant

/**
 * P3 团队频道（2026-11-11）：只读扇出 + 有界团队聊天的规则与模型。
 *
 * 依据：多 Agent 调研 P3 节（`research_notes/multi-agent-team-execution-20261111-1039`）
 * 与老项目对照 P3 节（`wherevercode-old-project-results/DELIVERY.md`）。
 * 收敛结论是“一个总调度 + 一次性隔离子 Agent、建议-only”，老项目
 * 群聊后端真跑过，但缺两样东西，本文件补的就是这两样：
 * ① 扇出的结构化形态（只读分支 + 摘要回执，不并行写）；
 * ② 不自动派活的围栏（群消息绝不自动触发派活；派发只走用户显式
 * 动作，见下方「频道补全一期」口径）。
 *
 * 范围改（maintainer 2026-11-11 22:19）：频道成员不再是 2–3 位，而是
 * App 注册表里的**全部 Agent**。设备 Agent（Codex、CodeBuddy、
 * agy、Example Agent 等）与云端 Agent（Manus）没有端点客户端、不能
 * 直接进端点频道——调度器当它们的代理（[ChannelAgentRelay]）：
 * 频道里 @ 它们的消息由调度器中转到各自的 Hand/API，它们的回复
 * 再回流进频道。平台 Agent（Example Agent 等）是端点直连成员，消息直达，
 * 不走代理。
 *
 * “有界”现在的意思：消息上限 4000 字（与平台/iOS 统一）、轮次上限
 * （3 轮）、频道不执行代码、只读扇出 ≤5——不再是成员数上限。
 *
 * 围栏是结构性的，不是文案：扇出走 [TeamFanoutRunner]，它只调
 * [wherevercode.agent.core.mcp.RemoteAgentChatPort.runAgent] 读一次
 * 摘要，不建 P0 任务、不碰 TaskStore、不写文件；中转走
 * [ChannelAgentRelay]，同样只做一次聊天调用、不建任务、不写文件。
 *
 * 频道补全一期口径（2026-11-20 定版，supersede 旧「建议-only」）：
 * 频道本身不执行代码——@ 提及只提醒、不直达执行；频道**可以**派发
 * 任务，但只能是用户显式动作：输入栏「作为任务发送」或每条消息的
 * 「转为正式任务」，两条路都先打开创建任务表单、用户确认后才建单，
 * 派发后频道内留一张任务卡回显（[ChannelTaskCard]）。频道页仍没有
 * 改任务状态、认领、标记完成的入口——那些都在任务侧。
 *
 * 不做：对等 swarm、自由群聊、LLM 经理、A2A、默认多 Agent。
 */
object TeamChatLimits {
    /** 一轮讨论的轮次上限（用户每发一条消息计一轮；到顶后须点“开始新一轮”）。 */
    const val MAX_ROUNDS: Int = 3

    /** 一条频道消息最长 4000 字（频道补全一期统一口径：与平台服务端、iOS 同值）。 */
    const val MAX_MESSAGE_CHARS: Int = 4000

    /** 一次只读扇出的分支上限（调研：扇出 ≤5）。 */
    const val MAX_FANOUT_BRANCHES: Int = 5

    /** 一个分支回执摘要最多收 2000 字（再长只截断、不丢分支）。 */
    const val FANOUT_SUMMARY_CHARS: Int = 2000

    /** 一个分支的等待上限（秒；与 RemoteAgentChatPort.runAgent 默认一致）。 */
    const val FANOUT_TIMEOUT_SECONDS: Long = 300L

    /** 一次 @ 中转的等待上限（秒；与 runAgent / Manus runChat 的等待口径一致）。 */
    const val RELAY_TIMEOUT_SECONDS: Long = 300L

    /** 一条中转回流的回复最多贴 2000 字（再长只截断、不丢回复）。 */
    const val RELAY_REPLY_CHARS: Int = 2000
}

/**
 * 频道消息 → 正式任务的目标文案（频道补全一期·显式派发）：带上来源
 * 发送者，正文原样保留；用户在创建任务表单里还能再改。与 iOS
 * 「转为正式任务」的说明文案同格式。
 */
fun channelTaskGoal(senderName: String, text: String): String {
    val sender = senderName.trim().ifBlank { "未知" }
    return "来自团队频道 (@$sender)：${text.trim()}"
}

/**
 * 频道里的一张任务卡：从频道显式派发的回显卡与「关联任务」关联出的
 * 关联卡同账。关联卡带任务本体字段（taskId/状态/负责人/轮次），卡面
 * 渲染时以任务服务的实时状态为准（快照字段只作离线回退）；任务本体
 * 与状态变更都在任务列表里，频道内不改状态。卡按频道落盘持久化
 * （[ChannelTaskCardStore]），重启不丢。
 */
data class ChannelTaskCard(
    val goal: String,
    val createdAtSeconds: Double = 0.0,
    /** 关联的派单任务 id；空＝频道派发回显卡（无任务本体可跳）。 */
    val taskId: String = "",
    val state: String = "",
    val stateLabel: String = "",
    val assigneeName: String = "",
    val round: Int = 0,
    /** 关联动作的来源消息 id（消息长按关联时记）；空＝从任务分节关联。 */
    val sourceMessageId: String = "",
)

/**
 * 频道任务卡的本机持久化（全量对齐批一）：按频道存卡，文件 =
 * filesDir/channel_linked_tasks.json，结构
 * {"channels": {"<channelId>": [ {card}, ... ] }}。读写失败一律降级
 * 处理（读空、写静默），不许让一张卡把频道页打挂。
 */
object ChannelTaskCardStore {
    private const val FILE_NAME = "channel_linked_tasks.json"

    fun fileIn(filesDir: File): File = File(filesDir, FILE_NAME)

    fun load(file: File): MutableMap<String, MutableList<ChannelTaskCard>> {
        val out = mutableMapOf<String, MutableList<ChannelTaskCard>>()
        try {
            if (!file.exists()) return out
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val channels = root.optJSONObject("channels") ?: return out
            val keys = channels.keys()
            while (keys.hasNext()) {
                val channelId = keys.next()
                val arr = channels.optJSONArray(channelId) ?: continue
                val cards = mutableListOf<ChannelTaskCard>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    cards += ChannelTaskCard(
                        goal = o.optString("goal"),
                        createdAtSeconds = o.optDouble("created_at", 0.0),
                        taskId = o.optString("task_id"),
                        state = o.optString("state"),
                        stateLabel = o.optString("state_label"),
                        assigneeName = o.optString("assignee_name"),
                        round = o.optInt("round", 0),
                        sourceMessageId = o.optString("source_message_id"),
                    )
                }
                out[channelId] = cards
            }
        } catch (_: Exception) {
            return out
        }
        return out
    }

    fun save(file: File, byChannel: Map<String, List<ChannelTaskCard>>) {
        try {
            val channels = JSONObject()
            for ((channelId, cards) in byChannel) {
                val arr = JSONArray()
                for (card in cards) {
                    arr.put(
                        JSONObject()
                            .put("goal", card.goal)
                            .put("created_at", card.createdAtSeconds)
                            .put("task_id", card.taskId)
                            .put("state", card.state)
                            .put("state_label", card.stateLabel)
                            .put("assignee_name", card.assigneeName)
                            .put("round", card.round)
                            .put("source_message_id", card.sourceMessageId),
                    )
                }
                channels.put(channelId, arr)
            }
            file.writeText(
                JSONObject().put("channels", channels).toString(),
                Charsets.UTF_8,
            )
        } catch (_: Exception) {
            // 落盘失败不冒泡：最多丢这一次持久化，频道功能不受影响。
        }
    }
}

/**
 * 频道已移除文件落盘（全量对齐批二）：文件列表由消息 attachmentRef
 * 重聚合，只删内存会在重进时恢复——已移除的消息 id 按频道落盘，
 * 聚合时过滤。文件 filesDir/channel_removed_files.json，结构
 * {"channels": {"<channelId>": ["<messageId>", ...]}}。读写失败降级。
 */
object ChannelRemovedFilesStore {
    private const val FILE_NAME = "channel_removed_files.json"

    fun fileIn(filesDir: File): File = File(filesDir, FILE_NAME)

    fun load(file: File): MutableMap<String, MutableSet<String>> {
        val out = mutableMapOf<String, MutableSet<String>>()
        try {
            if (!file.exists()) return out
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val channels = root.optJSONObject("channels") ?: return out
            val keys = channels.keys()
            while (keys.hasNext()) {
                val channelId = keys.next()
                val arr = channels.optJSONArray(channelId) ?: continue
                val ids = mutableSetOf<String>()
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotBlank() }?.let { ids += it }
                }
                out[channelId] = ids
            }
        } catch (_: Exception) {
            return out
        }
        return out
    }

    fun save(file: File, byChannel: Map<String, Set<String>>) {
        try {
            val channels = JSONObject()
            for ((channelId, ids) in byChannel) {
                val arr = JSONArray()
                for (id in ids) arr.put(id)
                channels.put(channelId, arr)
            }
            file.writeText(
                JSONObject().put("channels", channels).toString(),
                Charsets.UTF_8,
            )
        } catch (_: Exception) {
            // 落盘失败不冒泡：最多丢这一次持久化，频道功能不受影响。
        }
    }
}

/** 频道页的一位成员（本机 App 打头 + 注册表里的全部 Agent）。 */
data class TeamChannelMember(
    val agentId: String,
    val displayName: String,
    val isLocalApp: Boolean = false,
    /** 平台 Agent（端点直连成员，消息直达，不走代理中转）。 */
    val isPlatformAgent: Boolean = false,
    /** 平台口径的「本机自己」（participants 的 is_self）：本机凭证在频道里的身份。 */
    val isSelf: Boolean = false,
    /** 平台口径的频道角色（owner / coordinator / member）；本地合成行默认 member。 */
    val role: String = "member",
    /** 平台聚合在线状态（席位实例登记）：online / background / offline；无数据时为 null。 */
    val presenceState: String? = null,
    /**
     * 稳定席位 id（D02 去重键）：平台身份优先。网页席位的本地镜像
     * agentId 是 `webseat-<seatId>`、平台参与者 id 是 `<seatId>`
     * （如 webseat-claude-web / claude-web），两者是同一席位，
     * 名单合并与私聊候选必须按此键去重，不能只比 agentId。
     */
    val stableSeatId: String = agentId,
)

/** 席位 id 归一化：剥掉本地镜像前缀 `webseat-`，其余原样（trim 后）。 */
fun canonicalSeatId(agentId: String): String = agentId.trim().removePrefix("webseat-")

/** 频道角色的中文标签；成员档不加后缀返回空串。 */
fun channelRoleLabel(role: String): String = when (role) {
    "owner" -> "创建者"
    "coordinator" -> "协调员"
    "member" -> "成员"
    else -> ""
}

/** 临时提示的默认停留时长（毫秒）。 */
const val TRANSIENT_NOTICE_TTL_MS: Long = 5_000

/**
 * 临时提示可见性（2026-11-22 定版口径：状态只在异常时短暂出现）：
 * 通知自首次出现起 [ttlMs] 内可见，过期即隐；同一条通知持续刷新
 * 不续时（firstSeen 不变），新通知以自己的 firstSeen 重新计时。
 */
fun transientNoticeVisible(
    text: String?,
    firstSeenAtMs: Long,
    nowMs: Long,
    ttlMs: Long = TRANSIENT_NOTICE_TTL_MS,
): Boolean =
    !text.isNullOrBlank() && firstSeenAtMs > 0 && nowMs - firstSeenAtMs in 0 until ttlMs

/** 只读扇出的候选 Agent（由调用方从 Agent 记录解析出 RemoteTarget 再传进来）。 */
data class FanoutCandidate(
    val agentId: String,
    val deviceId: String?,
    val displayName: String,
)

/** [TeamChatRules.selectFanoutTargets] 的结果：选中的 + 因上限落选的个数。 */
data class FanoutSelection(
    val selected: List<FanoutCandidate>,
    val dropped: Int,
)

object TeamChatRules {

    /**
     * 校验一条待发的频道消息。返回 null = 可发；否则返回要显示给用户
     * 的中文原因。轮次上限按调用方传入的本会话已发轮次数算。
     */
    fun validatePost(text: String, roundsUsed: Int): String? {
        if (text.isBlank()) return "消息不能为空。"
        if (text.length > TeamChatLimits.MAX_MESSAGE_CHARS) {
            return "消息太长（${text.length}/${TeamChatLimits.MAX_MESSAGE_CHARS} 字），" +
                "请拆短再发。"
        }
        if (roundsUsed >= TeamChatLimits.MAX_ROUNDS) {
            return "本轮讨论已到 ${TeamChatLimits.MAX_ROUNDS} 轮上限，" +
                "请点“开始新一轮”再继续。"
        }
        return null
    }

    /**
     * 从候选里挑最多 [maxBranches] 个扇出分支。
     * 口径：先按设备去重（每台设备先取一个候选），再按原顺序补满——
     * 同一台设备上的两个 Agent 看的是同一份代码，重复扇出没有意义；
     * 顺序即调用方给的顺序（通常是成员列表顺序），不另造排序分。
     * deviceId 为 null 的候选（本机）自成一组。
     */
    fun selectFanoutTargets(
        candidates: List<FanoutCandidate>,
        maxBranches: Int = TeamChatLimits.MAX_FANOUT_BRANCHES,
    ): FanoutSelection {
        if (maxBranches <= 0) return FanoutSelection(emptyList(), candidates.size)
        val selected = mutableListOf<FanoutCandidate>()
        val seenDevices = mutableSetOf<String?>()
        for (candidate in candidates) {
            if (selected.size >= maxBranches) break
            if (candidate.deviceId !in seenDevices) {
                seenDevices += candidate.deviceId
                selected += candidate
            }
        }
        if (selected.size < maxBranches) {
            for (candidate in candidates) {
                if (selected.size >= maxBranches) break
                if (candidate !in selected) selected += candidate
            }
        }
        return FanoutSelection(selected, candidates.size - selected.size)
    }

    /**
     * 拼发给每个分支的只读简报。只读指令写进简报正文（分支 Agent 看到
     * 的第一行就是约束），结构保证见本文件头：Runner 不建任务、不写文件。
     */
    fun buildFanoutBrief(question: String, taskTitle: String?, taskGoal: String?): String {
        val context = when {
            !taskTitle.isNullOrBlank() && !taskGoal.isNullOrBlank() ->
                "任务“$taskTitle”：$taskGoal"
            !taskTitle.isNullOrBlank() -> "任务“$taskTitle”"
            !taskGoal.isNullOrBlank() -> "任务：$taskGoal"
            else -> "没有关联任务，只问下面这个问题"
        }
        return "[只读咨询] $question\n（$context）\n" +
            "只读：不要改任何文件、不要认领任务、不要提交结果。" +
            "只返回不超过 500 字的摘要，并引用证据（文件名/行号）。"
    }

    /**
     * 拼 @ 中转时发给被 @ Agent 的转达正文：说明这是频道里的一条
     * @ 消息、不是派活。只回短回复，不改文件、不建任务、不认领——
     * 建议-only 的围栏同样写进正文（结构保证见本文件头）。
     */
    fun buildRelayBrief(senderName: String, text: String): String =
        "[团队频道 @ 转达] $senderName 在频道里 @ 了你：\n$text\n" +
            "只回一段短回复，不要改任何文件、不要建任务、不要认领派活；" +
            "你的回复会原样贴回频道。"
}

/**
 * 频道成员表：本机 App 打头 + 注册表里的全部 Agent（maintainer 2026-11-11
 * 22:19：全部 Agent 拉入频道，不只 2–3 个）。
 *
 * 纯函数，不读 store：调用方传 [AgentStore.listAgents()] 的结果。
 * 顺序即注册表顺序（与 Agent 页一致，不另造排序）；按 agentId 去重，
 * 注册表为准；平台 Agent（brainKind == PLATFORM_AGENT）标出来——
 * 它是端点直连成员，消息直达，中转时跳过它。
 */
fun buildChannelMembers(agents: List<AgentRecord>): List<TeamChannelMember> {
    val members = mutableListOf(
        TeamChannelMember(agentId = "local-app", displayName = "WhereverCode Agent", isLocalApp = true),
    )
    val seen = mutableSetOf("local-app")
    // Agent 开关（2026-11-12）：停用的 Agent 不进频道（成员表里不出现，
    // 也不参与 @ 中转）；记录本身不删，重新启用后下一刷新即回来（热插拔）。
    for (agent in agents) {
        if (!agent.enabled) continue
        // D02：按稳定席位 id 去重——同一席位的本地镜像
        // （webseat-claude-web，platformAgentId=claude-web）与平台
        // 记录（claude-web）只留一条。
        val stableSeatId = agent.platformAgentId?.trim()?.takeIf { it.isNotEmpty() }
            ?: canonicalSeatId(agent.agentId)
        if (!seen.add(canonicalSeatId(stableSeatId))) continue
        members += TeamChannelMember(
            agentId = agent.agentId,
            displayName = agent.displayName,
            isLocalApp = false,
            isPlatformAgent = agent.brainKind == BrainKind.PLATFORM_AGENT,
            stableSeatId = stableSeatId,
        )
    }
    return members
}

/**
 * 把平台口径的频道成员并进本地成员表（统一口径：私聊只给频道成员，
 * 名单 = 频道全体成员）。
 *
 * [participants] 是平台 `agent_channel_list` 给当前频道的参与者名单
 * （平台为准，与 iOS 的 participantDetails 同源）：本地已有的按
 * agentId 保留本地条目（本机 App 行、本地显示名优先），平台独有的
 * 按平台顺序追加在后、标 [TeamChannelMember.isPlatformAgent]（端点
 * 直连成员）。纯函数：去重、保序都在这里，调用方只管传两份名单。
 */
fun mergePlatformChannelMembers(
    local: List<TeamChannelMember>,
    participants: List<ChannelParticipant>,
): List<TeamChannelMember> {
    // D02 防线：本地表先按稳定席位 id 去重（镜像 webseat-x 与
    // 平台 x 同席只留先到的一条），索引同时登记 agentId、
    // stableSeatId 与两者的归一化形，平台参与者任一形命中即合并。
    val merged = mutableListOf<TeamChannelMember>()
    val indexById = HashMap<String, Int>()
    fun register(member: TeamChannelMember, idx: Int) {
        indexById.putIfAbsent(member.agentId, idx)
        indexById.putIfAbsent(member.stableSeatId, idx)
        indexById.putIfAbsent(canonicalSeatId(member.agentId), idx)
        indexById.putIfAbsent(canonicalSeatId(member.stableSeatId), idx)
    }
    for (member in local) {
        if (indexById.containsKey(member.agentId) ||
            indexById.containsKey(canonicalSeatId(member.stableSeatId))
        ) {
            continue
        }
        register(member, merged.size)
        merged += member
    }
    for (participant in participants) {
        val idx = indexById[participant.agentId]
            ?: indexById[canonicalSeatId(participant.agentId)]
        if (idx != null) {
            // 平台 is_self 是「本机在平台上的身份」的真值信号：本地同 id
            // 条目保留在前、显示名不被覆盖，但 self 标记必须回写——否则
            // 私聊名单排不掉自己（2026-11-21 验收实证：名单混进 app-qa）。
            // 角色同样以平台为准回写（角色管理 UI 与徽标都读它）。
            var entry = merged[idx]
            // 镜像别名命中时把 agentId 归一到稳定席位 id：私聊
            // 发起用的是平台 id（claude-web），不是本地镜像 id
            // （webseat-claude-web）。
            val canonicalId = canonicalSeatId(participant.agentId)
            if (entry.agentId != canonicalId &&
                (canonicalSeatId(entry.agentId) == canonicalId ||
                    canonicalSeatId(entry.stableSeatId) == canonicalId)
            ) {
                entry = entry.copy(agentId = canonicalId, stableSeatId = canonicalId)
            }
            if (participant.isSelf && !entry.isSelf) {
                entry = entry.copy(isSelf = true)
            }
            val platformRole = participant.role?.takeIf { it.isNotBlank() }
            if (platformRole != null && entry.role != platformRole) {
                entry = entry.copy(role = platformRole)
            }
            if (participant.presenceState != null && entry.presenceState != participant.presenceState) {
                entry = entry.copy(presenceState = participant.presenceState)
            }
            merged[idx] = entry
            register(entry, idx)
            continue
        }
        val added = TeamChannelMember(
            agentId = participant.agentId,
            displayName = participant.agentName,
            isLocalApp = false,
            isPlatformAgent = true,
            presenceState = participant.presenceState,
            isSelf = participant.isSelf,
            role = participant.role?.takeIf { it.isNotBlank() } ?: "member",
            stableSeatId = participant.agentId,
        )
        register(added, merged.size)
        merged += added
    }
    return merged
}

/**
 * 本机身份是否在平台参与者名单里：is_self 标记、本机学到的 self
 * id 集合、或本地频道的合成 id（local-app）任一命中即算在册。
 */
fun channelSelfIsMember(
    participants: List<ChannelParticipant>,
    selfIds: Set<String>,
): Boolean = participants.any {
    it.isSelf || it.agentId in selfIds || it.agentId == "local-app"
}

/**
 * 频道成员名单的归属口径（219 遗留小修，223 落地）：参与者名单
 * 已知且本机身份不在其中 = 本机不是该频道成员——此时名单以平台
 * 参与者为准，不把本机 App 与本地注册 Agent 冒充成成员（此前非
 * 成员频道的成员行也照样列着本机 App）。参与者未知（空）或本机
 * 在册时沿用本地+平台合并口径（主频道的中转成员语义不变）。
 */
fun channelRosterMembers(
    local: List<TeamChannelMember>,
    participants: List<ChannelParticipant>,
    selfIds: Set<String>,
): List<TeamChannelMember> {
    if (participants.isNotEmpty() && !channelSelfIsMember(participants, selfIds)) {
        return mergePlatformChannelMembers(emptyList(), participants)
    }
    return mergePlatformChannelMembers(local, participants)
}

/**
 * 私聊发起名单：频道全体成员减去本机自己——本机 App 行与平台
 * is_self 身份都不进名单。注意不要套成员行的可见性过滤
 * （visibleTeamChannelMembers 隐藏 agentId=app）：app 是另一台
 * 设备的 App 在平台上的身份，是正当私聊对象（2026-11-21 验收实证）。
 */
fun dmCandidates(
    members: List<TeamChannelMember>,
    selfIds: Set<String> = emptySet(),
): List<TeamChannelMember> {
    // 服务端 participants 实测不带 is_self（2026-11-22 实查），isSelf 常为 false；
    // 本机平台身份以 selfIds 为准绳兜底排除（调用方传本机口径的身份集合）。
    // D02 最后一道防线：即便上游名单仍混入同一席位的镜像与平台
    // 两条（webseat-claude-web + claude-web），私聊名单按稳定
    // 席位 id 只留一条，agentId 归一到平台 id 再发起私聊。
    val selfCanonical = selfIds.map { canonicalSeatId(it) }.toSet()
    val seen = mutableSetOf<String>()
    return members.mapNotNull { member ->
        if (member.isLocalApp || member.isSelf ||
            member.agentId in selfIds ||
            canonicalSeatId(member.agentId) in selfCanonical ||
            canonicalSeatId(member.stableSeatId) in selfCanonical
        ) {
            return@mapNotNull null
        }
        val key = canonicalSeatId(member.stableSeatId)
        if (!seen.add(key)) return@mapNotNull null
        if (member.agentId != key && canonicalSeatId(member.agentId) == key) {
            member.copy(agentId = key, stableSeatId = key)
        } else {
            member
        }
    }
}

// ---------------------------------------------------------------------------
// 团队对话按任务分串 + 发言权（2026-11-12，回复归属修复的团队部分）。
//
// maintainer 2026-11-12 06:38 定：单兵是一个说话者、一个话题；团队是多个
// 说话者、多个任务混在一个流里，没有按任务分开，回复也不标是哪个任务
// 的——所以才串任务。分法（同日 06:40 纠正“协调者唯一声音”太绝对后定稿）：
// - 讨论（商量方案、头脑风暴）：团队里各 Agent 都可以回，这才是组团
//   讨论的意义；但每条回复必须带发送者 + 任务/话题归属，不能混、不能串。
// - 任务汇报（进度、结果、交付）：协调者统一向用户汇报（一个声音），
//   各 Agent 向协调者汇报，不直接在用户面前各说各的。
// 所以：讨论是多个声音、每条署名；任务汇报是一个声音。
//
// 落法（App 侧，平台端点不改）：
// - 团队消息的归属头与一对一回复归属头同口径（任务编号前 8 位 + 标题），
//   只是多了发送者（多人共用一个流，发言者必须写清）；App 贴回频道的
//   中转回复一律带此头，读回时解析它还原发送者与任务。
// - 分串是纯函数：同一 taskId 的消息进同一串，无归属的进“综合讨论”串。
// - 汇报的发言权是纯规则：Agent 的汇报须经协调者转达（routeReportToCoordinator），
//   不得直接贴给用户；频道现有的贴回路径（中转、扇出）一律是讨论，
//   本身不贴汇报——汇报将来要进频道时必须走这道门。
// ---------------------------------------------------------------------------

/** 团队对话消息的两种性质：讨论 vs 任务汇报。 */
enum class TeamMessageKind {
    /** 商量方案、头脑风暴：多声音，各署名。 */
    DISCUSSION,

    /** 进度、结果、交付：协调者一个声音。 */
    REPORT,
}

/** 团队对话里的一条消息（展示用视图）：发送者 + 正文 + 任务归属 + 性质。 */
data class TeamThreadMessage(
    val messageId: String,
    val senderId: String,
    val senderName: String,
    val text: String,
    val taskId: String? = null,
    val taskTitle: String? = null,
    val kind: TeamMessageKind = TeamMessageKind.DISCUSSION,
    val createdAtSeconds: Double = 0.0,
    /** 回复的消息 id（频道补全二期话题串/引用行）。 */
    val replyToId: String? = null,
    /** 已撤回（展示占位，不展示正文）。 */
    val recalled: Boolean = false,
    /** 已置顶。 */
    val pinned: Boolean = false,
    /** 表情反应聚合。 */
    val reactions: List<wherevercode.agent.core.agent.ChannelReaction> = emptyList(),
    /** 附件引用（引用制）。 */
    val attachmentRef: String? = null,
    /** 转发来源标注。 */
    val forwardOf: String? = null,
)

/** 一个任务或自由话题的讨论串：同一任务或话题的消息成组，串内按时间排。 */
data class TeamThread(
    val taskId: String? = null,
    val taskTitle: String? = null,
    val messages: List<TeamThreadMessage> = emptyList(),
    val rootMessageId: String? = null,
    val topicTitle: String? = null,
) {
    val isTopicThread: Boolean
        get() = rootMessageId != null
}

/** 归属头解析结果：发送者 + 任务（短 id）+ 标题；无头返回 null。 */
data class TeamAttribution(
    val senderName: String,
    val taskId: String?,
    val taskTitle: String?,
)

/**
 * 团队消息归属头：发送者 + 任务（与一对一回复归属头同口径：任务编号
 * 前 8 位 + 标题；多人共用一个流，发言者必须写清）。无任务时只写发送者。
 */
fun teamAttributionHeader(senderName: String, taskId: String?, taskTitle: String?): String {
    val sender = senderName.trim().ifBlank { "未知" }
    if (taskId.isNullOrBlank()) return "【$sender】"
    val shortId = taskId.take(8)
    val title = taskTitle?.trim()?.take(40)?.takeIf { it.isNotBlank() }
    return if (title != null) "【$sender · 任务 $shortId · $title】" else "【$sender · 任务 $shortId】"
}

/**
 * 从团队消息正文里解析 App 盖的归属头。认两种格式：
 * - 新格式：`【发送者 · 任务 <短id> · <标题>】` 或 `【发送者】`（本修复起中转回复用的头）；
 * - 旧格式：`[发送者] 正文`（2026-11-12 之前的中转前缀，只有发送者、无任务）。
 * 无头返回 null（调用方用消息自带的发送者字段、无任务归属）。
 */
fun parseTeamAttribution(text: String): TeamAttribution? {
    val trimmed = text.trimStart()
    if (trimmed.startsWith("【")) {
        val end = trimmed.indexOf('】')
        if (end > 1) {
            val inner = trimmed.substring(1, end)
            val parts = inner.split(" · ", limit = 3)
            val sender = parts[0].trim().takeIf { it.isNotBlank() } ?: return null
            if (parts.size == 1) return TeamAttribution(sender, null, null)
            val taskPart = parts.getOrNull(1) ?: return null
            if (!taskPart.startsWith("任务 ")) return null
            val taskId = taskPart.removePrefix("任务 ").trim().takeIf { it.isNotBlank() } ?: return null
            val title = parts.getOrNull(2)?.trim()?.takeIf { it.isNotBlank() }
            return TeamAttribution(sender, taskId, title)
        }
    }
    if (trimmed.startsWith("[")) {
        val end = trimmed.indexOf(']')
        if (end > 1) {
            val sender = trimmed.substring(1, end).trim().takeIf { it.isNotBlank() } ?: return null
            return TeamAttribution(sender, null, null)
        }
    }
    return null
}

/** 去掉正文开头的归属头（展示时发送者与任务已由串头/发送者行写清，不重复贴）。无头原样返回。 */
fun stripTeamAttributionHeader(text: String): String {
    val trimmed = text.trimStart()
    if (trimmed.startsWith("【")) {
        val end = trimmed.indexOf('】')
        if (end >= 0) return trimmed.substring(end + 1).trimStart()
    }
    if (trimmed.startsWith("[")) {
        val end = trimmed.indexOf(']')
        if (end >= 0) return trimmed.substring(end + 1).trimStart()
    }
    return text
}

/**
 * 按任务成组/成串：同一 taskId 的消息进同一串；无任务归属的进一个
 * “综合讨论”串（taskId 为 null）。串按首条时间排，串内按时间排
 * （时间相同时保持原顺序，不打散同一轮的回复）。
 */
fun groupTeamMessages(messages: List<TeamThreadMessage>): List<TeamThread> {
    val byTask = LinkedHashMap<String?, MutableList<TeamThreadMessage>>()
    for (m in messages) {
        byTask.getOrPut(m.taskId) { mutableListOf() } += m
    }
    val threads = byTask.map { (taskId, msgs) ->
        val sorted = msgs.sortedBy { it.createdAtSeconds }
        val title = sorted.firstOrNull { !it.taskTitle.isNullOrBlank() }?.taskTitle
        TeamThread(taskId = taskId, taskTitle = title, messages = sorted)
    }
    return threads.sortedBy { it.messages.firstOrNull()?.createdAtSeconds ?: 0.0 }
}

/** 串头标题：自由话题写“话题 · <标题>”；有任务写“任务 <短id> · <标题>”（无标题只写编号），无任务写“综合讨论”。 */
fun teamThreadTitle(thread: TeamThread): String {
    if (thread.rootMessageId != null) {
        val topic = thread.topicTitle?.trim()?.takeIf { it.isNotBlank() } ?: "话题讨论"
        return "话题 · $topic"
    }
    val taskId = thread.taskId
    if (taskId.isNullOrBlank()) return "综合讨论"
    val title = thread.taskTitle?.trim()?.takeIf { it.isNotBlank() }
    return if (title != null) "任务 ${taskId.take(8)} · $title" else "任务 ${taskId.take(8)}"
}

/**
 * 自由话题成串（频道孤儿项补全三期）：从任意消息可发起自由话题。
 * 根消息与其回复链（replyToId 溯源到根消息）聚合成一个自由话题线程。
 * 返回该频道内的全部自由话题列表，按话题最新回复时间倒序排。
 */
fun groupTopicThreads(messages: List<TeamThreadMessage>): List<TeamThread> {
    if (messages.isEmpty()) return emptyList()
    val msgMap = messages.associateBy { it.messageId }
    val rootIds = linkedSetOf<String>()
    for (m in messages) {
        val replyId = m.replyToId
        if (!replyId.isNullOrBlank() && msgMap.containsKey(replyId)) {
            var curr: String? = replyId
            var depth = 0
            while (curr != null && depth < 20) {
                val parent = msgMap[curr] ?: break
                if (parent.replyToId.isNullOrBlank() || parent.replyToId == curr || !msgMap.containsKey(parent.replyToId)) {
                    break
                }
                curr = parent.replyToId
                depth++
            }
            if (curr != null) rootIds.add(curr)
        }
    }

    val threads = mutableListOf<TeamThread>()
    for (rootId in rootIds) {
        val rootMsg = msgMap[rootId] ?: continue
        val threadMsgs = mutableListOf<TeamThreadMessage>()
        threadMsgs.add(rootMsg)
        for (m in messages) {
            if (m.messageId == rootId) continue
            var p = m.replyToId
            var depth = 0
            while (p != null && p != rootId && depth < 20) {
                p = msgMap[p]?.replyToId
                depth++
            }
            if (p == rootId) {
                threadMsgs.add(m)
            }
        }
        val sorted = threadMsgs.distinctBy { it.messageId }.sortedBy { it.createdAtSeconds }
        val title = rootMsg.text.trim().take(30).replace("\n", " ").ifBlank { "话题讨论" }
        threads.add(
            TeamThread(
                taskId = rootMsg.taskId,
                taskTitle = rootMsg.taskTitle,
                rootMessageId = rootId,
                topicTitle = title,
                messages = sorted,
            )
        )
    }
    return threads.sortedByDescending { it.messages.lastOrNull()?.createdAtSeconds ?: 0.0 }
}

/**
 * 团队对话发言权（maintainer 2026-11-12 06:40 定稿）：
 * - 讨论：多声音，各署名——任何 Agent 都可以直接回。
 * - 任务汇报：只走协调者一个声音——Agent 的汇报须经协调者转达，
 *   不得直接贴给用户。
 */
object TeamVoice {
    /** 协调者（本机 App）：任务汇报时跟用户说话的唯一声音。 */
    const val COORDINATOR_ID: String = "local-app"

    /** 协调者在频道里的显示名。 */
    const val COORDINATOR_NAME: String = "协调者"

    /** 某性质的消息是否允许 Agent 直接发声。讨论允许，汇报不允许。 */
    fun directAgentVoiceAllowed(kind: TeamMessageKind): Boolean =
        kind == TeamMessageKind.DISCUSSION

    /**
     * 把一条 Agent 的任务汇报转成协调者口径（一个声音）：发送者改
     * 协调者，正文前加“代 <Agent> 汇报”，任务归属保留。非汇报消息
     * 与协调者本人的消息原样返回。频道里汇报将来要露面时必须走这道门，
     * 不得把 Agent 的汇报原文直接贴给用户。
     */
    fun routeReportToCoordinator(message: TeamThreadMessage): TeamThreadMessage {
        if (message.kind != TeamMessageKind.REPORT) return message
        if (message.senderId == COORDINATOR_ID) return message
        return message.copy(
            senderId = COORDINATOR_ID,
            senderName = COORDINATOR_NAME,
            text = "代 ${message.senderName} 汇报：${message.text}",
        )
    }
}

/**
 * 频道消息 → 团队讨论串视图：发送者与任务归属优先从正文的归属头解析
 * （App 贴回的中转回复带的头）；无头时用消息自带的发送者字段、无任务
 * 归属。正文去掉归属头再展示（发送者与任务已由串头/发送者行写清）。
 * 频道消息一律是讨论（汇报不直接进频道，见 [TeamVoice]）。
 */
fun teamMessageFromChannel(
    message: wherevercode.agent.core.agent.PlatformChannelMessage,
    /**
     * 2026-11-13 频道权限：可以代别人署名的发帖者 agent_id（App 自己——
     * 中转回帖带的是被 @ Agent 的名字）。其余发帖者正文里的署名只有与
     * 真实发送者一致时才采信，否则显示真实发送者并标“自称 X”，防冒名。
     * 默认只信 [TeamVoice.COORDINATOR_ID]。
     */
    trustedAttributionPosterIds: Set<String> = setOf(TeamVoice.COORDINATOR_ID),
): TeamThreadMessage {
    val attr = parseTeamAttribution(message.text)
    val realSender = message.agentName.ifBlank { message.agentId.ifBlank { "未知" } }
    val posterTrusted = message.agentId.isNotBlank() &&
        trustedAttributionPosterIds.any { wherevercode.agent.core.agent.PlatformAgent.sameAgent(it, message.agentId) }
    val claimMatches = attr != null && (
        wherevercode.agent.core.agent.PlatformAgent.sameAgent(attr.senderName, message.agentName) ||
            wherevercode.agent.core.agent.PlatformAgent.sameAgent(attr.senderName, message.agentId)
        )
    val senderName = when {
        attr == null -> realSender
        posterTrusted || claimMatches -> attr.senderName
        else -> "$realSender（自称 ${attr.senderName.take(40)}）"
    }
    return TeamThreadMessage(
        messageId = message.id,
        senderId = message.agentId,
        senderName = senderName,
        text = if (message.recalled) ChannelExtras.RECALLED_PLACEHOLDER
        else stripTeamAttributionHeader(message.text),
        taskId = attr?.taskId,
        taskTitle = attr?.taskTitle,
        kind = TeamMessageKind.DISCUSSION,
        createdAtSeconds = message.createdAtSeconds,
        replyToId = message.replyTo,
        recalled = message.recalled,
        pinned = message.pinned,
        reactions = message.reactions,
        attachmentRef = message.attachmentRef,
        forwardOf = message.forwardOf,
    )
}
