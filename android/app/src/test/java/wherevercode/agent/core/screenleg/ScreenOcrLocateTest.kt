package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenOcrLocateTest {

    private fun block(text: String, l: Int, t: Int, r: Int, b: Int) =
        OcrTextBlock(text, l, t, r, b)

    @Test
    fun exactBeatsContainerAndWhitespaceIsIgnored() {
        val blocks = listOf(
            block("欢迎使用 WhereverCode 登录", 0, 0, 1080, 400),
            block("登 录", 400, 1000, 680, 1100),
        )
        val hits = ScreenOcrMatcher.find("登录", blocks)
        assertEquals(2, hits.size)
        assertEquals("登 录", hits[0].text)
        assertEquals(540, hits[0].centerX)
        assertEquals(1050, hits[0].centerY)
    }

    @Test
    fun exactModeRejectsSubstringOnly() {
        val blocks = listOf(block("登录账号", 0, 0, 200, 80))
        assertTrue(ScreenOcrMatcher.find("登录", blocks, exact = true).isEmpty())
        assertEquals(1, ScreenOcrMatcher.find("登录", blocks).size)
    }

    @Test
    fun blankQueryAndDegenerateBoundsNeverMatch() {
        val blocks = listOf(
            block("登录", 100, 100, 100, 200),
            block("登录", 0, 0, 200, 80),
        )
        assertTrue(ScreenOcrMatcher.find("  ", blocks).isEmpty())
        assertEquals(1, ScreenOcrMatcher.find("登录", blocks).size)
    }

    @Test
    fun caseInsensitiveLatin() {
        val blocks = listOf(block("Sign In", 0, 0, 200, 80))
        assertEquals(1, ScreenOcrMatcher.find("sign in", blocks, exact = true).size)
    }

    @Test
    fun parseBoundsRejectsMalformed() {
        assertEquals(
            listOf(1, 2, 3, 4),
            ScreenOcrMatcher.parseBounds("1,2,3,4")!!.toList())
        assertNull(ScreenOcrMatcher.parseBounds("1,2,3"))
        assertNull(ScreenOcrMatcher.parseBounds("a,b,c,d"))
        assertNull(ScreenOcrMatcher.parseBounds("10,10,10,20"))
    }
}
