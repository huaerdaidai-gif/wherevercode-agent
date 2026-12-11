package wherevercode.agent.ui.common

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import wherevercode.agent.R
import wherevercode.agent.ui.UiKit

/**
 * 底部抽屉公共组件（270 单：feat/android-common-270-20261211）。
 *
 * 仅提供可复用的抽屉容器骨架：顶部居中把手、纵向条目列表。本组件不接线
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

    private val handleView: View
    private val itemRows = mutableListOf<LinearLayout>()
    private var onItemSelected: ((DrawerItem) -> Unit)? = null

    init {
        orientation = VERTICAL
        val pad = UiKit.dp(context, CommonTokens.Spacing.LG)
        setPadding(pad, UiKit.dp(context, CommonTokens.Spacing.MD), pad, pad)
        background = UiKit.rounded(context, R.color.surface, CommonTokens.CARD_RADIUS_DP)

        handleView = View(context).apply {
            val handleWidth = UiKit.dp(context, 36)
            val handleHeight = UiKit.dp(context, CommonTokens.Spacing.XS)
            layoutParams = LayoutParams(handleWidth, handleHeight).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = UiKit.dp(context, CommonTokens.Spacing.SM)
            }
            background = UiKit.rounded(context, R.color.surface_strong, CommonTokens.Spacing.XS)
            contentDescription = "drawer_handle"
        }
        addView(handleView)
    }

    /** 设置条目点击回调。 */
    fun setOnItemSelected(listener: (DrawerItem) -> Unit) {
        onItemSelected = listener
    }

    /**
     * 渲染条目列表。重复调用会先清空旧条目，再按 [items] 顺序重建；
     * 顶部把手始终保留在第一个子视图位置。
     */
    fun render(items: List<DrawerItem>) {
        itemRows.forEach { removeView(it) }
        itemRows.clear()
        items.forEach { item ->
            val row = LinearLayout(context).apply {
                orientation = VERTICAL
                tag = item.id
                isClickable = item.enabled
                isFocusable = item.enabled
                if (item.enabled) {
                    setOnClickListener { onItemSelected?.invoke(item) }
                }
            }

            val vPad = UiKit.dp(context, CommonTokens.Spacing.MD)
            val label = UiKit.text(
                context,
                item.label,
                CommonTokens.TextSize.ROW_TITLE,
                CommonTokens.body,
                bold = false,
            ).apply {
                setPadding(0, vPad, 0, 0)
                alpha = if (item.enabled) 1f else 0.45f
            }
            row.addView(label)

            val subtitle = UiKit.text(
                context,
                item.subtitle.orEmpty(),
                CommonTokens.TextSize.ROW_SUBTITLE,
                CommonTokens.secondary,
            ).apply {
                setPadding(0, 0, 0, vPad)
                alpha = label.alpha
                visibility = if (item.subtitle != null) VISIBLE else GONE
            }
            row.addView(subtitle)

            addView(row)
            itemRows += row
        }
    }

    /** 顶部把手视图（抽屉骨架固定子项，顺序优先于条目）。 */
    fun handleView(): View = handleView

    /** 第 [index] 个条目行容器（顺序与 [renderedItemIds] 一致）。 */
    fun itemRowAt(index: Int): View = itemRows[index]

    /** 指定条目行内副文；无副文时返回 null。 */
    fun subtitleTextAt(index: Int): String? {
        val subtitle = itemRows[index].getChildAt(1) as TextView
        return subtitle.text.toString().ifEmpty { null }
    }

    /** 当前渲染的条目 id 顺序（测试与后续页面接入用）。 */
    fun renderedItemIds(): List<String> = itemRows.map { it.tag as String }

    /** 条目数量。 */
    fun itemCount(): Int = itemRows.size
}
