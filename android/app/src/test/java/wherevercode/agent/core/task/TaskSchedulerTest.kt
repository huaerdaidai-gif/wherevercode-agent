package wherevercode.agent.core.task

import com.wherevercode.bindings.TaskKind
import com.wherevercode.bindings.TaskState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import wherevercode.agent.core.control.InMemoryControlStore
import wherevercode.agent.AgentDiscovery
import wherevercode.agent.rustcore.RustTaskJudge
import wherevercode.agent.rustcore.RustTaskStateRules
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * TaskScheduler freeze tests (M2, plan §2.1). In-memory task store +
 * in-memory control store as the freeze port; Robolectric only because
 * AgentDiscovery needs a real Context at construction (the claim path
 * never calls discovery — only matchAgent does, and no test here does).
 * The anonymous `object : Context() {}` subclass does not compile
 * against the real Android SDK (Context has abstract members such as
 * getAssets()), so the application context comes from Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
class TaskSchedulerTest {

    private class FakeTaskStore : TaskStore, TaskControlCounterStore {
        val tasks = LinkedHashMap<String, TaskRecord>()
        @Volatile var beforeUpdate: ((String, Map<String, Any?>) -> Unit)? = null

        override fun createTask(record: TaskRecord): TaskRecord {
            tasks[record.taskId] = record
            return record
        }

        override fun listTasks(projectId: String?, sessionId: String?): List<TaskRecord> =
            tasks.values.toList()

        override fun getTask(taskId: String): TaskRecord? = tasks[taskId]

        override fun updateTask(
            taskId: String,
            changes: Map<String, Any?>,
            expectedVersion: Long,
            expectedGoalVersion: Long,
            expectedAuthEpoch: Long,
        ): TaskRecord? {
            beforeUpdate?.invoke(taskId, changes)
            val current = tasks[taskId] ?: return null
            if (current.version != expectedVersion) throw StaleTaskUpdate(taskId, expectedVersion, current.version)
            if (current.goalVersion != expectedGoalVersion) {
                throw ControlVersionStale(taskId, ControlVersionStale.GOAL_VERSION, expectedGoalVersion, current.goalVersion)
            }
            if (current.authEpoch != expectedAuthEpoch) {
                throw ControlVersionStale(taskId, ControlVersionStale.AUTH_EPOCH, expectedAuthEpoch, current.authEpoch)
            }
            var next = current
            for ((key, value) in changes) {
                next = when (key) {
                    "state" -> {
                        TaskStates.checkTransition(next.state, value as String)
                        next.copy(state = value as String)
                    }
                    "assigned_agent_id" -> next.copy(assignedAgentId = value as? String)
                    "member_id" -> next.copy(memberId = value as? String)
                    "attempt" -> next.copy(attempt = (value as? Number)?.toInt() ?: next.attempt)
                    "attempt_id" -> next.copy(attemptId = value as? String)
                    "lease_owner" -> next.copy(leaseOwner = value as? String)
                    "lease_expires_at" -> next.copy(leaseExpiresAt = (value as? Number)?.toLong())
                    else -> next
                }
            }
            next = next.copy(version = current.version + 1)
            tasks[taskId] = next
            return next
        }

        override fun updateControlCounters(taskId: String, goalVersion: Long, authEpoch: Long): TaskRecord? {
            val current = tasks[taskId] ?: return null
            val next = current.copy(goalVersion = goalVersion, authEpoch = authEpoch)
            tasks[taskId] = next
            return next
        }

        override fun expireLeases(nowEpochSeconds: Long): List<String> = emptyList()

        override fun deleteTask(taskId: String): Boolean = tasks.remove(taskId) != null
    }

    private lateinit var taskStore: FakeTaskStore
    private lateinit var controlStore: InMemoryControlStore
    private lateinit var scheduler: TaskScheduler

    @Before
    fun setUp() {
        taskStore = FakeTaskStore()
        controlStore = InMemoryControlStore()
        val discovery = AgentDiscovery(RuntimeEnvironment.getApplication())
        scheduler = TaskScheduler(taskStore, discovery, controlStore)
    }

    @After
    fun tearDown() {
        RustTaskStateRules.judgeOverride = null
    }

    /**
     * Stand-in for the Rust core contract (canonical names + claim
     * row), injected through the same seam production uses, so these
     * tests prove [TaskScheduler.claimTask] itself consumes the
     * `validateTaskTransition` verdict. [allowClaim] flips the core
     * verdict for `queued` to prove the gate is not the legacy set.
     */
    private class FakeCoreJudge(private val allowClaim: Boolean = true) : RustTaskJudge {
        override fun parse(name: String): TaskState? = when (name) {
            "queued" -> TaskState.QUEUED
            "claimed" -> TaskState.CLAIMED
            "reviewing" -> TaskState.REVIEWING
            "done" -> TaskState.DONE
            "cancelled" -> TaskState.CANCELLED
            else -> null
        }

        override fun isTerminal(state: TaskState): Boolean =
            state == TaskState.DONE || state == TaskState.CANCELLED

        override fun validate(kind: TaskKind, from: TaskState?, action: String): TaskState? =
            if (allowClaim && action == "claim_task" && from == TaskState.QUEUED) {
                TaskState.CLAIMED
            } else {
                null
            }
    }

    private fun queued(id: String) =
        taskStore.createTask(TaskRecord(taskId = id, title = id, state = "queued"))

    @Test
    fun `frozen dispatch blocks new claims`() {
        queued("t1")
        controlStore.setDispatchFrozen("t1", true)
        assertTrue("canClaim 只表示本机是否空闲", scheduler.canClaim())
        assertNull("冻结时 claimTask 返回 null", scheduler.claimTask("t1", "agent-1"))
        assertEquals("queued", taskStore.getTask("t1")?.state)
    }

    @Test
    fun `paused task does not block an unrelated member claim`() {
        queued("paused-task")
        queued("available-task")
        controlStore.setDispatchFrozen("paused-task", true)
        controlStore.setControlStatus("paused-task", wherevercode.agent.core.control.ControlStatus.PAUSED)

        assertTrue(scheduler.canClaimForMember("member-a"))
        assertNotNull(scheduler.claimTaskForMember("available-task", "member-a", "attempt-a"))
        assertNull(scheduler.claimTaskForMember("paused-task", "member-b", "attempt-b"))
    }

    @Test
    fun `pause racing claim prevents later start`() {
        queued("race-task")
        val updateReached = CountDownLatch(1)
        val allowUpdate = CountDownLatch(1)
        taskStore.beforeUpdate = { _, changes ->
            if (changes["state"] == "assigned") {
                updateReached.countDown()
                check(allowUpdate.await(5, TimeUnit.SECONDS))
            }
        }
        var claimed: TaskRecord? = null
        val claimThread = Thread {
            claimed = scheduler.claimTaskForMember("race-task", "member-a", "attempt-race")
        }
        claimThread.start()
        assertTrue("claim reaches its write", updateReached.await(5, TimeUnit.SECONDS))

        val pauseThread = Thread {
            controlStore.runTransaction {
                val task = taskStore.getTask("race-task")!!
                controlStore.setDispatchFrozen("race-task", true)
                controlStore.setControlStatus(
                    "race-task",
                    if (task.state == "assigned" || task.state == "working") {
                        wherevercode.agent.core.control.ControlStatus.PAUSING
                    } else {
                        wherevercode.agent.core.control.ControlStatus.PAUSED
                    },
                )
            }
        }
        pauseThread.start()
        allowUpdate.countDown()
        claimThread.join(5_000)
        pauseThread.join(5_000)
        taskStore.beforeUpdate = null

        assertFalse("claim thread completed", claimThread.isAlive)
        assertFalse("pause thread completed", pauseThread.isAlive)
        assertNotNull(claimed)
        assertEquals(wherevercode.agent.core.control.ControlStatus.PAUSING,
            controlStore.getControlStatus("race-task"))
        assertNull("paused task cannot transition into execution", scheduler.startTask("race-task"))
        assertEquals("assigned", taskStore.getTask("race-task")?.state)
    }

    @Test
    fun `MCP task can only be claimed through its assigned dispatcher path`() {
        taskStore.createTask(TaskRecord(
            taskId = "mcp-owned-task", title = "MCP", state = "queued", assignedAgentId = "grok-bot",
        ))

        assertNull(scheduler.claimTaskForMember("mcp-owned-task", "grok-bot", "wrong-path"))
        assertNull(scheduler.claimMcpTaskForMember("mcp-owned-task", "codex", "wrong-owner", 1_700_000_000))
        assertNotNull(scheduler.claimMcpTaskForMember("mcp-owned-task", "GROK-BOT", "right-owner", 1_700_000_000))
    }

    @Test
    fun `local claim rejects reserved MCP task namespace`() {
        val taskId = "mcp-unassigned-task"
        queued(taskId)

        assertNull(scheduler.claimTask(taskId, "local"))
        assertEquals("queued", taskStore.getTask(taskId)?.state)
    }

    @Test
    fun `paused control status blocks queued claims`() {
        queued("paused-task")
        controlStore.setControlStatus("paused-task", wherevercode.agent.core.control.ControlStatus.PAUSED)

        assertNull(scheduler.claimTask("paused-task", "agent-1"))
        assertEquals("queued", taskStore.getTask("paused-task")?.state)
    }

    @Test
    fun `unfreezing restores normal claiming`() {
        queued("t1")
        controlStore.setDispatchFrozen("t1", true)
        assertNull(scheduler.claimTask("t1", "agent-1"))
        controlStore.setDispatchFrozen("t1", false)
        assertTrue(scheduler.canClaim())
        val claimed = scheduler.claimTask("t1", "agent-1")
        assertNotNull(claimed)
        assertEquals("assigned", claimed?.state)
    }

    @Test
    fun `freezing does not affect already claimed work`() {
        queued("t1")
        val claimed = scheduler.claimTask("t1", "agent-1")
        assertNotNull(claimed)
        // Freeze lands after the claim: the claimed task keeps working.
        controlStore.setDispatchFrozen("t1", true)
        assertEquals("assigned", taskStore.getTask("t1")?.state)
        assertEquals(1, scheduler.activeWorkCount())
        // The local single-task limit, not another task's freeze, blocks this claim.
        queued("t2")
        assertNull(scheduler.claimTask("t2", "agent-1"))
    }

    @Test
    fun `claim bumps attempt and issues an attempt id with a 600s lease`() {
        queued("t1")
        val before = System.currentTimeMillis() / 1000
        val claimed = scheduler.claimTask("t1", "agent-1")
        assertNotNull(claimed)
        assertEquals("assigned", claimed?.state)
        assertEquals(1, claimed?.attempt)
        assertEquals(32, claimed?.attemptId?.length)
        assertEquals("agent-1", claimed?.leaseOwner)
        // 租约 600 秒（P0，编码任务时长），允许调用前后 1 秒误差。
        val lease = claimed?.leaseExpiresAt ?: 0L
        assertTrue("lease $lease should be ~600s after $before", lease - before in 599L..601L)
        // 第二次认领同一任务被拒（已不是可认领态）。
        assertNull(scheduler.claimTask("t1", "agent-1"))
    }

    // 拆成两条单测：认领器一次只认一个任务（canClaim 的单任务规则），
    // 同一条单测里连认两次，第二认会被单任务规则挡住、与认领态无关。
    @Test
    fun `claim admits requeued tasks`() {
        taskStore.createTask(TaskRecord(taskId = "t1", title = "t1", state = "requeued", attempt = 1))
        val claimed = scheduler.claimTask("t1", "agent-1")
        assertNotNull(claimed)
        assertEquals(2, claimed?.attempt)
        assertEquals("assigned", claimed?.state)
    }

    @Test
    fun `claim admits rework tasks`() {
        taskStore.createTask(TaskRecord(taskId = "t2", title = "t2", state = "rework", attempt = 2))
        val reclaimed = scheduler.claimTask("t2", "agent-1")
        assertNotNull(reclaimed)
        assertEquals(3, reclaimed?.attempt)
        assertEquals("assigned", reclaimed?.state)
    }

    @Test
    fun `requestRework moves review to rework and refuses other states`() {
        taskStore.createTask(TaskRecord(taskId = "t1", title = "t1", state = "review"))
        val reworked = scheduler.requestRework("t1", "审查打回：缺少测试")
        assertNotNull(reworked)
        assertEquals("rework", reworked?.state)
        // review → working 直边已删：打回只能走 rework。
        assertNull(scheduler.requestRework("t1", "再打回一次"))
        taskStore.createTask(TaskRecord(taskId = "t2", title = "t2", state = "queued"))
        assertNull(scheduler.requestRework("t2", "未审核不能打回"))
    }

    @Test
    fun `non-RUNNING control states are not claimable`() {
        queued("t1")
        controlStore.setControlStatus("t1", wherevercode.agent.core.control.ControlStatus.PAUSED)
        assertNull(scheduler.claimTask("t1", "agent-1"))
        controlStore.setControlStatus("t1", wherevercode.agent.core.control.ControlStatus.RUNNING)
        assertNotNull(scheduler.claimTask("t1", "agent-1"))
    }

    @Test
    fun `review does not count as work in hand`() {
        taskStore.createTask(TaskRecord(taskId = "t1", title = "t1", state = "review"))
        assertEquals(0, scheduler.activeWorkCount())
        assertTrue(scheduler.canClaim())
        queued("t2")
        assertNotNull(scheduler.claimTask("t2", "agent-1"))
    }

    // Production-entry wiring: claimTask / claimTaskForMember gate on
    // the Rust validateTaskTransition verdict (canClaimVerdict), not
    // only on the legacy TaskStates.isClaimable set.
    @Test
    fun `claim admits queued when the core verdict allows claim_task`() {
        RustTaskStateRules.judgeOverride = FakeCoreJudge()
        queued("t1")
        val claimed = scheduler.claimTask("t1", "agent-1")
        assertNotNull(claimed)
        assertEquals("assigned", claimed?.state)
    }

    @Test
    fun `claim rejects claimed and illegal states per the core verdict`() {
        RustTaskStateRules.judgeOverride = FakeCoreJudge()
        taskStore.createTask(TaskRecord(taskId = "t1", title = "t1", state = "claimed"))
        assertNull(scheduler.claimTask("t1", "agent-1"))
        assertEquals("claimed", taskStore.getTask("t1")?.state)
        taskStore.createTask(TaskRecord(taskId = "t2", title = "t2", state = "reviewing"))
        assertNull(scheduler.claimTaskForMember("t2", "member-a", "attempt-t2"))
        assertEquals("reviewing", taskStore.getTask("t2")?.state)
        taskStore.createTask(TaskRecord(taskId = "t3", title = "t3", state = "bogus"))
        assertNull(scheduler.claimTask("t3", "agent-1"))
        assertEquals("bogus", taskStore.getTask("t3")?.state)
    }

    @Test
    fun `core verdict vetoes a queued claim the legacy set would allow`() {
        // Legacy isClaimable("queued") is true; only the core verdict
        // can produce this rejection, proving the production gate
        // actually consumes validateTaskTransition.
        RustTaskStateRules.judgeOverride = FakeCoreJudge(allowClaim = false)
        queued("t1")
        assertTrue(TaskStates.isClaimable("queued"))
        assertNull(scheduler.claimTask("t1", "agent-1"))
        assertEquals("queued", taskStore.getTask("t1")?.state)
    }

    @Test
    fun `legacy rework state falls back when the core has no verdict`() {
        RustTaskStateRules.judgeOverride = FakeCoreJudge()
        taskStore.createTask(TaskRecord(taskId = "t1", title = "t1", state = "rework", attempt = 2))
        val claimed = scheduler.claimTask("t1", "agent-1")
        assertNotNull(claimed)
        assertEquals("assigned", claimed?.state)
    }
}
