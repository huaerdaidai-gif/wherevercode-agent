package wherevercode.agent.ui.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import wherevercode.agent.R

/**
 * CommonTokens 常量契约测试（纯 JVM，不依赖 Android View）。
 * 锁定颜色语义别名与字号/间距档位，防止后续页面接入时改动默认档位。
 */
class CommonTokensTest {

    @Test
    fun `color aliases map to documented semantic resources`() {
        assertEquals(R.color.channel_accent, CommonTokens.link)
        assertEquals(R.color.text_primary, CommonTokens.body)
        assertEquals(R.color.text_secondary, CommonTokens.secondary)
        assertNotEquals(CommonTokens.link, CommonTokens.body)
        assertNotEquals(CommonTokens.body, CommonTokens.secondary)
        assertNotEquals(CommonTokens.link, CommonTokens.secondary)
    }

    @Test
    fun `text size ladder is ordered title above row above caption`() {
        assert(CommonTokens.TextSize.TITLE > CommonTokens.TextSize.ROW_TITLE)
        assert(CommonTokens.TextSize.ROW_TITLE > CommonTokens.TextSize.ROW_SUBTITLE)
        assert(CommonTokens.TextSize.ROW_SUBTITLE >= CommonTokens.TextSize.CAPTION)
    }

    @Test
    fun `spacing ladder is non-decreasing`() {
        assert(CommonTokens.Spacing.XS <= CommonTokens.Spacing.SM)
        assert(CommonTokens.Spacing.SM <= CommonTokens.Spacing.MD)
        assert(CommonTokens.Spacing.MD <= CommonTokens.Spacing.LG)
        assert(CommonTokens.Spacing.LG <= CommonTokens.Spacing.XL)
    }

    @Test
    fun `card radius is positive`() {
        assert(CommonTokens.CARD_RADIUS_DP > 0)
    }

    @Test
    fun `title size matches documented header size`() {
        assertEquals(18f, CommonTokens.TextSize.TITLE)
    }
}
