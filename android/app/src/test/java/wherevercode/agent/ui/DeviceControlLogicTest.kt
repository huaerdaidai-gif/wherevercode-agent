package wherevercode.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 设备控制纯逻辑（坐标换算 / 截图校验 / 状态摘要，与 iOS 同口径）。 */
class DeviceControlLogicTest {

    @Test
    fun `tap maps to image coords without letterbox`() {
        // 容器与图同比例：正中点 → 原图正中。
        assertEquals(
            500 to 250,
            DeviceControlLogic.mapTapToImageCoords(100.0, 50.0, 200.0, 100.0, 1000, 500),
        )
        assertEquals(
            0 to 0,
            DeviceControlLogic.mapTapToImageCoords(0.0, 0.0, 200.0, 100.0, 1000, 500),
        )
        // 贴右下边钳到最后一像素，不越界。
        assertEquals(
            999 to 499,
            DeviceControlLogic.mapTapToImageCoords(200.0, 100.0, 200.0, 100.0, 1000, 500),
        )
    }

    @Test
    fun `tap in letterbox blank area is rejected`() {
        // 宽图装进方容器：上下留白，点留白不发点击。
        assertNull(
            DeviceControlLogic.mapTapToImageCoords(100.0, 10.0, 200.0, 200.0, 1000, 500),
        )
        assertNull(
            DeviceControlLogic.mapTapToImageCoords(100.0, 190.0, 200.0, 200.0, 1000, 500),
        )
        // 图区正中仍可点（显示高 100、上下各留 50）。
        assertEquals(
            500 to 250,
            DeviceControlLogic.mapTapToImageCoords(100.0, 100.0, 200.0, 200.0, 1000, 500),
        )
    }

    @Test
    fun `invalid sizes are rejected`() {
        assertNull(DeviceControlLogic.mapTapToImageCoords(1.0, 1.0, 0.0, 100.0, 100, 100))
        assertNull(DeviceControlLogic.mapTapToImageCoords(1.0, 1.0, 100.0, 100.0, 0, 100))
        assertNull(DeviceControlLogic.displayedImageRect(100.0, -1.0, 100, 100))
    }

    @Test
    fun `screenshot base64 requires png payload`() {
        assertEquals(
            "aGVsbG8=",
            DeviceControlLogic.screenshotBase64(
                mapOf("format" to "png", "image_b64" to "aGVsbG8=", "bytes" to "5"),
            ),
        )
        assertNull(DeviceControlLogic.screenshotBase64(mapOf("format" to "png")))
        assertNull(
            DeviceControlLogic.screenshotBase64(mapOf("format" to "png", "image_b64" to "  ")),
        )
        assertNull(
            DeviceControlLogic.screenshotBase64(mapOf("format" to "jpeg", "image_b64" to "x")),
        )
    }

    @Test
    fun `device status summary lists known fields only`() {
        val summary = DeviceControlLogic.deviceStatusSummary(
            mapOf(
                "display_name" to "Mac",
                "platform" to "macos",
                "hand_version" to "abc123",
                "uptime_seconds" to "3723.4",
                "agents_count" to "3",
                "gui_available" to "true",
                "events_pending" to "2",
                "heartbeats" to "{\"a\":{}}",
            ),
        )
        assertTrue(summary.contains("设备：Mac"))
        assertTrue(summary.contains("平台：macos"))
        assertTrue(summary.contains("Hand 版本：abc123"))
        assertTrue(summary.contains("运行时长：1 小时 2 分 3 秒"))
        assertTrue(summary.contains("Agent 数：3"))
        assertTrue(summary.contains("屏幕控制：可用"))
        assertTrue(summary.contains("待处理事件：2"))
        assertTrue(!summary.contains("heartbeats"))
    }

    @Test
    fun `device status summary is honest when empty or gui unavailable`() {
        assertEquals("服务端未返回状态字段。", DeviceControlLogic.deviceStatusSummary(emptyMap()))
        assertTrue(
            DeviceControlLogic.deviceStatusSummary(mapOf("gui_available" to "false"))
                .contains("不可用"),
        )
    }

    @Test
    fun `uptime formatting`() {
        assertEquals("0 秒", DeviceControlLogic.formatUptime(-5.0))
        assertEquals("59 秒", DeviceControlLogic.formatUptime(59.9))
        assertEquals("2 分 0 秒", DeviceControlLogic.formatUptime(120.0))
    }
}
