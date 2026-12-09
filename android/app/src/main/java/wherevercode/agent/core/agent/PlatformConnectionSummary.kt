package wherevercode.agent.core.agent

import java.net.URI

/**
 * 连接平台三行状态口径（唯一拼法）：平台地址 / 连接状态 / 凭证状态。
 * 设置页「连接平台」组与其它展示同一状态的地方都用这三行，不再各拼各的
 * （旧的地址状态/平台状态两行已收敛删除）。
 */
object PlatformConnectionSummary {
    fun lines(address: String, hasCredential: Boolean, connectionLabel: String): List<String> {
        val trimmed = address.trim()
        val whereLine = when {
            trimmed.isBlank() -> "未连接平台"
            else -> runCatching { URI(trimmed).host ?: trimmed }.getOrDefault(trimmed)
                .let { host -> if (host.isBlank()) trimmed else "平台：$host" }
        }
        return listOf(
            whereLine,
            connectionLabel,
            if (hasCredential) "凭证：已保存在本机" else "凭证：未保存",
        )
    }
}
