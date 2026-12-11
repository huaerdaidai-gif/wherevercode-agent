package wherevercode.agent.ui.common

import android.content.Context
import android.widget.LinearLayout
import android.widget.TextView
import wherevercode.agent.R
import wherevercode.agent.ui.UiKit

/**
 * 白卡行公共组件（270 单：feat/android-common-270-20261211）。
 *
 * 左侧纵向内容列（标题 + 可选副说明），右侧尾随文本；白底卡片样式，供后续
 * 列表页统一接入。本组件不绑定具体数据源，不改任何现有页面；颜色与字号
 * 引用 [CommonTokens]。
 */
class CommonCardRow(context: Context) : LinearLayout(context) {

    /** 一行数据模型。 */
    data class RowData(
        val id: String,
        val title: String,
        val subtitle: String? = null,
        val trailing: String? = null,
        val enabled: Boolean = true,
    )

    private lateinit var contentColumn: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var trailingView: TextView
    private var rowData: RowData? = null
    private var onClick: ((RowData) -> Unit)? = null

    init {
        orientation = HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        val hPad = UiKit.dp(context, CommonTokens.Spacing.LG)
        val vPad = UiKit.dp(context, CommonTokens.Spacing.MD)
        setPadding(hPad, vPad, hPad, vPad)
        background = UiKit.rounded(context, R.color.surface, CommonTokens.CARD_RADIUS_DP)

        contentColumn = LinearLayout(context).apply { orientation = VERTICAL }
        titleView = UiKit.text(context, "", CommonTokens.TextSize.ROW_TITLE, CommonTokens.body)
        contentColumn.addView(titleView)
        subtitleView = UiKit.text(
            context,
            "",
            CommonTokens.TextSize.ROW_SUBTITLE,
            CommonTokens.secondary,
        )
        contentColumn.addView(subtitleView)
        addView(contentColumn, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        trailingView = UiKit.text(
            context,
            "",
            CommonTokens.TextSize.ROW_SUBTITLE,
            CommonTokens.secondary,
        )
        addView(trailingView)
    }

    /** 设置整行点击回调。 */
    fun setOnRowClick(listener: (RowData) -> Unit) {
        onClick = listener
        isClickable = rowData?.enabled != false
    }

    /** 绑定一行数据并刷新视图。 */
    fun bind(data: RowData) {
        rowData = data
        titleView.text = data.title
        subtitleView.text = data.subtitle.orEmpty()
        subtitleView.visibility = if (data.subtitle != null) VISIBLE else GONE
        trailingView.text = data.trailing.orEmpty()
        alpha = if (data.enabled) 1f else 0.45f
        setOnClickListener { onClick?.invoke(data) }
        if (!data.enabled) {
            setOnClickListener(null)
        }
    }

    /** 当前绑定的数据（测试断言用）。 */
    fun boundData(): RowData? = rowData

    /** 左侧纵向内容列（标题、副文的父容器；尾随文本不在该列内）。 */
    fun contentColumn(): LinearLayout = contentColumn

    fun titleText(): String = titleView.text.toString()

    fun subtitleText(): String? = subtitleView.text.toString().ifEmpty { null }

    fun trailingText(): String = trailingView.text.toString()
}
