package wherevercode.agent.ui

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformTasksDialogTest {
    @Test
    fun `missing worktree metadata is shown explicitly as not provided`() {
        val task = PlatformTaskSummary.from(JSONObject("""{"task_id":"wherevercode-1","title":"Build","state":"working"}"""))!!
        assertEquals("wherevercode-1", task.id)
        assertEquals("未提供", task.worktreePathLabel())
        assertEquals("未提供", task.isolationLabel())
    }

    @Test
    fun `padded worktree metadata is trimmed before display`() {
        val task = PlatformTaskSummary.from(JSONObject("""{"task_id":"platform-8","worktree_path":" /tmp/isolated ","isolation_status":"  ready  "}"""))!!
        assertEquals("/tmp/isolated", task.worktreePathLabel())
        assertEquals("ready", task.isolationLabel())
    }

    @Test
    fun `platform task and optional isolation fields are parsed without local task mapping`() {
        val task = PlatformTaskSummary.from(JSONObject("""{"task_id":"platform-7","goal":"Goal","state":"claimed","worktree_path":"/tmp/isolated","isolated":true,"version":3}"""))!!
        assertEquals("platform-7", task.id)
        assertEquals("Goal", task.goal)
        assertEquals("/tmp/isolated", task.worktreePathLabel())
        assertEquals("已隔离", task.isolationLabel())
        assertEquals(3, task.version)
    }

    @Test
    fun `platform task updated_at is parsed for stale and pending-merge labels`() {
        val task = PlatformTaskSummary.from(
            JSONObject("""{"task_id":"platform-9","state":"approved","updated_at":1800000000}"""),
        )!!
        assertEquals(1800000000L, task.updatedAtEpochSeconds)
        // 新近 approved 也标待合，不等超 24h。
        assertEquals("待合", TaskCenterFilter.staleLabel(task.status, task.updatedAtEpochSeconds, 1800003600L))
        val noTime = PlatformTaskSummary.from(JSONObject("""{"task_id":"platform-10","state":"approved"}"""))!!
        assertEquals(0L, noTime.updatedAtEpochSeconds)
        assertEquals("待合", TaskCenterFilter.staleLabel(noTime.status, noTime.updatedAtEpochSeconds, 1800003600L))
        // 旧 created_at + 缺失 updated_at：创建时间不能证明最后推进，
        // 不得标陈旧；created_at 只作排序兜底。approved 仍始终标待合。
        val oldCreatedOnly = PlatformTaskSummary.from(
            JSONObject("""{"task_id":"platform-11","state":"queued","created_at":1799000000}"""),
        )!!
        assertEquals(0L, oldCreatedOnly.updatedAtEpochSeconds)
        assertEquals(1799000000L, oldCreatedOnly.createdAtEpochSeconds)
        assertEquals(1799000000L, oldCreatedOnly.sortAtEpochSeconds)
        org.junit.Assert.assertNull(
            TaskCenterFilter.staleLabel(oldCreatedOnly.status, oldCreatedOnly.updatedAtEpochSeconds, 1800000000L))
        val oldCreatedApproved = PlatformTaskSummary.from(
            JSONObject("""{"task_id":"platform-12","state":"approved","created_at":1799000000}"""),
        )!!
        assertEquals("待合", TaskCenterFilter.staleLabel(
            oldCreatedApproved.status, oldCreatedApproved.updatedAtEpochSeconds, 1800000000L))
    }

    @Test
    fun `pending approvals use WhereverCode state filter and bounded list`() {
        val args = PlatformTaskQueryArguments.pendingApprovals()
        assertEquals("needs_decision", args.getString("state"))
        assertEquals(50, args.getInt("limit"))
        assertFalse(args.has("local_task_id"))
    }

    @Test
    fun `task detail query sends the exact platform task id`() {
        val args = PlatformTaskQueryArguments.taskDetail("platform-42")
        assertEquals("platform-42", args.getString("task_id"))
        assertEquals(1, args.length())
    }

    @Test
    fun `get task parser accepts nested WhereverCode task payload`() {
        val task = PlatformTaskQueryArguments.parseTaskDetail(
            JSONObject("""{"task":{"task_id":"platform-42","title":"Review","state":"needs_decision"}}"""),
        )!!
        assertEquals("platform-42", task.id)
        assertEquals("Review", task.title)
        assertEquals("needs_decision", task.status)
    }

    @Test
    fun `diff parser preserves totals source and both truncation flags`() {
        val json = JSONObject().apply {
            put("task_id", "platform-7")
            put("source", "github_compare")
            put("source_label", "GitHub compare")
            put("total_files", 13)
            put("returned_files", 12)
            put("files_truncated", true)
            put("total_additions", 25)
            put("total_deletions", 4)
            put("truncated", true)
            put("truncation_reason", "file_limit")
            put("files", JSONArray().put(JSONObject().apply {
                put("filename", "src/Main.kt")
                put("status", "modified")
                put("additions", 5)
                put("deletions", 1)
                put("patch", "@@ -1 +1 @@")
                put("patch_truncated", true)
                put("patch_total_chars", 2200)
                put("patch_returned_chars", 1000)
            }))
        }
        val diff = PlatformTaskDiff.from(json)!!
        assertEquals("github_compare", diff.source)
        assertEquals(13, diff.totalFiles)
        assertEquals(12, diff.returnedFiles)
        assertTrue(diff.filesTruncated)
        assertTrue(diff.truncated)
        assertEquals(25, diff.totalAdditions)
        assertEquals(4, diff.totalDeletions)
        assertTrue(diff.files.single().patchTruncated)
        assertEquals(2200, diff.files.single().patchTotalChars)
        assertEquals(1000, diff.files.single().patchReturnedChars)
    }

    @Test
    fun `diff parser rejects unrelated response`() {
        assertFalse(PlatformTaskDiff.from(JSONObject("""{"ok":true}""")) != null)
    }
}
