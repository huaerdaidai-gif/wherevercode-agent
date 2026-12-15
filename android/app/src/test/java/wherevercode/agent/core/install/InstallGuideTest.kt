package wherevercode.agent.core.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A16 返修：Hand 安装页单页结构纯逻辑（与 iOS InstallGuideSheet 对齐）。 */
class InstallGuideTest {
    private fun bundle() = HandInstallBundle(
        version = "abc123",
        installSh = byteArrayOf(1),
        installPs1 = byteArrayOf(2),
        uninstallSh = byteArrayOf(3),
        handServerPy = byteArrayOf(4),
        acpClientPy = byteArrayOf(5),
    )

    @Test
    fun `default work path matches ios manual connect`() {
        assertEquals("~/Projects", InstallGuide.DEFAULT_WORK_PATH)
        assertTrue(InstallGuide.workPathNote().contains("默认授权目录"))
    }

    @Test
    fun `every os has subtitle steps and command section content`() {
        for (os in DeviceOs.values()) {
            assertTrue(InstallGuide.subtitleFor(os).isNotBlank())
            assertTrue(InstallGuide.stepInstructionsFor(os).isNotEmpty())
            assertTrue(InstallGuide.installCommandFor(os, bundle()).isNotBlank())
        }
    }

    @Test
    fun `unix and windows commands are one click with download`() {
        assertTrue(
            InstallGuide.installCommandFor(DeviceOs.MAC, bundle())
                .contains("sh install-hand.sh --version 'abc123'"),
        )
        assertTrue(
            InstallGuide.installCommandFor(DeviceOs.VPS, bundle())
                .contains("mkdir -p ~/wherevercode-hand-install"),
        )
        assertTrue(
            InstallGuide.installCommandFor(DeviceOs.MAC, bundle())
                .contains("acp_client.py"),
        )
        assertTrue(
            InstallGuide.installCommandFor(DeviceOs.WINDOWS, bundle())
                .contains("install-hand.ps1"),
        )
    }

    @Test
    fun `uninstall only for mac linux vps like ios sheet`() {
        for (os in listOf(DeviceOs.MAC, DeviceOs.LINUX, DeviceOs.VPS)) {
            assertTrue(InstallGuide.uninstallCommandFor(os)!!.contains("uninstall-hand.sh"))
        }
        for (os in listOf(DeviceOs.WINDOWS, DeviceOs.ANDROID, DeviceOs.IOS, DeviceOs.CLOUD)) {
            assertNull(InstallGuide.uninstallCommandFor(os))
        }
    }

    @Test
    fun `android superset methods still available for advanced section`() {
        // 超集不删：SSH / 本机命令 / 已装直接配对仍在高级区可选。
        val mac = installMethodsFor(DeviceOs.MAC)
        assertTrue(mac.contains(InstallMethod.SSH))
        assertTrue(mac.contains(InstallMethod.LOCAL_COMMAND))
        assertTrue(mac.contains(InstallMethod.EXISTING_HAND))
    }
}
