package wherevercode.agent.core.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallCommandTest {
    @Test
    fun `unix local command has version port and bundle dir`() {
        val cmd = InstallCommand.unixLocalCommand("abc123", "/tmp/bundle", 18744, "mac", "我的 Mac")
        assertTrue(cmd.contains("cd '/tmp/bundle'"))
        assertTrue(cmd.contains("sh install-hand.sh"))
        assertTrue(cmd.contains("--version 'abc123'"))
        assertTrue(cmd.contains("--port 18744"))
        assertTrue(cmd.contains("--device-id 'mac'"))
        assertTrue(cmd.contains("--display-name '我的 Mac'"))
    }

    @Test
    fun `unix local command omits optional device id and display name`() {
        val cmd = InstallCommand.unixLocalCommand("abc123", "/tmp/bundle")
        assertTrue(cmd.contains("--port 18743"))
        assertTrue(!cmd.contains("--device-id"))
        assertTrue(!cmd.contains("--display-name"))
    }

    @Test
    fun `windows local command uses powershell`() {
        val cmd = InstallCommand.windowsLocalCommand("abc123", "C:\\Users\\x\\HandInstall")
        assertTrue(cmd.contains("powershell -ExecutionPolicy Bypass -File .\\install-hand.ps1"))
        assertTrue(cmd.contains("-Version 'abc123'"))
        assertTrue(cmd.contains("-Port 18743"))
    }

    @Test
    fun `ssh install command matches unix local command`() {
        assertEquals(
            InstallCommand.unixLocalCommand("v1", "/tmp/b", 18743, "d", "n"),
            InstallCommand.sshInstallCommand("v1", "/tmp/b", 18743, "d", "n"),
        )
    }

    @Test
    fun `uninstall command runs the uninstall script`() {
        assertEquals(
            "if [ -f '/tmp/b'/uninstall-hand.sh ]; then cd '/tmp/b' && sh uninstall-hand.sh; else curl -fsSL '" +
                InstallCommand.TRUSTED_BASE_URL + "/uninstall-hand.sh' | sh; fi",
            InstallCommand.uninstallCommand("/tmp/b"),
        )
    }

    @Test
    fun `unix one click command creates dir downloads bundle then installs`() {
        val cmd = InstallCommand.unixOneClickCommand("abc123")
        // 不假设目录已存在：先建目录；~/ 不带引号才能展开。
        assertTrue(cmd.startsWith("mkdir -p ~/wherevercode-hand-install && cd ~/wherevercode-hand-install && "))
        assertTrue(!cmd.contains("cd '~/"))
        // 完整安装包下全（含 acp_client.py，缺了 ACP 发现关闭）。
        for (f in InstallCommand.BUNDLE_FILES) assertTrue(cmd.contains(f))
        assertTrue(cmd.contains(InstallCommand.TRUSTED_BASE_URL))
        assertTrue(cmd.contains("sh install-hand.sh --version 'abc123' --port 18743"))
    }

    @Test
    fun `windows one click command creates dir downloads bundle then installs`() {
        val cmd = InstallCommand.windowsOneClickCommand("abc123")
        assertTrue(cmd.contains("New-Item -ItemType Directory -Force"))
        assertTrue(cmd.contains("wherevercode-hand-install"))
        assertTrue(cmd.contains("install-hand.ps1"))
        assertTrue(cmd.contains("acp_client.py"))
        assertTrue(cmd.contains("-Version ''abc123''"))
        assertTrue(cmd.contains("-Port 18743"))
        // 单引号包 -Command，外层 PowerShell 不提前展开 $d/$f。
        assertTrue(cmd.startsWith("powershell -ExecutionPolicy Bypass -Command '"))
        assertTrue(!cmd.contains("-Command \""))
        assertTrue(cmd.contains("Length -eq 0"))
    }

    @Test
    fun `windows uninstall local first no fallback on failure`() {
        val cmd = InstallCommand.windowsUninstallCommand()
        assertTrue(cmd.contains("uninstall-hand.ps1"))
        assertTrue(cmd.contains("if(Test-Path"))
        assertTrue(!cmd.contains("Write-Host"))
    }

    @Test
    fun `tilde bundle dir expands outside quotes`() {
        val cmd = InstallCommand.unixLocalCommand("abc123", "~/wherevercode-hand-install")
        assertTrue(cmd.startsWith("cd ~/'wherevercode-hand-install' && "))
        assertTrue(!cmd.contains("cd '~/"))
    }

    @Test
    fun `powershell env bundle dir expands in double quotes`() {
        val cmd = InstallCommand.windowsLocalCommand(
            "abc123", "\$env:LOCALAPPDATA\\wherevercode-hand-install",
        )
        assertTrue(cmd.startsWith("cd \"\$env:LOCALAPPDATA\\wherevercode-hand-install\"; "))
    }

    @Test
    fun `shell quote escapes single quotes`() {
        assertEquals("'a'\\''b'", InstallCommand.shellQuote("a'b"))
    }

    @Test
    fun `powershell quote doubles single quotes`() {
        assertEquals("'a''b'", InstallCommand.psQuote("a'b"))
    }
}
