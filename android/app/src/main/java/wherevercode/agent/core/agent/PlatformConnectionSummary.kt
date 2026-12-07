package wherevercode.agent.core.agent

/**
 * 连接平台三行状态口径（唯一拼法）：平台地址 / 连接状态 / 凭证状态。
 * 设置页「连接平台」组与其它展示同一状态的地方都用这三行，不再各拼各的
 * （旧的地址状态/平台状态两行已收敛删除）。
 */
object PlatformConnectionSummary {
    fun lines(address: String, hasCredential: Boolean, connectionLabel: String): List<String> = listOf(
        "平台地址　" + address.trim().ifBlank { "未配置" },
        "连接状态　$connectionLabel",
        "凭证状态　" + if (hasCredential) "已保存" else "未保存",
    )
}
