package wherevercode.agent.ui.common

import androidx.annotation.ColorRes
import wherevercode.agent.R

/**
 * 安卓公共视觉常量（270 单：feat/android-common-270-20261211）。
 *
 * 只集中定义颜色与字号 token，供后续页面单统一接入；本文件不创建 View、
 * 不改任何现有页面调用。颜色仍走语义色资源（values / values-night 双档），
 * 这里只给出语义别名与标准字号，避免各页面硬编码 ARGB 或散落字号。
 *
 * 语义映射（浅色 / 夜间由 colors.xml 各自提供，本类不写死 ARGB）：
 * - 可点紫 [LINK]      → R.color.channel_accent（紫色可点击主色）
 * - 正文黑 [BODY]       → R.color.text_primary（一级正文）
 * - 副文灰 [SECONDARY]  → R.color.text_secondary（辅助说明）
 */
object CommonTokens {

    /** 可点击主色（可点紫）。 */
    @ColorRes
    val link: Int = R.color.channel_accent

    /** 一级正文色（正文黑）。 */
    @ColorRes
    val body: Int = R.color.text_primary

    /** 辅助说明色（副文灰）。 */
    @ColorRes
    val secondary: Int = R.color.text_secondary

    /** 标准字号（sp）。后续页面统一引用，不再各自写死浮点字号。 */
    object TextSize {
        /** 大标题：二级页顶栏标题。 */
        const val TITLE: Float = 18f

        /** 卡片主行标题。 */
        const val ROW_TITLE: Float = 15f

        /** 卡片副行 / 说明文字。 */
        const val ROW_SUBTITLE: Float = 13f

        /** 辅助注释、时间戳。 */
        const val CAPTION: Float = 12f
    }

    /** 通用间距（dp），供公共组件内部与后续页面复用。 */
    object Spacing {
        const val XS: Int = 4
        const val SM: Int = 8
        const val MD: Int = 12
        const val LG: Int = 16
        const val XL: Int = 20
    }

    /** 卡片圆角（dp）。 */
    const val CARD_RADIUS_DP: Int = 12
}
