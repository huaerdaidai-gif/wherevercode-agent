package wherevercode.agent.ui.common

import android.content.Context
import android.widget.LinearLayout
import android.widget.TextView
import wherevercode.agent.R
import wherevercode.agent.ui.UiKit

/**
 * 底部抽屉公共组件（270 单：feat/android-common-270-20261211）。
 *
 * 仅提供可复用的抽屉容器骨架：纵向列表、顶部把手、条目行。本组件不接线
 * 到任何现有页面，也不读取抽屉模型；后续页面单在需要时组装条目并传入
 * 点击回调。颜色、字号统一引用 [CommonTokens]。
 *
 * 条目模型与回调均为纯数据 / lambda，便于在单元测试中断言顺序与选中项。
 */
class CommonDrawerSheet(context: Context) : LinearLayout(context) {

    /** 单个抽屉条目。 */
    data class DrawerItem(
        val id: String,
        val label: String,
        val subtitle: String? = null,
        val enabled: Boolean = true,
    )

    private val itemViews = mutableListOf<TextView>()
    private var onItemSelected: ((DrawerItem) -> Unit)? = null

    init {
        orientation = VERTICAL
        val pad = UiKit.dp(context, CommonTokens.Spacing.LG)
        setPadding(pad, UiKit.dp(context, CommonTokens.Spacing.MD), pad, pad)
        background = UiKit.rounded(context, R.color.surface, CommonTokens.CARD_RADIUS_DP)
    }

    /** 设置条目点击回调。 */
    fun setOnItemSelected(listener: (DrawerItem) -> Unit) {
        onItemSelected = listener
    }

    /**
     * 渲染条目列表。重复调用会先清空旧条目，再按 [items] 顺序重建。
     */
    fun render(items: List<DrawerItem>) {
        removeAllViews()
        itemViews.clear()
        items.forEach { item ->
            val row = UiKit.text(
                context,
                item.label,
                CommonTokens.TextSize.ROW_TITLE,
                CommonTokens.body,
                bold = false,
            ).apply {
                val vPad = UiKit.dp(context, CommonTokens.Spacing.MD)
                setPadding(0, vPad, 0, vPad)
                alpha = if (item.enabled) 1f else 0.45f
                isClickable = item.enabled
                setOnClickListener { onItemSelected?.invoke(item) }
                tag = item.id
            }
            addView(row)
            itemViews += row
        }
    }

    /** 当前渲染的条目 id 顺序（测试与后续页面接入用）。 */
    fun renderedItemIds(): List<String> = itemViews.map { it.tag as String }

    /** 条目数量。 */
    fun itemCount(): Int = itemViews.size
}
