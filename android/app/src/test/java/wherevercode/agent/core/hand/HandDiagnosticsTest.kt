package wherevercode.agent.core.hand

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HandDiagnosticsTest {

    @Before
    fun setUp() {
        HandDiagnostics.resetForTest()
    }

    @Test
    fun `status line carries state uptime heartbeat wakelock foreground`() {
        HandDiagnostics.recordState("starting", nowMs = 1_000)
        HandDiagnostics.recordState("running", nowMs = 2_000)
        HandDiagnostics.recordWakeLock(true)
        HandDiagnostics.recordForeground(true)
        HandDiagnostics.recordHeartbeat(nowMs = 32_000)
        val line = HandDiagnostics.statusLine(nowMs = 42_000)
        assertTrue(line.contains("state=running"))
        assertTrue(line.contains("heartbeat_age_s=10"))
        assertTrue(line.contains("heartbeats=1"))
        assertTrue(line.contains("wakelock=held"))
        assertTrue(line.contains("foreground=true"))
    }

    @Test
    fun `error is shown in full not truncated to one line`() {
        val deep = RuntimeException("outer failure", IllegalArgumentException("inner cause detail"))
        HandDiagnostics.recordError(deep, nowMs = 5_000)
        assertEquals("failed", HandDiagnostics.state)
        val report = HandDiagnostics.detailedReport(nowMs = 6_000)
        assertTrue(report.contains("outer failure"))
        assertTrue(report.contains("inner cause detail"))
        assertTrue(report.contains("HandDiagnosticsTest"))
        // 状态行只带首行，全文在 detailedReport。
        assertTrue(HandDiagnostics.statusLine(nowMs = 6_000).contains("outer failure"))
    }

    @Test
    fun `stopped clears wakelock and foreground flags`() {
        HandDiagnostics.recordWakeLock(true)
        HandDiagnostics.recordForeground(true)
        HandDiagnostics.recordState("user_stopped", nowMs = 100)
        assertTrue(HandDiagnostics.statusLine(nowMs = 100).contains("wakelock=released"))
        assertTrue(HandDiagnostics.statusLine(nowMs = 100).contains("foreground=false"))
    }

    @Test
    fun `clear error returns failed state to stopped`() {
        HandDiagnostics.recordErrorMessage("boom", nowMs = 10)
        assertEquals("failed", HandDiagnostics.state)
        HandDiagnostics.clearError()
        assertEquals("", HandDiagnostics.lastError)
        assertEquals("stopped", HandDiagnostics.state)
    }
}
