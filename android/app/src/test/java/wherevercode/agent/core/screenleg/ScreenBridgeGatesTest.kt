package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ScreenBridgeGatesTest {

    @Test
    fun stopDuringLongPollInvalidatesInFlightGeneration() {
        val gate = BridgeGenerationGate()
        val gen = gate.start()
        assertTrue(gen > 0)
        assertEquals(-1L, gate.start())
        val claimStarted = CountDownLatch(1)
        val claimReturned = CountDownLatch(1)
        var executed = false
        val worker = Thread {
            claimStarted.countDown()
            // Blocking long-poll claim; returns only after stop().
            claimReturned.await(5, TimeUnit.SECONDS)
            if (gate.isCurrent(gen)) executed = true
        }
        worker.start()
        assertTrue(claimStarted.await(5, TimeUnit.SECONDS))
        gate.stop()
        val gen2 = gate.start()
        assertTrue(gen2 > gen)
        claimReturned.countDown()
        worker.join(5000)
        assertFalse("stale generation must not execute", executed)
        assertFalse(gate.isCurrent(gen))
        assertTrue(gate.isCurrent(gen2))
        gate.stop()
        assertFalse(gate.isCurrent(gen2))
    }

    @Test
    fun coordinateUpperBoundRejectsOffScreen() {
        assertTrue(CoordinateGate.validTap(listOf(1080f, 2400f), 1080, 2400))
        assertTrue(CoordinateGate.validTap(listOf(0f, 0f), 1080, 2400))
        assertFalse(CoordinateGate.validTap(listOf(1081f, 100f), 1080, 2400))
        assertFalse(CoordinateGate.validTap(listOf(100f, 2401f), 1080, 2400))
        assertFalse(CoordinateGate.validTap(listOf(Float.NaN, 1f), 1080, 2400))
        assertFalse(CoordinateGate.validTap(listOf(Float.POSITIVE_INFINITY, 1f), 1080, 2400))
        assertFalse(CoordinateGate.validTap(listOf(-1f, 1f), 1080, 2400))
        assertTrue(CoordinateGate.validSwipe(listOf(0f, 0f, 1080f, 2400f), 1080, 2400))
        assertFalse(CoordinateGate.validSwipe(listOf(0f, 0f, 2000f, 10f), 1080, 2400))
        assertFalse(CoordinateGate.validSwipe(listOf(0f, 0f, 10f, 9999f), 1080, 2400))
    }
}
