package wherevercode.agent.core.platform.localcore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 平台集成阶段1·本地平台核心契约测试（纯 JVM，内存存储）。
 * iOS 同规格实现以本套用例为准；SQLite 实现另有 Robolectric 套件
 * 跑同一闭环 + 持久化。审批门/领单门语义对齐 server/platform.py。
 */
class LocalPlatformCoreTest {

    private var now = 1_000.0
    private var seq = 0

    private fun newCore(store: LocalCoreStore = InMemoryLocalCoreStore()): LocalPlatformCore {
        val core = LocalPlatformCore(store, { now += 1.0; now }, { "id${++seq}" })
        core.registerSeat("owner", "机主", scopes = "owner,coordinator")
        core.registerSeat("coord", "协调", scopes = "agent,coordinator")
        core.registerSeat("worker", "执行", toolProfile = "worker_code")
        core.registerSeat("reviewer", "审查", toolProfile = "worker_review")
        core.registerSeat("ordinary", "普通席")
        return core
    }

    private fun expectCode(code: String, block: () -> Unit) {
        try {
            block()
            fail("应抛 LocalCoreException code=$code")
        } catch (e: LocalCoreException) {
            assertEquals(code, e.code)
        }
    }

    @Test
    fun `full loop channel post dispatch claim submit approve`() {
        val core = newCore()
        val channel = core.createChannel("owner", "V5 App")
        core.addMember("owner", channel.id, "worker")
        core.addMember("owner", channel.id, "reviewer")
        val msg = core.postMessage("worker", channel.id, "开工")
        assertEquals("worker", msg.authorId)
        assertEquals(1, core.messages(channel.id).size)

        val work = core.dispatchTask(
            "coord", "修 bug", "目标",
            assigneeId = "worker", assignedReviewerId = "reviewer",
            channelId = channel.id,
        )
        assertEquals("coord", work.dispatchedById)
        expectCode("claim_not_authorized") { core.claimTask("ordinary", work.taskId) }

        val claimed = core.claimTask("worker", work.taskId)
        assertEquals(LocalCoreSpec.CLAIMED, claimed.state)
        assertFalse(claimed.poolClaimed)
        // 幂等重领
        assertEquals(LocalCoreSpec.CLAIMED, core.claimTask("worker", work.taskId).state)
        expectCode("task_state_claimed") { core.claimTask("ordinary", work.taskId) }

        val submitted = core.submitTask("worker", work.taskId, "已修，见分支")
        assertEquals(LocalCoreSpec.REVIEWING, submitted.state)
        val review = core.tasks().single { it.kind == LocalCoreSpec.KIND_REVIEW }
        assertEquals("reviewer", review.assigneeId)
        assertEquals("reviewer", review.assignedReviewerId)
        assertFalse(review.poolClaimed)

        // 普通席不能自领公开审查单，拒绝落审计
        expectCode("review_claim_not_authorized") { core.claimTask("ordinary", review.taskId) }
        assertTrue(core.auditTrail().any { it.kind == "claim_refused_review_not_authorized" })

        core.claimTask("reviewer", review.taskId)
        val verdict = core.approveTask("reviewer", review.taskId, feedback = "通过")
        assertEquals(LocalCoreSpec.DONE, verdict.state)
        assertEquals(LocalCoreSpec.APPROVED, core.task(work.taskId)?.state)
        assertEquals("reviewer", core.task(work.taskId)?.reviewerId)
        assertTrue(core.auditTrail().any { it.kind == "verdict" })
        assertTrue(core.auditTrail().any { it.kind == "channel_created" })
        assertTrue(core.auditTrail().any { it.kind == "task_dispatched" })
    }

    @Test
    fun `public pool work self claim ok and submit done without reviewer`() {
        val core = newCore()
        val work = core.dispatchTask("ordinary", "公开活", "目标")
        assertEquals(null, work.assigneeId)
        val claimed = core.claimTask("worker", work.taskId)
        assertTrue(claimed.poolClaimed)
        assertEquals(LocalCoreSpec.DONE, core.submitTask("worker", work.taskId, "做完").state)
    }

    @Test
    fun `non coordinator cannot formally dispatch`() {
        val core = newCore()
        expectCode("dispatch_not_authorized") {
            core.dispatchTask("ordinary", "派活", "目标", assigneeId = "worker")
        }
        expectCode("dispatch_not_authorized") {
            core.dispatchReview("ordinary", "whatever", "reviewer")
        }
    }

    @Test
    fun `coordinator formally dispatched reviewer may approve`() {
        val core = newCore()
        val work = core.dispatchTask(
            "coord", "活", "目标",
            assigneeId = "worker", assignedReviewerId = "reviewer",
        )
        core.claimTask("worker", work.taskId)
        core.submitTask("worker", work.taskId, "交")
        // coordinator 改派审查给 ordinary（正式派单，pool_claimed=0）
        val review = core.dispatchReview("coord", work.taskId, "ordinary")
        assertEquals("ordinary", review.assignedReviewerId)
        assertFalse(review.poolClaimed)
        core.claimTask("ordinary", review.taskId)
        core.approveTask("ordinary", review.taskId)
        assertEquals(LocalCoreSpec.APPROVED, core.task(work.taskId)?.state)
    }

    @Test
    fun `pool claimed review without assignment cannot approve`() {
        // 存量/导入形态：审查单被普通席公开池领走（pool_claimed=1、
        // 无 assigned_reviewer）——领取不产生审查授权，approve 必须拒。
        val store = InMemoryLocalCoreStore()
        val core = newCore(store)
        val work = core.dispatchTask("coord", "活", "目标", assigneeId = "worker")
        core.claimTask("worker", work.taskId)
        val workRow = store.task(work.taskId)!!
        workRow.state = LocalCoreSpec.REVIEWING
        store.putTask(workRow)
        store.putTask(
            CoreTaskRecord(
                taskId = "legacy-review", kind = LocalCoreSpec.KIND_REVIEW,
                parentId = work.taskId, title = "审查", goal = "目标",
                state = LocalCoreSpec.CLAIMED, claimedById = "ordinary",
                poolClaimed = true, createdBy = "coord",
                createdAt = now, updatedAt = now,
            ),
        )
        expectCode("review_not_authorized") { core.approveTask("ordinary", "legacy-review") }
        assertEquals(LocalCoreSpec.REVIEWING, core.task(work.taskId)?.state)
        assertTrue(core.auditTrail().any { it.kind == "verdict_refused_not_authorized" })
    }

    @Test
    fun `coordinator self assigns unassigned review ordinary cannot`() {
        val store = InMemoryLocalCoreStore()
        val core = newCore(store)
        val work = core.dispatchTask("coord", "活", "目标", assigneeId = "worker")
        core.claimTask("worker", work.taskId)
        val workRow = store.task(work.taskId)!!
        workRow.state = LocalCoreSpec.REVIEWING
        store.putTask(workRow)
        store.putTask(
            CoreTaskRecord(
                taskId = "open-review", kind = LocalCoreSpec.KIND_REVIEW,
                parentId = work.taskId, title = "审查", goal = "目标",
                createdBy = "coord", createdAt = now, updatedAt = now,
            ),
        )
        expectCode("review_claim_not_authorized") { core.claimTask("ordinary", "open-review") }
        val claimed = core.claimTask("coord", "open-review")
        assertEquals("coord", claimed.assignedReviewerId)
        assertFalse(claimed.poolClaimed)
        core.approveTask("coord", "open-review")
        assertEquals(LocalCoreSpec.APPROVED, core.task(work.taskId)?.state)
    }

    @Test
    fun `executor cannot review own work`() {
        val core = newCore()
        val work = core.dispatchTask(
            "coord", "活", "目标",
            assigneeId = "worker", assignedReviewerId = "worker",
        )
        core.claimTask("worker", work.taskId)
        core.submitTask("worker", work.taskId, "交")
        val review = core.tasks().single { it.kind == LocalCoreSpec.KIND_REVIEW }
        expectCode("self_review_forbidden") { core.claimTask("worker", review.taskId) }
    }

    @Test
    fun `changes requested returns work to executor then approve`() {
        val core = newCore()
        val work = core.dispatchTask(
            "coord", "活", "目标",
            assigneeId = "worker", assignedReviewerId = "reviewer",
        )
        core.claimTask("worker", work.taskId)
        core.submitTask("worker", work.taskId, "第一版")
        val review1 = core.tasks().single { it.kind == LocalCoreSpec.KIND_REVIEW }
        core.claimTask("reviewer", review1.taskId)
        core.approveTask("reviewer", review1.taskId, LocalCoreSpec.VERDICT_CHANGES, "改 X")
        val bounced = core.task(work.taskId)!!
        assertEquals(LocalCoreSpec.QUEUED, bounced.state)
        assertEquals("worker", bounced.assigneeId)

        core.claimTask("worker", work.taskId)
        core.submitTask("worker", work.taskId, "第二版")
        val review2 = core.tasks().filter {
            it.kind == LocalCoreSpec.KIND_REVIEW && it.state == LocalCoreSpec.QUEUED
        }.single()
        core.claimTask("reviewer", review2.taskId)
        core.approveTask("reviewer", review2.taskId)
        assertEquals(LocalCoreSpec.APPROVED, core.task(work.taskId)?.state)
    }

    @Test
    fun `tool profile retained and validated`() {
        val core = newCore()
        assertEquals("worker_review", core.seat("reviewer")?.toolProfile)
        assertEquals("", core.seat("ordinary")?.toolProfile)
        expectCode("invalid_tool_profile") {
            core.registerSeat("bad", "坏档", toolProfile = "worker_everything")
        }
        expectCode("invalid_scopes") {
            core.registerSeat("bad2", "坏 scope", scopes = "superuser")
        }
        assertNotNull(core.seat("owner"))
        assertTrue(core.seat("owner")!!.hasScope("coordinator"))
    }

    @Test
    fun `non member cannot post`() {
        val core = newCore()
        val channel = core.createChannel("owner", "频道")
        expectCode("channel_member_required") { core.postMessage("ordinary", channel.id, "hi") }
        core.addMember("owner", channel.id, "ordinary")
        assertEquals("hi", core.postMessage("ordinary", channel.id, "hi").text)
    }
}
