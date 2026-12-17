package wherevercode.agent.core.platform.localcore

import android.database.sqlite.SQLiteDatabase
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * 平台集成阶段1·SQLite 本地核心（Robolectric，真 SQLite）：
 * 同一闭环落盘、关库重开数据还在、五表 schema 齐、拒绝审计不随
 * 事务回滚消失、tool_profile/assigned_reviewer/pool_claimed 列保留。
 */
@RunWith(RobolectricTestRunner::class)
class SqliteLocalCoreStoreTest {

    private var now = 2_000.0
    private var seq = 0

    private fun newCore(store: LocalCoreStore): LocalPlatformCore {
        val core = LocalPlatformCore(store, { now += 1.0; now }, { "id${++seq}" })
        core.registerSeat("coord", "协调", scopes = "agent,coordinator")
        core.registerSeat("worker", "执行", toolProfile = "worker_code")
        core.registerSeat("reviewer", "审查", toolProfile = "worker_review")
        core.registerSeat("ordinary", "普通席")
        return core
    }

    @Test
    fun `sqlite loop persists across reopen and schema complete`() {
        val context = RuntimeEnvironment.getApplication()
        val file = File(context.filesDir, "localcore-test-${System.nanoTime()}.db")
        try {
            val store = SqliteLocalCoreStore.forFile(file)
            val core = newCore(store)
            val channel = core.createChannel("coord", "V5 App")
            core.addMember("coord", channel.id, "worker")
            core.postMessage("worker", channel.id, "开工")
            val work = core.dispatchTask(
                "coord", "活", "目标",
                assigneeId = "worker", assignedReviewerId = "reviewer",
                channelId = channel.id,
            )
            core.claimTask("worker", work.taskId)
            core.submitTask("worker", work.taskId, "交")
            val review = core.tasks().single { it.kind == LocalCoreSpec.KIND_REVIEW }

            // 普通席自领审查单被拒，且拒绝审计落盘（不随回滚消失）
            try {
                core.claimTask("ordinary", review.taskId)
                fail("普通席自领审查单应被拒")
            } catch (e: LocalCoreException) {
                assertEquals("review_claim_not_authorized", e.code)
            }
            assertTrue(core.auditTrail().any { it.kind == "claim_refused_review_not_authorized" })

            core.claimTask("reviewer", review.taskId)
            core.approveTask("reviewer", review.taskId, feedback = "通过")
            assertEquals(LocalCoreSpec.APPROVED, core.task(work.taskId)?.state)
            store.close()

            // schema 五表+成员表齐，审批门列在
            val raw = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            val tables = raw.rawQuery(
                "SELECT name FROM sqlite_master WHERE type='table'", null,
            ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            for (expected in listOf("seats", "channels", "channel_members", "messages", "tasks", "audit")) {
                assertTrue("缺表 $expected：$tables", expected in tables)
            }
            val taskCols = raw.rawQuery("PRAGMA table_info(tasks)", null).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(1)) }
            }
            assertTrue("assigned_reviewer_id" in taskCols)
            assertTrue("pool_claimed" in taskCols)
            val seatCols = raw.rawQuery("PRAGMA table_info(seats)", null).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(1)) }
            }
            assertTrue("tool_profile" in seatCols)
            raw.close()

            // 重开：数据还在
            val reopened = SqliteLocalCoreStore.forFile(file)
            val core2 = LocalPlatformCore(reopened, { now }, { "x${++seq}" })
            assertEquals(LocalCoreSpec.APPROVED, core2.task(work.taskId)?.state)
            assertEquals("worker_review", core2.seat("reviewer")?.toolProfile)
            assertEquals(1, core2.messages(channel.id).size)
            assertFalse(core2.auditTrail().isEmpty())
            reopened.close()
        } finally {
            file.delete()
            File(file.absolutePath + "-wal").delete()
            File(file.absolutePath + "-shm").delete()
        }
    }
}
