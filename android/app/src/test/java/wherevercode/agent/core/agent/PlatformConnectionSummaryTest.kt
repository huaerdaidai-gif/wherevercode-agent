package wherevercode.agent.core.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class PlatformConnectionSummaryTest {

    @Test
    fun `unconfigured shows three lines`() {
        assertEquals(
            listOf("未连接平台", "未选择频道 · 未连接", "凭证：未保存"),
            PlatformConnectionSummary.lines("", hasCredential = false, connectionLabel = "未选择频道 · 未连接"),
        )
    }

    @Test
    fun `connected with credential`() {
        assertEquals(
            listOf("平台：v5.example.com", "团队频道 · 已连接", "凭证：已保存在本机"),
            PlatformConnectionSummary.lines(
                "https://v5.example.com",
                hasCredential = true,
                connectionLabel = "团队频道 · 已连接",
            ),
        )
    }

    @Test
    fun `address without credential`() {
        val lines = PlatformConnectionSummary.lines(
            "https://v5.example.com",
            hasCredential = false,
            connectionLabel = "未选择频道 · 未连接",
        )
        assertEquals(3, lines.size)
        assertEquals("凭证：未保存", lines[2])
    }
}
