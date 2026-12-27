package wherevercode.agent.core.screenleg

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Generation gate for ScreenCommandBridge: stop() during a blocking
 * long-poll must invalidate the in-flight generation so its claim
 * result is never executed after stop/restart (review 86b2952c).
 */
internal class BridgeGenerationGate {
    private val running = AtomicBoolean(false)
    private val generation = AtomicLong(0)

    /** Returns the new generation, or -1 if already running. */
    fun start(): Long {
        if (!running.compareAndSet(false, true)) return -1L
        return generation.incrementAndGet()
    }

    fun stop() {
        generation.incrementAndGet()
        running.set(false)
    }

    fun isCurrent(gen: Long): Boolean = running.get() && generation.get() == gen
}

/** Coordinate bounds: finite, non-negative, within screen width/height. */
internal object CoordinateGate {
    fun validTap(parts: List<Float>, width: Int, height: Int): Boolean =
        parts.size == 2 && validPoint(parts[0], parts[1], width, height)

    fun validSwipe(parts: List<Float>, width: Int, height: Int): Boolean =
        parts.size == 4 &&
            validPoint(parts[0], parts[1], width, height) &&
            validPoint(parts[2], parts[3], width, height)

    private fun validPoint(x: Float, y: Float, width: Int, height: Int): Boolean =
        x.isFinite() && y.isFinite() && x >= 0f && y >= 0f &&
            width > 0 && height > 0 && x <= width && y <= height
}
