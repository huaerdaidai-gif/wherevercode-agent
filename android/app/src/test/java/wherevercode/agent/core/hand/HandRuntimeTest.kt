package wherevercode.agent.core.hand

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HandRuntimeTest {

    @Before
    fun setUp() {
        HandRuntime.resetForTest()
    }

    @Test
    fun `auto start only when enabled and not user stopped`() {
        assertTrue(HandRuntime.shouldAutoStart(enabledPersisted = true, userStoppedPersisted = false))
        assertFalse(HandRuntime.shouldAutoStart(enabledPersisted = true, userStoppedPersisted = true))
        assertFalse(HandRuntime.shouldAutoStart(enabledPersisted = false, userStoppedPersisted = false))
        assertFalse(HandRuntime.shouldAutoStart(enabledPersisted = false, userStoppedPersisted = true))
    }

    @Test
    fun `app start with persisted user stop does not start and reports user_stopped`() {
        val start = HandRuntime.onAppStart(enabledPersisted = true, userStoppedPersisted = true, nowMs = 1_000)
        assertFalse(start)
        assertEquals(HandRuntime.Phase.USER_STOPPED, HandRuntime.phase)
        assertEquals(HandRuntime.Health.USER_STOPPED, HandRuntime.health(1_000))
        assertEquals("user_stopped", HandDiagnostics.state)
        assertFalse(HandRuntime.running)
    }

    @Test
    fun `start running heartbeat health then stale`() {
        val gen = HandRuntime.beginStart(nowMs = 10_000)
        assertEquals(HandRuntime.Health.STARTING, HandRuntime.health(10_000))
        assertTrue(HandRuntime.markRunning(gen, nowMs = 11_000))
        assertTrue(HandRuntime.running)
        assertEquals(HandRuntime.Health.HEALTHY, HandRuntime.health(11_000))
        assertTrue(HandRuntime.heartbeat(gen, nowMs = 41_000))
        assertEquals(HandRuntime.Health.HEALTHY, HandRuntime.health(41_000 + HandRuntime.HEARTBEAT_STALE_MS))
        assertEquals(
            HandRuntime.Health.STALE,
            HandRuntime.health(41_000 + HandRuntime.HEARTBEAT_STALE_MS + 1),
        )
    }

    @Test
    fun `stale generation callbacks cannot revive after user stop`() {
        val gen = HandRuntime.beginStart(nowMs = 0)
        HandRuntime.markUserStopped(nowMs = 100)
        // 旧线程迟到回报成功/心跳/失败：一律忽略，状态保持用户停止。
        assertFalse(HandRuntime.markRunning(gen, nowMs = 200))
        assertFalse(HandRuntime.heartbeat(gen, nowMs = 200))
        assertFalse(HandRuntime.markFailed(gen, RuntimeException("late"), nowMs = 200))
        assertEquals(HandRuntime.Phase.USER_STOPPED, HandRuntime.phase)
        assertFalse(HandRuntime.running)
    }

    @Test
    fun `failure records full error and health failed`() {
        val gen = HandRuntime.beginStart(nowMs = 0)
        assertTrue(HandRuntime.markFailed(gen, IllegalStateException("relay down"), nowMs = 500))
        assertEquals(HandRuntime.Health.FAILED, HandRuntime.health(500))
        assertTrue(HandDiagnostics.lastError.contains("IllegalStateException"))
        assertTrue(HandDiagnostics.lastError.contains("relay down"))
        assertTrue(HandDiagnostics.detailedReport(500).contains("relay down"))
    }

    @Test
    fun `failed phase survives subsequent service stop`() {
        val gen = HandRuntime.beginStart(nowMs = 0)
        assertTrue(HandRuntime.markFailed(gen, RuntimeException("boom"), nowMs = 10))
        assertTrue(HandRuntime.markStopped(gen, nowMs = 20))
        assertEquals(HandRuntime.Phase.FAILED, HandRuntime.phase)
        assertEquals("failed", HandDiagnostics.state)
        assertTrue(HandDiagnostics.lastError.contains("boom"))
    }

    @Test
    fun `restart after stop gets new generation and old callbacks ignored`() {
        val gen1 = HandRuntime.beginStart(nowMs = 0)
        assertTrue(HandRuntime.markRunning(gen1, nowMs = 10))
        assertTrue(HandRuntime.markStopped(gen1, nowMs = 20))
        val gen2 = HandRuntime.beginStart(nowMs = 30)
        assertTrue(gen2 > gen1)
        assertFalse(HandRuntime.markRunning(gen1, nowMs = 40))
        assertTrue(HandRuntime.markRunning(gen2, nowMs = 40))
        assertEquals(2L, HandRuntime.startCount)
    }
}
