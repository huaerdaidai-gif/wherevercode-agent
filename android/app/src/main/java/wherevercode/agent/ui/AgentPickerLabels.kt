package wherevercode.agent.ui

import wherevercode.agent.brain.BrainKind
import wherevercode.agent.core.agent.AgentKind
import wherevercode.agent.core.agent.AgentRecord

/**
 * 选择对话方（A09）行文案的纯规则：与 iOS 选择器同口径——
 * 每行显式标清「本地 / 云端 / 远程设备」，不再用含糊的
 * 「本地/云端」兜底；「设为默认」是独立动作，与点行选对话方
 * 分开（点行只选当前对话方，不顺手改默认）。
 */
object AgentPickerLabels {

    /** 种类文案（与 iOS 行副标题首段一致）。 */
    fun kindLabel(agent: AgentRecord): String = when {
        agent.kind == AgentKind.DEVICE -> "设备 Agent"
        agent.platformAgentId != null -> "平台 Agent"
        else -> "云端 Agent"
    }

    /**
     * 位置标签：本地与云端必须能一眼分清。
     * - 本机模型 / 本机 CLI（DEVICE 且无归属设备）→ 本地
     * - 归属远程设备的 Agent → 远程设备（带设备 id）
     * - 平台 / 云端 Agent → 云端（平台带主机名）
     */
    fun placeLabel(agent: AgentRecord): String = when {
        agent.kind == AgentKind.LOCAL_MODEL -> "本地"
        agent.kind == AgentKind.DEVICE && agent.deviceId.isNullOrBlank() -> "本地"
        agent.kind == AgentKind.DEVICE -> "远程设备 · ${agent.deviceId}"
        agent.platformAgentId != null ->
            if (agent.platformHost.isNullOrBlank()) "云端" else "云端 · ${agent.platformHost}"
        agent.brainKind == BrainKind.AGENT_RUNTIME ||
            agent.brainKind == BrainKind.SUBSCRIPTION -> "本地"
        else -> "云端"
    }

    /** 行副标题：「种类 · 位置标签」，默认行再缀「默认 Agent」。 */
    fun subtitle(agent: AgentRecord, isDefault: Boolean): String {
        val base = "${kindLabel(agent)} · ${placeLabel(agent)}"
        return if (isDefault) "$base · 默认 Agent" else base
    }

    /** 行标题：不可派单缀「（仅对话）」，与 iOS 一致。 */
    fun title(agent: AgentRecord): String =
        agent.displayName + if (agent.dispatchable) "" else "（仅对话）"

    /** 「设为默认」按钮文案：已是默认时明说，不再给可点假象。 */
    fun setDefaultLabel(isDefault: Boolean): String =
        if (isDefault) "已设为默认" else "设为默认"
}
