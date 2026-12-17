package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ScreenLegGateTest {

    private fun element(label: String) = NumberedElement(
        number = 3,
        identity = NodeIdentity(
            packageName = "com.example.target", windowId = 7,
            className = "android.widget.Button", text = label,
            contentDescription = "", viewIdResourceName = "id/pay",
            clickable = true, enabled = true, checked = false,
            selected = false, bounds = "0,0,100,50",
        ),
        label = label, password = false,
    )

    private fun observation() = Observation(
        targetPackage = "com.example.target",
        foregroundPackage = "com.example.target",
        windowId = 7, version = 42, elements = listOf(element("付款")),
    )

    @Test
    fun `confirmation is one-time and expires`() {
        val gate = ConfirmationGate()
        val pending = gate.request(element("付款"), observation(), nowMs = 1000)
        assertNotNull(pending)
        // second request while one is pending is refused
        assertNull(gate.request(element("付款"), observation(), nowMs = 2000))
        assertNotNull(gate.approve(pending!!.id, nowMs = 3000))
        // consumed: cannot approve twice
        assertNull(gate.approve(pending.id, nowMs = 4000))

        val gate2 = ConfirmationGate()
        val p2 = gate2.request(element("删除"), observation(), nowMs = 0, ttlMs = 1000)!!
        assertNull(gate2.approve(p2.id, nowMs = 2000))
        assertNull(gate2.current(nowMs = 2000))
    }

    @Test
    fun `reject clears pending and blocks approve`() {
        val gate = ConfirmationGate()
        val pending = gate.request(element("发送"), observation(), nowMs = 0)!!
        assertTrue(gate.reject(pending.id))
        assertNull(gate.approve(pending.id, nowMs = 1))
        assertFalse(gate.reject(pending.id))
    }

    @Test
    fun `irreversible classifier covers send delete pay`() {
        assertTrue(IrreversibleClassifier.isIrreversible("发送"))
        assertTrue(IrreversibleClassifier.isIrreversible("删除账号"))
        assertTrue(IrreversibleClassifier.isIrreversible("确认付款"))
        assertFalse(IrreversibleClassifier.isIrreversible("设置"))
        assertFalse(IrreversibleClassifier.isIrreversible("模型"))
    }

    @Test
    fun `audit log is bounded and ordered`() {
        val log = ScreenAuditLog(max = 3)
        repeat(5) { log.add("click", "#$it", "CLICKED", nowMs = it.toLong()) }
        val tail = log.tail(10)
        assertEquals(3, tail.size)
        assertEquals("#2", tail.first().detail)
        assertEquals("#4", tail.last().detail)
    }

    private fun auditedGate(events: MutableList<Triple<String, String, String>>) =
        ConfirmationGate { action, detail, outcome -> events += Triple(action, detail, outcome) }

    @Test
    fun `approve audits and arms execution exactly once`() {
        val events = mutableListOf<Triple<String, String, String>>()
        val gate = auditedGate(events)
        val pending = gate.request(element("新对话"), observation(), nowMs = 0)!!
        // Approval is recorded before any execution attempt, and arms the
        // action instead of consuming it into the void (diagnostics page
        // is not the page holding the element).
        assertNotNull(gate.approve(pending.id, nowMs = 1000))
        assertEquals(listOf("confirm_approve"), events.map { it.first })
        assertEquals("APPROVED_ARMED", events[0].third)
        assertNull(gate.current(nowMs = 1000))
        assertEquals(pending.id, gate.approved(nowMs = 1000)?.id)
        // Cannot approve twice; the failed attempt is audited too.
        assertNull(gate.approve(pending.id, nowMs = 2000))
        assertEquals("REJECTED_NO_PENDING_OR_EXPIRED", events.last().third)
        // A new request is refused while an approved action is still armed.
        assertNull(gate.request(element("付款"), observation(), nowMs = 2000))
        // Execution consumes the armed approval exactly once.
        assertTrue(gate.consumeApproved(pending.id))
        assertFalse(gate.consumeApproved(pending.id))
        assertNull(gate.approved(nowMs = 2000))
    }

    @Test
    fun `armed approval expires with audit if user never returns`() {
        val events = mutableListOf<Triple<String, String, String>>()
        val gate = auditedGate(events)
        val pending = gate.request(element("删除"), observation(), nowMs = 0)!!
        gate.approve(pending.id, nowMs = 0)
        assertNotNull(gate.approved(nowMs = ConfirmationGate.APPROVED_TTL_MS - 1))
        assertNull(gate.approved(nowMs = ConfirmationGate.APPROVED_TTL_MS + 1))
        assertEquals("confirm_approve_expire", events.last().first)
        assertEquals("EXPIRED_NOT_EXECUTED", events.last().third)
        // Expiry is audited once, not on every later poll.
        val count = events.size
        assertNull(gate.approved(nowMs = ConfirmationGate.APPROVED_TTL_MS + 2000))
        assertEquals(count, events.size)
    }

    @Test
    fun `pending expiry and expired approve are audited`() {
        val events = mutableListOf<Triple<String, String, String>>()
        val gate = auditedGate(events)
        val pending = gate.request(element("发送"), observation(), nowMs = 0, ttlMs = 1000)!!
        assertNull(gate.approve(pending.id, nowMs = 2000))
        assertEquals(listOf("confirm_expire", "confirm_approve"), events.map { it.first })
        assertNull(gate.approved(nowMs = 2000))
        // After expiry a fresh request succeeds and gets a new id.
        val next = gate.request(element("发送"), observation(), nowMs = 3000)!!
        assertTrue(next.id > pending.id)
    }

    @Test
    fun `reject audits pending armed and unknown`() {
        val events = mutableListOf<Triple<String, String, String>>()
        val gate = auditedGate(events)
        val pending = gate.request(element("付款"), observation(), nowMs = 0)!!
        assertTrue(gate.reject(pending.id))
        assertEquals("confirm_reject", events.last().first)
        assertFalse(gate.reject(pending.id))
        assertEquals("NOT_FOUND", events.last().third)

        val p2 = gate.request(element("付款"), observation(), nowMs = 0)!!
        gate.approve(p2.id, nowMs = 0)
        assertTrue(gate.reject(p2.id))
        assertEquals("confirm_approve_cancelled", events.last().first)
        assertNull(gate.approved(nowMs = 0))
    }

    @Test
    fun `clear audits pending and armed`() {
        val events = mutableListOf<Triple<String, String, String>>()
        val gate = auditedGate(events)
        gate.request(element("删除"), observation(), nowMs = 0)
        gate.clear("retarget")
        assertEquals(listOf("confirm_clear"), events.map { it.first })
        assertEquals("retarget", events.last().third)
        assertNull(gate.current(nowMs = 0))

        val p2 = gate.request(element("删除"), observation(), nowMs = 0)!!
        gate.approve(p2.id, nowMs = 0)
        gate.clear("emergency_stop")
        assertEquals("confirm_approve_clear", events.last().first)
        assertNull(gate.approved(nowMs = 0))
    }

    @Test
    fun `approved match classification refuses duplicates`() {
        val el = element("新对话")
        val fp = el.identity.fingerprint()
        assertEquals(ApprovedMatch.NOT_PRESENT,
            ConfirmationExecution.classify(listOf(element("设置")), fp))
        assertEquals(ApprovedMatch.UNIQUE,
            ConfirmationExecution.classify(listOf(element("设置"), el), fp))
        assertEquals(ApprovedMatch.AMBIGUOUS,
            ConfirmationExecution.classify(listOf(el, el.copy(number = 4)), fp))
    }

    // -- Approved-execution concurrency (GPT final review P0) ----------
    // These drive ApprovedExecutionCoordinator, the exact entry point
    // ScreenLegAccessibilityService delegates to from approve and from
    // every accessibility event, with a fake injection counter.

    private fun armedGate(nowMs: Long = 0): Pair<ConfirmationGate, PendingConfirmation> {
        val gate = ConfirmationGate()
        val pending = gate.request(element("付款"), observation(), nowMs = nowMs)!!
        gate.approve(pending.id, nowMs = nowMs)
        return gate to pending
    }

    @Test
    fun `concurrent events own one retry cycle and inject at most once`() {
        val (gate, pending) = armedGate()
        val coordinator = ApprovedExecutionCoordinator(gate)
        val injections = AtomicInteger(0)
        val started = AtomicInteger(0)
        val ready = CountDownLatch(8)
        val go = CountDownLatch(1)
        val threads = (1..8).map {
            Thread {
                ready.countDown()
                go.await(5, TimeUnit.SECONDS)
                val ran = coordinator.tryRun(
                    pending.id, nowMs = { 1000L }, maxAttempts = 6, sleeper = {},
                ) { armed ->
                    // Service attempt shape: claim, inject, consume.
                    if (gate.tryClaimApprovedInjection(armed.id, nowMs = 1000)) {
                        Thread.sleep(50)
                        injections.incrementAndGet()
                        gate.consumeApproved(armed.id)
                    }
                    true
                }
                if (ran) started.incrementAndGet()
            }
        }
        threads.forEach { it.start() }
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        go.countDown()
        threads.forEach { it.join(10_000) }
        assertEquals(1, started.get())
        assertEquals(1, injections.get())
        assertNull(gate.approved(nowMs = 1000))
    }

    @Test
    fun `cancel during execution blocks the pending injection`() {
        val (gate, pending) = armedGate()
        val coordinator = ApprovedExecutionCoordinator(gate)
        val injections = AtomicInteger(0)
        val inAttempt = CountDownLatch(1)
        val release = CountDownLatch(1)
        val owner = Thread {
            coordinator.tryRun(
                pending.id, nowMs = { 1000L }, maxAttempts = 6, sleeper = {},
            ) { armed ->
                inAttempt.countDown()
                release.await(5, TimeUnit.SECONDS)
                // Cancel landed while observing: claim must fail.
                if (gate.tryClaimApprovedInjection(armed.id, nowMs = 1000)) {
                    injections.incrementAndGet()
                    gate.consumeApproved(armed.id)
                }
                true
            }
        }
        owner.start()
        assertTrue(inAttempt.await(5, TimeUnit.SECONDS))
        // A second event cannot take ownership while the owner runs.
        assertFalse(coordinator.tryStart(pending.id) { 1000L })
        assertTrue(gate.reject(pending.id))
        release.countDown()
        owner.join(10_000)
        assertEquals(0, injections.get())
        assertNull(gate.approved(nowMs = 1000))
    }

    @Test
    fun `expiry during execution blocks the pending injection`() {
        val (gate, pending) = armedGate()
        val coordinator = ApprovedExecutionCoordinator(gate)
        val now = AtomicLong(1000)
        val injections = AtomicInteger(0)
        val inAttempt = CountDownLatch(1)
        val release = CountDownLatch(1)
        val owner = Thread {
            coordinator.tryRun(
                pending.id, nowMs = { now.get() }, maxAttempts = 6, sleeper = {},
            ) { armed ->
                inAttempt.countDown()
                release.await(5, TimeUnit.SECONDS)
                if (gate.tryClaimApprovedInjection(armed.id, nowMs = now.get())) {
                    injections.incrementAndGet()
                    gate.consumeApproved(armed.id)
                }
                true
            }
        }
        owner.start()
        assertTrue(inAttempt.await(5, TimeUnit.SECONDS))
        now.set(ConfirmationGate.APPROVED_TTL_MS + 1)
        assertNull(gate.approved(nowMs = now.get()))
        release.countDown()
        owner.join(10_000)
        assertEquals(0, injections.get())
    }

    @Test
    fun `claim is single and cancel or clear invalidates it before inject`() {
        val (gate, pending) = armedGate()
        val coordinator = ApprovedExecutionCoordinator(gate)
        assertTrue(coordinator.tryStart(pending.id) { 1000L })
        // No second owner, and only one injection claim per attempt.
        assertFalse(coordinator.tryStart(pending.id) { 1000L })
        assertTrue(gate.tryClaimApprovedInjection(pending.id, nowMs = 1000))
        assertFalse(gate.tryClaimApprovedInjection(pending.id, nowMs = 1000))
        assertTrue(gate.isApprovedInjectionClaimCurrent(pending.id, nowMs = 1000))
        // Transient enqueue refusal hands the claim back for a retry by
        // the same owner, still within the same ownership cycle.
        assertTrue(gate.releaseApprovedInjectionClaim(pending.id))
        assertTrue(gate.tryClaimApprovedInjection(pending.id, nowMs = 1000))
        // Cancel after the claim invalidates it: pre-inject validation
        // fails, so the owner must not inject.
        assertTrue(gate.reject(pending.id))
        assertFalse(gate.isApprovedInjectionClaimCurrent(pending.id, nowMs = 1000))
        assertFalse(gate.tryClaimApprovedInjection(pending.id, nowMs = 1000))
        coordinator.abandon(pending.id)

        val (gate2, p2) = armedGate()
        val coordinator2 = ApprovedExecutionCoordinator(gate2)
        assertTrue(coordinator2.tryStart(p2.id) { 1000L })
        assertTrue(gate2.tryClaimApprovedInjection(p2.id, nowMs = 1000))
        gate2.clear("emergency_stop")
        assertFalse(gate2.isApprovedInjectionClaimCurrent(p2.id, nowMs = 1000))
        coordinator2.abandon(p2.id)
    }

    @Test
    fun `cancelQueued removes only the queued request`() {
        val queue = ScreenLegActionQueue()
        val req = queue.enqueue(3, "fp", 42, 7, "com.example.target", "付款")!!
        assertTrue(queue.cancelQueued(req.id))
        assertFalse(queue.cancelQueued(req.id))
        assertNull(queue.takeNext())
        assertEquals(ActionState.CANCELLED, queue.stateOf(req.id))
    }
}
