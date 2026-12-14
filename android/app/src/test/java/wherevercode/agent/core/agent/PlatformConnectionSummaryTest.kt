package wherevercode.agent.core.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class PlatformConnectionSummaryTest {

    @Test
    fun `unconfigured shows three lines`() {
        assertEquals(
            listOf("平台地址　未配置", "连接状态　未选择频道 · 未连接", "凭证状态　未保存"),
            PlatformConnectionSummary.lines("", hasCredential = false, connectionLabel = "未选择频道 · 未连接"),
        )
    }

    @Test
    fun `connected with credential`() {
        assertEquals(
            listOf("平台地址　https://platform.example.com", "连接状态　团队频道 · ab12 · 已连接", "凭证状态　已保存"),
            PlatformConnectionSummary.lines(
                "https://platform.example.com",
                hasCredential = true,
                connectionLabel = "团队频道 · ab12 · 已连接",
            ),
        )
    }

    @Test
    fun `address without credential`() {
        val lines = PlatformConnectionSummary.lines(
            "https://platform.example.com",
            hasCredential = false,
            connectionLabel = "未选择频道 · 未连接",
        )
        assertEquals(3, lines.size)
        assertEquals("凭证状态　未保存", lines[2])
    }
}
