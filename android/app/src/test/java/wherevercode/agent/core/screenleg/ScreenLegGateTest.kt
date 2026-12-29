package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Test
import java.util.Collections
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


    // -- Service-level executor (GPT round-3 P0-2/3/4) -----------------
    // These drive ApprovedInjectionExecutor, the exact protocol
    // ScreenLegAccessibilityService delegates to, against the real
    // ConfirmationGate, ScreenLegActionQueue and audit sink. Only the
    // Android edges are faked: observe, enqueue (real queue enqueue),
    // and inject (takeQueued + tryEnterInjecting + complete, the same
    // queue transitions executeQueued performs around performAction).

    private fun armedAudited(
        events: MutableList<Triple<String, String, String>>,
    ): Pair<ConfirmationGate, PendingConfirmation> {
        val gate = auditedGate(events)
        val pending = gate.request(element("付款"), observation(), nowMs = 0)!!
        gate.approve(pending.id, nowMs = 0)
        return gate to pending
    }

    private fun realEnqueue(queue: ScreenLegActionQueue) =
        { obs: Observation, el: NumberedElement ->
            queue.enqueue(el.number, el.identity.fingerprint(), obs.version,
                obs.windowId, obs.targetPackage, el.label)
        }

    private fun serviceInject(
        queue: ScreenLegActionQueue,
        injections: AtomicInteger,
        outcome: ClickOutcome = ClickOutcome.CLICKED,
    ) = { req: ClickRequest ->
        // Mirror executeQueued/executeTaken honestly: an injection is
        // counted only when this exact request holds running AND the
        // injecting gate accepts it. A lost takeQueued (another
        // execution owns running) injects nothing and completes
        // nothing; a refused injecting gate completes as stopped.
        if (queue.takeQueued(req.id) == null) {
            ClickOutcome.REJECTED_STALE_OBSERVATION
        } else if (!queue.tryEnterInjecting(req.id)) {
            queue.complete(req.id, ClickOutcome.REJECTED_STOPPED)
            ClickOutcome.REJECTED_STOPPED
        } else {
            injections.incrementAndGet()
            queue.complete(req.id, outcome)
            outcome
        }
    }

    private fun executorFor(
        gate: ConfirmationGate,
        queue: ScreenLegActionQueue,
        events: MutableList<Triple<String, String, String>>,
        now: AtomicLong = AtomicLong(1000),
    ) = ApprovedInjectionExecutor(gate, { queue },
        { a, d, o -> events += Triple(a, d, o) }, { now.get() })

    @Test
    fun `executor concurrent events inject exactly once with single terminal audit`() {
        val events = Collections.synchronizedList(
            mutableListOf<Triple<String, String, String>>())
        val (gate, pending) = armedAudited(events)
        val queue = ScreenLegActionQueue()
        val executor = executorFor(gate, queue, events)
        val coordinator = ApprovedExecutionCoordinator(gate)
        val injections = AtomicInteger(0)
        val started = AtomicInteger(0)
        val requestId = AtomicLong(-1)
        val ready = CountDownLatch(8)
        val go = CountDownLatch(1)
        val threads = (1..8).map {
            Thread {
                ready.countDown()
                go.await(5, TimeUnit.SECONDS)
                val ran = coordinator.tryRun(
                    pending.id, nowMs = { 1000L }, maxAttempts = 6, sleeper = {},
                ) { armed ->
                    executor.executeAttempt(armed, fromApprove = false,
                        observe = { observation() },
                        enqueue = { obs, el ->
                            realEnqueue(queue)(obs, el)
                                .also { r -> if (r != null) requestId.set(r.id) }
                        },
                        dropQueued = { req -> queue.cancelQueued(req.id) },
                        inject = { req ->
                            Thread.sleep(50)
                            serviceInject(queue, injections)(req)
                        },
                    ).terminal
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
        assertEquals(ActionState.DONE, queue.stateOf(requestId.get()))
        assertNull(gate.approved(nowMs = 1000))
        assertNull(gate.injecting())
        assertEquals(1, events.count { it.first == "confirm_approve_injecting" })
        assertEquals(1, events.count {
            it.first == "confirm_approve_click" && it.third == "CLICKED" })
    }

    @Test
    fun `executor cancel clear or expiry after claim blocks injection at begin`() {
        // Cancel after claim+enqueue, before begin: begin must fail.
        for (mode in listOf("cancel", "clear", "expiry")) {
            val events = mutableListOf<Triple<String, String, String>>()
            val (gate, pending) = armedAudited(events)
            val queue = ScreenLegActionQueue()
            val now = AtomicLong(1000)
            val executor = executorFor(gate, queue, events, now)
            val coordinator = ApprovedExecutionCoordinator(gate)
            assertTrue(coordinator.tryStart(pending.id) { now.get() })
            val injections = AtomicInteger(0)
            var requestId = -1L
            val result = executor.executeAttempt(pending, fromApprove = false,
                observe = { observation() },
                enqueue = { obs, el ->
                    val req = realEnqueue(queue)(obs, el)
                    if (req != null) requestId = req.id
                    when (mode) {
                        "cancel" -> assertTrue(gate.reject(pending.id))
                        "clear" -> gate.clear("emergency_stop")
                        else -> now.set(ConfirmationGate.APPROVED_TTL_MS + 1)
                    }
                    req
                },
                dropQueued = { req -> queue.cancelQueued(req.id) },
                inject = serviceInject(queue, injections),
            )
            coordinator.abandon(pending.id)
            assertTrue("$mode terminal", result.terminal)
            assertEquals("$mode injections", 0, injections.get())
            assertEquals("$mode queue", ActionState.CANCELLED,
                queue.stateOf(requestId))
            assertNull(gate.injecting())
            assertTrue("$mode abort audit", events.any {
                it.third == "ABORTED_CANCELLED_OR_EXPIRED_BEFORE_INJECT" })
        }
    }

    @Test
    fun `executor cancel and expiry during injection are too late and never replay`() {
        val events = mutableListOf<Triple<String, String, String>>()
        val (gate, pending) = armedAudited(events)
        val queue = ScreenLegActionQueue()
        val now = AtomicLong(1000)
        val executor = executorFor(gate, queue, events, now)
        val coordinator = ApprovedExecutionCoordinator(gate)
        assertTrue(coordinator.tryStart(pending.id) { now.get() })
        val injections = AtomicInteger(0)
        var requestId = -1L
        val result = executor.executeAttempt(pending, fromApprove = false,
            observe = { observation() },
            enqueue = { obs, el ->
                realEnqueue(queue)(obs, el).also { if (it != null) requestId = it.id }
            },
            dropQueued = { req -> queue.cancelQueued(req.id) },
            inject = { req ->
                // Injection has linearized (begin won): cancel loses,
                // expiry cannot expire the INJECTING state.
                assertFalse(gate.reject(pending.id))
                now.set(ConfirmationGate.APPROVED_TTL_MS + 60_000)
                assertNotNull(gate.injecting())
                serviceInject(queue, injections)(req)
            },
        )
        coordinator.abandon(pending.id)
        assertTrue(result.terminal)
        assertEquals(1, injections.get())
        assertEquals(ActionState.DONE, queue.stateOf(requestId))
        assertTrue(events.any { it.third == "TOO_LATE_ALREADY_INJECTING" })
        assertEquals(1, events.count {
            it.first == "confirm_approve_click" && it.third == "CLICKED" })
        // No replay: a further attempt cannot inject again.
        val again = executor.executeAttempt(pending, fromApprove = false,
            observe = { observation() },
            enqueue = realEnqueue(queue),
            dropQueued = { req -> queue.cancelQueued(req.id) },
            inject = serviceInject(queue, injections),
        )
        assertTrue(again.terminal)
        assertEquals(1, injections.get())
    }

    @Test
    fun `executor exception during injection finishes uncertain and never replays`() {
        val events = mutableListOf<Triple<String, String, String>>()
        val (gate, pending) = armedAudited(events)
        val queue = ScreenLegActionQueue()
        val executor = executorFor(gate, queue, events)
        val coordinator = ApprovedExecutionCoordinator(gate)
        assertTrue(coordinator.tryStart(pending.id) { 1000L })
        val injections = AtomicInteger(0)
        var requestId = -1L
        val result = executor.executeAttempt(pending, fromApprove = false,
            observe = { observation() },
            enqueue = { obs, el ->
                realEnqueue(queue)(obs, el).also { if (it != null) requestId = it.id }
            },
            dropQueued = { req -> queue.cancelQueued(req.id) },
            inject = { req ->
                assertNotNull(queue.takeQueued(req.id))
                assertTrue(queue.tryEnterInjecting(req.id))
                injections.incrementAndGet()
                throw RuntimeException("boom")
            },
        )
        coordinator.abandon(pending.id)
        assertTrue(result.terminal)
        // Audit/error surface carries exception class only, never
        // the message/stack trace (strict sweep redaction).
        assertTrue(result.message.contains("RuntimeException"))
        assertFalse(result.message.contains("boom"))
        assertEquals(1, injections.get())
        // Uncertain result: queue UNKNOWN and frozen, approval finished.
        assertEquals(ActionState.UNKNOWN, queue.stateOf(requestId))
        assertTrue(queue.isFrozen())
        assertNull(gate.approved(nowMs = 1000))
        assertNull(gate.injecting())
        assertEquals(1, events.count {
            it.first == "confirm_approve_click" && it.third.startsWith("ERROR") })
    }

    @Test
    fun `executor transient enqueue refusal and busy queue keep approval armed`() {
        val events = mutableListOf<Triple<String, String, String>>()
        val (gate, pending) = armedAudited(events)
        val queue = ScreenLegActionQueue()
        val executor = executorFor(gate, queue, events)
        val coordinator = ApprovedExecutionCoordinator(gate)
        assertTrue(coordinator.tryStart(pending.id) { 1000L })
        val injections = AtomicInteger(0)
        // Busy queue: another request running.
        val other = queue.enqueue(3, "fp", 42, 7, "com.example.target", "设置")!!
        assertNotNull(queue.takeNext())
        val busy = executor.executeAttempt(pending, fromApprove = false,
            observe = { observation() },
            enqueue = realEnqueue(queue),
            dropQueued = { req -> queue.cancelQueued(req.id) },
            inject = serviceInject(queue, injections),
        )
        assertFalse(busy.terminal)
        assertEquals(0, injections.get())
        assertNotNull(gate.approved(nowMs = 1000))
        queue.complete(other.id, ClickOutcome.CLICKED)
        // Transient enqueue refusal hands the claim back.
        val refused = executor.executeAttempt(pending, fromApprove = false,
            observe = { observation() },
            enqueue = { _, _ -> null },
            dropQueued = { req -> queue.cancelQueued(req.id) },
            inject = serviceInject(queue, injections),
        )
        assertFalse(refused.terminal)
        assertNotNull(gate.approved(nowMs = 1000))
        // Same owner retries and injects exactly once.
        val done = executor.executeAttempt(pending, fromApprove = false,
            observe = { observation() },
            enqueue = realEnqueue(queue),
            dropQueued = { req -> queue.cancelQueued(req.id) },
            inject = serviceInject(queue, injections),
        )
        coordinator.abandon(pending.id)
        assertTrue(done.terminal)
        assertEquals(1, injections.get())
    }

    @Test
    fun `executor ordinary queue race after precheck keeps approval retryable`() {
        // P0-4 interleave: the hasRunning pre-check passes, then an
        // ordinary queue execution takes running before the approved
        // request can reserve it. The approval must NOT be consumed:
        // injections stay 0, no terminal audit is written, the queued
        // approved request is dropped, and the same owner can retry
        // once the queue frees up.
        val events = mutableListOf<Triple<String, String, String>>()
        val (gate, pending) = armedAudited(events)
        val queue = ScreenLegActionQueue()
        val executor = executorFor(gate, queue, events)
        val coordinator = ApprovedExecutionCoordinator(gate)
        assertTrue(coordinator.tryStart(pending.id) { 1000L })
        val injections = AtomicInteger(0)
        var approvedRequestId = -1L
        var ordinaryId = -1L
        val raced = executor.executeAttempt(pending, fromApprove = false,
            observe = { observation() },
            enqueue = { obs, el ->
                // Ordinary path wins running after the pre-check,
                // before the approved request is enqueued/reserved.
                val ordinary = queue.enqueue(3, "fp-ordinary", 42, 7,
                    "com.example.target", "设置")!!
                ordinaryId = ordinary.id
                assertNotNull(queue.takeNext())
                realEnqueue(queue)(obs, el)
                    .also { if (it != null) approvedRequestId = it.id }
            },
            dropQueued = { req -> queue.cancelQueued(req.id) },
            inject = serviceInject(queue, injections),
        )
        assertFalse("raced attempt stays retryable", raced.terminal)
        assertEquals(0, injections.get())
        assertNotNull("approval still armed", gate.approved(nowMs = 1000))
        assertNull(gate.injecting())
        assertEquals("dropped approved request",
            ActionState.CANCELLED, queue.stateOf(approvedRequestId))
        assertEquals("ordinary still running",
            ActionState.RUNNING, queue.stateOf(ordinaryId))
        assertEquals("no terminal audit yet", 0, events.count {
            it.first == "confirm_approve_click" })
        assertEquals(0, events.count {
            it.first == "confirm_approve_injecting" })
        // Queue frees up: the same owner retries and injects once.
        // While the approved request holds running, the ordinary
        // path cannot take anything.
        queue.complete(ordinaryId, ClickOutcome.CLICKED)
        val done = executor.executeAttempt(pending, fromApprove = false,
            observe = { observation() },
            enqueue = realEnqueue(queue),
            dropQueued = { req -> queue.cancelQueued(req.id) },
            inject = { req ->
                assertNull("ordinary path blocked while reserved",
                    queue.takeNext())
                serviceInject(queue, injections)(req)
            },
        )
        coordinator.abandon(pending.id)
        assertTrue(done.terminal)
        assertEquals(1, injections.get())
        assertNull(gate.approved(nowMs = 1000))
        assertNull(gate.injecting())
        assertEquals(1, events.count {
            it.first == "confirm_approve_injecting" })
        assertEquals(1, events.count {
            it.first == "confirm_approve_click" && it.third == "CLICKED" })
    }

    @Test
    fun `executor ambiguous fingerprint consumes without injecting`() {
        val events = mutableListOf<Triple<String, String, String>>()
        val (gate, pending) = armedAudited(events)
        val queue = ScreenLegActionQueue()
        val executor = executorFor(gate, queue, events)
        val coordinator = ApprovedExecutionCoordinator(gate)
        assertTrue(coordinator.tryStart(pending.id) { 1000L })
        val injections = AtomicInteger(0)
        val el = element("付款")
        val result = executor.executeAttempt(pending, fromApprove = false,
            observe = {
                observation().copy(elements = listOf(el, el.copy(number = 4)))
            },
            enqueue = realEnqueue(queue),
            dropQueued = { req -> queue.cancelQueued(req.id) },
            inject = serviceInject(queue, injections),
        )
        coordinator.abandon(pending.id)
        assertTrue(result.terminal)
        assertEquals(0, injections.get())
        assertEquals(0, queue.queuedCount())
        assertNull(gate.approved(nowMs = 1000))
        assertTrue(events.any { it.third == "REJECTED_AMBIGUOUS" })
    }

    @Test
    fun `begin and finish injection token is single use`() {
        val events = mutableListOf<Triple<String, String, String>>()
        val (gate, pending) = armedAudited(events)
        val coordinator = ApprovedExecutionCoordinator(gate)
        assertTrue(coordinator.tryStart(pending.id) { 1000L })
        assertTrue(gate.tryClaimApprovedInjection(pending.id, nowMs = 1000))
        val token = gate.beginApprovedInjection(pending.id, nowMs = 1000)
        assertNotNull(token)
        // Approval is consumed into INJECTING; no second begin.
        assertNull(gate.approved(nowMs = 1000))
        assertNull(gate.beginApprovedInjection(pending.id, nowMs = 1000))
        assertFalse(gate.finishApprovedInjection(pending.id, token!! + 999, "CLICKED"))
        assertTrue(gate.finishApprovedInjection(pending.id, token, "CLICKED"))
        assertFalse(gate.finishApprovedInjection(pending.id, token, "CLICKED"))
        coordinator.abandon(pending.id)
        assertEquals(1, events.count { it.first == "confirm_approve_click" })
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

    @Test
    fun `clickable container aggregates child text as label`() {
        // K70 drawer case: clickable container has no label, child TextView
        // holds "新对话"; aggregated label must let navigation click directly.
        val container = LabelNode(children = listOf(LabelNode(text = "新对话")))
        val label = ScreenLegLabelAggregator.aggregate(container)
        assertEquals("新对话", label)
        assertFalse(ScreenLegClickGate.requiresConfirmation(label))
        for (nav in listOf("新对话", "对话", "项目", "频道", "控制", "菜单", "返回")) {
            val navLabel = ScreenLegLabelAggregator.aggregate(
                LabelNode(children = listOf(LabelNode(text = nav))),
            )
            assertFalse(nav, ScreenLegClickGate.requiresConfirmation(navLabel))
        }
        // Nested child and content description are aggregated too.
        val nested = LabelNode(children = listOf(
            LabelNode(children = listOf(LabelNode(contentDescription = "菜单"))),
        ))
        assertEquals("菜单", ScreenLegLabelAggregator.aggregate(nested))
    }

    @Test
    fun `dangerous child text still requires confirmation`() {
        for (danger in listOf("发送", "删除", "付款", "支付", "凭证", "密码")) {
            val label = ScreenLegLabelAggregator.aggregate(
                LabelNode(children = listOf(LabelNode(text = "新对话"), LabelNode(text = danger))),
            )
            assertTrue(danger, ScreenLegClickGate.requiresConfirmation(label))
        }
        // Dangerous word only in a description, next to a safe text.
        val descLabel = ScreenLegLabelAggregator.aggregate(
            LabelNode(text = "新对话", contentDescription = "删除"),
        )
        assertTrue(ScreenLegClickGate.requiresConfirmation(descLabel))
        // No text anywhere: still confirmation.
        val blank = ScreenLegLabelAggregator.aggregate(
            LabelNode(children = listOf(LabelNode(), LabelNode(text = "  "))),
        )
        assertEquals("", blank)
        assertTrue(ScreenLegClickGate.requiresConfirmation(blank))
    }

    @Test
    fun `password text is never aggregated`() {
        val label = ScreenLegLabelAggregator.aggregate(
            LabelNode(children = listOf(
                LabelNode(text = "hunter2", contentDescription = "hunter2", password = true),
            )),
        )
        assertEquals("", label)
        assertTrue(ScreenLegClickGate.requiresConfirmation(label))
        // Password subtree is not entered, safe sibling still aggregates.
        val mixed = ScreenLegLabelAggregator.aggregate(
            LabelNode(children = listOf(
                LabelNode(text = "新对话"),
                LabelNode(password = true, children = listOf(LabelNode(text = "hunter2"))),
            )),
        )
        assertEquals("新对话", mixed)
        // A password root aggregates nothing.
        assertEquals("", ScreenLegLabelAggregator.aggregate(
            LabelNode(text = "hunter2", password = true),
        ))
    }

    @Test
    fun `aggregation depth and length are bounded and danger survives cap`() {
        var deep = LabelNode(text = "太深了")
        repeat(ScreenLegLabelAggregator.MAX_DEPTH + 2) { deep = LabelNode(children = listOf(deep)) }
        assertEquals("", ScreenLegLabelAggregator.aggregate(deep))

        val filler = (1..20).map { LabelNode(text = "普通条目编号$it-填充填充填充") }
        val label = ScreenLegLabelAggregator.aggregate(
            LabelNode(children = filler + LabelNode(text = "删除")),
        )
        assertTrue(label.length <= ScreenLegLabelAggregator.MAX_LABEL_CHARS)
        assertTrue(label.contains("删除"))
        assertTrue(ScreenLegClickGate.requiresConfirmation(label))
    }

    @Test
    fun `own app blank and dangerous buttons click directly`() {
        val own = ScreenLegClickGate.OWN_PACKAGE
        assertEquals("wherevercode.agent", own)
        for (label in listOf("", "  ", "发送", "删除", "付款", "支付", "凭证", "密码", "···", "设置")) {
            assertFalse(label, ScreenLegClickGate.requiresConfirmation(label, own, own))
        }
        assertTrue(ScreenLegClickGate.isOwnAppDirect(own, own))
    }

    @Test
    fun `other app blank and dangerous buttons still require confirmation`() {
        val other = "com.example.target"
        for (label in listOf("", "  ", "发送", "删除", "付款", "支付", "凭证", "密码")) {
            assertTrue(label, ScreenLegClickGate.requiresConfirmation(label, other, other))
        }
        // Ordinary navigation in other Apps still clicks directly.
        assertFalse(ScreenLegClickGate.requiresConfirmation("设置", other, other))
        assertFalse(ScreenLegClickGate.isOwnAppDirect(other, other))
    }

    @Test
    fun `package mismatch is never direct`() {
        val own = ScreenLegClickGate.OWN_PACKAGE
        val other = "com.example.target"
        // Claimed own App but measured foreground is another App: the
        // self-reported package must not unlock direct clicking.
        for (label in listOf("", "发送", "删除", "设置")) {
            assertTrue(label, ScreenLegClickGate.requiresConfirmation(label, other, own))
            assertTrue(label, ScreenLegClickGate.requiresConfirmation(label, own, other))
        }
        assertFalse(ScreenLegClickGate.isOwnAppDirect(other, own))
        assertFalse(ScreenLegClickGate.isOwnAppDirect(own, other))
        // Missing measured/claimed package falls back to the label gate.
        assertTrue(ScreenLegClickGate.requiresConfirmation("", null, own))
        assertTrue(ScreenLegClickGate.requiresConfirmation("删除", own, null))
        assertFalse(ScreenLegClickGate.requiresConfirmation("设置", null, null))
    }

    @Test
    fun `password input is refused in every package including own app`() {
        // ScreenLegInputGate takes no package argument by design, so no
        // package tier (own App included) can exempt a password field.
        assertEquals(
            "REJECTED_PASSWORD_FIELD",
            ScreenLegInputGate.rejection(password = true, editable = true),
        )
        assertEquals(
            "REJECTED_PASSWORD_FIELD",
            ScreenLegInputGate.rejection(password = true, editable = false),
        )
        assertEquals(
            "REJECTED_NOT_EDITABLE",
            ScreenLegInputGate.rejection(password = false, editable = false),
        )
        assertNull(ScreenLegInputGate.rejection(password = false, editable = true))
        // Password text is not aggregated even beside own-App labels.
        val label = ScreenLegLabelAggregator.aggregate(
            LabelNode(children = listOf(
                LabelNode(text = "发送"),
                LabelNode(text = "hunter2", password = true),
            )),
        )
        assertEquals("发送", label)
    }

    @Test
    fun `window picker finds target window when IME holds focus`() {
        // 319: connected=true but observe empty -- the active window
        // was not the target App. Picker must choose the target
        // package's window and never another package.
        val candidates = listOf(
            WindowCandidate("com.example.ime", isActive = true, isFocused = true, area = 500_000),
            WindowCandidate("wherevercode.agent", isActive = false, isFocused = false, area = 2_000_000),
            WindowCandidate("com.other.app", isActive = false, isFocused = false, area = 3_000_000),
        )
        assertEquals(1, ScreenLegWindowPicker.pick(candidates, "wherevercode.agent"))
        assertEquals(-1, ScreenLegWindowPicker.pick(candidates, "com.absent"))
        // Active target window wins over a larger inactive one.
        val two = listOf(
            WindowCandidate("wherevercode.agent", isActive = false, isFocused = false, area = 9_000_000),
            WindowCandidate("wherevercode.agent", isActive = true, isFocused = false, area = 100_000),
        )
        assertEquals(1, ScreenLegWindowPicker.pick(two, "wherevercode.agent"))
        // Covered by another App's application window: refuse.
        val covered = listOf(
            WindowCandidate("wherevercode.agent", isActive = false, isFocused = false, area = 2_000_000, type = 1, layer = 1, left = 0, top = 0, right = 1000, bottom = 2000),
            WindowCandidate("com.other.app", isActive = true, isFocused = true, area = 2_000_000, type = 1, layer = 2, left = 0, top = 0, right = 1000, bottom = 2000),
        )
        assertEquals(-1, ScreenLegWindowPicker.pick(covered, "wherevercode.agent"))
        // IME above target is allowed (focus-stealing case).
        val ime = listOf(
            WindowCandidate("wherevercode.agent", isActive = false, isFocused = false, area = 2_000_000, type = 1, layer = 1),
            WindowCandidate("com.example.ime", isActive = true, isFocused = true, area = 500_000, type = 2, layer = 2),
        )
        assertEquals(0, ScreenLegWindowPicker.pick(ime, "wherevercode.agent"))
        // System window largely covering target: refuse.
        val sysCovered = listOf(
            WindowCandidate("wherevercode.agent", false, false, 2_000_000, type = 1, layer = 1, left = 0, top = 0, right = 1000, bottom = 2000),
            WindowCandidate("", true, true, 1_500_000, type = 3, layer = 2, left = 0, top = 0, right = 1000, bottom = 1500),
        )
        assertEquals(-1, ScreenLegWindowPicker.pick(sysCovered, "wherevercode.agent"))
        // Thin status bar above target: allowed.
        val statusBar = listOf(
            WindowCandidate("wherevercode.agent", false, false, 2_000_000, type = 1, layer = 1, left = 0, top = 0, right = 1000, bottom = 2000),
            WindowCandidate("", false, false, 80_000, type = 3, layer = 2, left = 0, top = 0, right = 1000, bottom = 80),
        )
        assertEquals(0, ScreenLegWindowPicker.pick(statusBar, "wherevercode.agent"))
    }

    @Test
    fun epochPolicyContentChurnDoesNotStale() {
        // 2026-12-27: content events must not advance the click gate.
        assertFalse(ScreenLegEpochPolicy.isStructural(
            ScreenLegEpochPolicy.TYPE_WINDOW_CONTENT_CHANGED))
        assertTrue(ScreenLegEpochPolicy.isStructural(
            ScreenLegEpochPolicy.TYPE_WINDOW_STATE_CHANGED))
        assertTrue(ScreenLegEpochPolicy.isStructural(
            ScreenLegEpochPolicy.TYPE_WINDOWS_CHANGED))
        // TTL gate.
        assertTrue(ScreenLegEpochPolicy.isFresh(1_000, 1_000))
        assertTrue(ScreenLegEpochPolicy.isFresh(1_000, 6_000))
        assertFalse(ScreenLegEpochPolicy.isFresh(1_000, 6_001))
        assertFalse(ScreenLegEpochPolicy.isFresh(0, 1_000))
        // Post-verify three states; content movement is not evidence.
        assertEquals(ClickOutcome.REJECTED_PERFORM_FAILED,
            ScreenLegEpochPolicy.postVerify(false, true))
        assertEquals(ClickOutcome.CLICKED,
            ScreenLegEpochPolicy.postVerify(true, true))
        assertEquals(ClickOutcome.CLICKED_UNCONFIRMED,
            ScreenLegEpochPolicy.postVerify(true, false))
    }

    @Test
    fun `host strict args reject coercion before service`() {
        // Bad args are refused at the host boundary even with no
        // accessibility service connected; opt* coercion is gone.
        val bad = listOf(
            "screen_status" to "{\"junk\":1}",
            "screen_observe" to "{\"junk\":1}",
            "screen_click" to "{\"element\":\"1\"}",
            "screen_click" to "{\"element\":1.9}",
            "screen_swipe" to
                "{\"element\":1,\"direction\":\"diagonal\"}",
            "screen_input" to "{\"element\":1,\"text\":5}",
            "screen_ocr_locate" to
                "{\"text\":\"a\",\"exact\":\"true\"}",
            "screen_volume" to "{\"op\":true}",
            "screen_brightness" to "{\"percent\":\"50\"}",
            "screen_app_list" to "{\"limit\":10,\"junk\":1}",
            "screen_app_uninstall" to "{\"package\":true}",
            "screen_wifi" to "{\"state\":true}",
            "screen_dnd" to "{\"state\":\"on\",\"mode\":1}",
            "screen_torch" to "{\"state\":\"toggle\"}",
            "screen_vibrate" to "{\"duration_ms\":\"100\"}",
            "screen_dialog" to "{\"op\":true}",
            "screen_stop" to "{\"junk\":1}",
            "screen_screenshot" to "{\"junk\":1}",
            "screen_record_stop" to
                "{\"include_base64\":\"true\"}",
            "screen_capture_release" to "{\"junk\":1}",
            "screen_device_status" to "{\"junk\":1}",
        )
        for ((action, json) in bad) {
            val out = ScreenLegHost.handle(action, JSONObject(json))
            assertEquals("$action $json", "screen_bad_args",
                out.optString("error"))
        }
    }
}
