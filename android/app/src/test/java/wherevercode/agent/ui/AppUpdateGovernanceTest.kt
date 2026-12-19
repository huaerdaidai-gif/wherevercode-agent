package wherevercode.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 检查更新治理：Android 专属入口、GitHub 模式不展示 Drive 路径、
 * 断开/清密钥/打开安装器失败不报假成功。
 */
class AppUpdateGovernanceTest {

    @Test
    fun `drive controls only visible in drive mode`() {
        assertFalse(AppUpdateGovernance.driveControlsVisible(driveConfigured = false))
        assertTrue(AppUpdateGovernance.driveControlsVisible(driveConfigured = true))
    }

    @Test
    fun `github mode status names android-only entry and public source`() {
        val status = AppUpdateGovernance.githubModeStatus(driveConfigured = false)
        assertTrue(status!!.contains("Android 专属"))
        assertTrue(status.contains("iOS 不使用此更新方式"))
        assertTrue(status.contains("GitHub Releases"))
        assertNull(AppUpdateGovernance.githubModeStatus(driveConfigured = true))
    }

    @Test
    fun `sign out failure does not claim disconnected`() {
        assertEquals("已断开 Google Drive。", AppUpdateGovernance.signOutStatus(null))
        val failed = AppUpdateGovernance.signOutStatus(RuntimeException("keystore down"))
        assertTrue(failed.contains("失败"))
        assertTrue(failed.contains("未确认已断开"))
        assertFalse(failed.startsWith("已断开"))
    }

    @Test
    fun `clear secret failure does not claim cleared`() {
        assertEquals(
            "已清除 Google OAuth 客户端密钥。",
            AppUpdateGovernance.clearSecretNote(null),
        )
        val failed = AppUpdateGovernance.clearSecretNote(RuntimeException("keystore down"))
        assertTrue(failed.contains("失败"))
        assertTrue(failed.contains("未确认已清除"))
        assertFalse(failed.startsWith("已清除"))
    }

    @Test
    fun `install failure says not installed and retryable`() {
        val status = AppUpdateGovernance.installFailureStatus(RuntimeException("no installer"))
        assertTrue(status.contains("未安装"))
        assertTrue(status.contains("重试"))
    }
}
