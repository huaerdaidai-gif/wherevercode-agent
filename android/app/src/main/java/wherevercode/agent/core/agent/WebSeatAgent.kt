package wherevercode.agent.core.agent

import java.net.URI
import wherevercode.agent.brain.BrainKind
import wherevercode.agent.core.webseat.WebSeatRecord

/**
 * 网页席位在 Agent 登记表里的镜像（WhereverCode，2026-11-29）。
 *
 * 背景：网页席位（App 内嵌浏览器登录官网的 Agent，如 Claude）
 * 此前只活在 WebSeatStore 里，对话方的选择器只读 Agent 登记表——
 * Agent 页数得到它、选择器里选不到。修法与 iOS 同口径：席位启用/
 * 停用/删除时由 WebSeatEngine 把它镜像成一条登记记录（本对象造），
 * 选择器照常读登记表即可选；对话走席位自己的私聊通道
 * （WebSeatChatBridge），不走大脑、不走 Hand。
 *
 * brainKind 借 PLATFORM_AGENT：席位在平台上就是一个 Agent 身份
 * （platformAgentId），校验分支也只需平台寻址字段；真正的分流靠
 * adapterId 标记（[ADAPTER_ID]），不靠 brainKind——路由第一关先认
 * 标记进 UseWebSeat，绝不会落到平台 Agent 的群频道 @ 路线。
 * platformHost 填当前平台端点的主机名（校验要求非空），仅作展示
 * 与校验，路由不读它（端点由 App 平台连接现取）。
 */
object WebSeatAgent {

    /** 适配器 id：网页席位登记记录的唯一标识（见 [isWebSeatRecord]）。 */
    const val ADAPTER_ID: String = "web-seat"

    fun isWebSeatRecord(record: AgentRecord): Boolean =
        record.adapterId.equals(ADAPTER_ID, ignoreCase = true)

    /** 登记 id：Agent id 只许小写字母/数字/-/_，席位 id 本就是这个形状。 */
    fun agentIdFor(seatId: String): String = "webseat-$seatId"

    /** 平台端点 URL → 主机名（带端口时保留）；解析不出返回 null。 */
    fun hostOf(endpoint: String): String? {
        val uri = try {
            URI(endpoint.trim())
        } catch (_: Exception) {
            return null
        }
        val host = uri.host ?: return null
        return if (uri.port > 0) "$host:${uri.port}" else host
    }

    /**
     * 席位 → 登记记录。[platformHost] 为空时记录过不了校验，
     * 调用方（引擎同步）应跳过本轮同步而不是硬存。
     */
    fun recordFor(seat: WebSeatRecord, platformHost: String?): AgentRecord = AgentRecord(
        agentId = agentIdFor(seat.seatId),
        displayName = seat.effectiveDisplayName,
        kind = AgentKind.CLOUD,
        access = AgentAccess.APP,
        brainKind = BrainKind.PLATFORM_AGENT,
        adapterId = ADAPTER_ID,
        capabilities = listOf("chat"),
        dispatchable = false,
        enabled = seat.enabled,
        platformAgentId = seat.effectivePlatformAgentId,
        platformHost = platformHost,
        canDispatch = false,
    )
}
