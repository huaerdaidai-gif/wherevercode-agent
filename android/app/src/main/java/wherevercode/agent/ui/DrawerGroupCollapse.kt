package wherevercode.agent.ui

/**
 * 抽屉分组折叠状态阶段 A 地基（任务 13aee189，2026-12-18）。
 *
 * 现状：[DrawerController] 只有单个 moreExpanded 开关。本文件补
 * 「分组级」折叠状态（27 家统一样式抽屉的公共能力），纯 JVM 逻辑：
 * - 默认折叠：未记录的分组一律折叠，不默认铺开。
 * - 状态按分组 id 记忆，与当前站点无关：切换站点不重置、不串位。
 * - 编解码稳定（按 id 排序）；坏数据解码为默认折叠，永不抛错；
 *   已知分组集合给定时，未知 id 被丢弃（清测试遗迹/旧分组）。
 * UI 接线（DrawerView/CommonDrawerSheet）待阶段 A 接口冻结后做，
 * 本文件不声称 27 家样式已统一。
 */
class DrawerGroupCollapse(
    private val knownGroupIds: Set<String>? = null,
) {
    private val expanded = mutableSetOf<String>()

    fun isExpanded(groupId: String): Boolean =
        groupId.isNotBlank() && groupId in expanded

    /** 展开/折叠分组；未知或空 id 拒绝，返回是否真的改了状态。 */
    fun setExpanded(groupId: String, value: Boolean): Boolean {
        if (groupId.isBlank()) return false
        if (knownGroupIds != null && groupId !in knownGroupIds) return false
        return if (value) expanded.add(groupId) else expanded.remove(groupId)
    }

    fun toggle(groupId: String): Boolean {
        if (groupId.isBlank()) return false
        if (knownGroupIds != null && groupId !in knownGroupIds) return false
        if (groupId in expanded) expanded.remove(groupId) else expanded.add(groupId)
        return true
    }

    fun expandedGroupIds(): Set<String> = expanded.toSet()

    /** 稳定编码：展开的分组 id 排序后逗号连接；全折叠编码为空串。 */
    fun encode(): String = expanded.sorted().joinToString(",")

    companion object {
        /**
         * 从编码恢复；坏数据/空串 => 全折叠默认。knownGroupIds 给定时
         * 丢弃未知 id；重复 id 去重；空白段忽略。
         */
        fun decode(encoded: String?, knownGroupIds: Set<String>? = null): DrawerGroupCollapse {
            val state = DrawerGroupCollapse(knownGroupIds)
            if (encoded.isNullOrBlank()) return state
            encoded.split(",").forEach { raw ->
                val id = raw.trim()
                if (id.isNotEmpty()) state.setExpanded(id, true)
            }
            return state
        }
    }
}
