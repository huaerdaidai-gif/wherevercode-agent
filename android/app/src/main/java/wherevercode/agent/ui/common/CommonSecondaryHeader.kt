package wherevercode.agent.ui.common

import android.content.Context
import android.widget.LinearLayout
import android.widget.TextView
import wherevercode.agent.R
import wherevercode.agent.ui.UiKit

/**
 * 二级页顶栏公共组件（270 单：feat/android-common-270-20261211）。
 *
 * 左侧返回占位 + 居中标题；返回行为由后续页面单通过 [setOnBack] 注入，
 * 本组件不持有导航器、不改现有页面。标题与间距引用 [CommonTokens]。
 */
class CommonSecondaryHeader(context: Context) : LinearLayout(context) {

    private lateinit var titleView: TextView
    private var onBack: (() -> Unit)? = null

    init {
        orientation = HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        val hPad = UiKit.dp(context, CommonTokens.Spacing.LG)
        val vPad = UiKit.dp(context, CommonTokens.Spacing.MD)
        setPadding(hPad, vPad, hPad, vPad)

        val back = UiKit.text(
            context,
            "‹",
            CommonTokens.TextSize.TITLE,
            CommonTokens.link,
            bold = true,
        ).apply {
            isClickable = true
            setOnClickListener { onBack?.invoke() }
            setPadding(0, 0, UiKit.dp(context, CommonTokens.Spacing.SM), 0)
        }
        addView(back)

        titleView = UiKit.text(
            context,
            "",
            CommonTokens.TextSize.TITLE,
            CommonTokens.body,
            bold = true,
        ).apply {
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        addView(titleView)
    }

    /** 设置返回回调。 */
    fun setOnBack(listener: () -> Unit) {
        onBack = listener
    }

    /** 设置顶栏标题。 */
    fun setTitle(title: String) {
        titleView.text = title
    }

    fun titleText(): String = titleView.text.toString()
}
