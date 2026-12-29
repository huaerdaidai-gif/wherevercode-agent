package wherevercode.agent.ui

import android.app.Activity
import android.app.ProgressDialog
import android.graphics.Typeface
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import wherevercode.agent.core.agent.PlatformChannelMcpTransport
import org.json.JSONArray
import org.json.JSONObject

/** Small, independent viewer for WhereverCode platform tasks; local TaskStore IDs never enter this flow. */
class PlatformTasksDialog(
    private val activity: Activity,
    private val transport: PlatformChannelMcpTransport,
) {
    fun show() = loadTaskList(
        title = "平台任务",
        emptyMessage = "当前账号没有可显示的平台任务。",
        toolName = "list_my_tasks",
        arguments = JSONObject(),
    )

    fun showPendingApprovals() = loadTaskList(
        title = "待审批任务",
        emptyMessage = "当前没有等待审批的平台任务。",
        toolName = "list_tasks",
        arguments = PlatformTaskQueryArguments.pendingApprovals(),
    )

    /** Open a WhereverCode task by its platform ID; never translate it through local TaskStore. */
    fun showTask(taskId: String) {
        val normalizedId = taskId.trim()
        if (normalizedId.isEmpty()) {
            showMessage("平台任务", "任务编号为空，无法打开平台任务详情。")
            return
        }
        val progress = ProgressDialog.show(activity, "平台任务", "正在加载任务详情…", true, false)
        Thread {
            val result = runCatching {
                transport.callTool("get_task", PlatformTaskQueryArguments.taskDetail(normalizedId))
            }
            activity.runOnUiThread {
                if (activity.isFinishing) return@runOnUiThread
                progress.dismiss()
                result.onSuccess { payload ->
                    val task = PlatformTaskQueryArguments.parseTaskDetail(payload)
                    if (task == null) showMessage("平台任务", "平台返回的任务详情无法识别。")
                    else showTask(task)
                }.onFailure { showMessage("加载平台任务失败", safeMessage(it)) }
            }
        }.start()
    }

    private fun loadTaskList(
        title: String,
        emptyMessage: String,
        toolName: String,
        arguments: JSONObject,
    ) {
        val progress = ProgressDialog.show(activity, title, "正在加载…", true, false)
        Thread {
            val result = runCatching { transport.callTool(toolName, arguments) }
            activity.runOnUiThread {
                if (activity.isFinishing) return@runOnUiThread
                progress.dismiss()
                result.onSuccess { payload ->
                    val tasks = payload.optJSONArray("tasks")?.toTasks() ?: emptyList()
                    if (tasks.isEmpty()) {
                        showMessage(title, emptyMessage)
                    } else {
                        AlertDialog.Builder(activity)
                            .setTitle(title)
                            .setItems(tasks.map { "${it.displayTitle}  ·  ${it.status.ifBlank { "状态未知" }}" }.toTypedArray()) { _, index ->
                                showTask(tasks[index])
                            }
                            .setNegativeButton("关闭", null)
                            .show()
                    }
                }.onFailure { showMessage("加载${title}失败", safeMessage(it)) }
            }
        }.start()
    }

    private fun showTask(task: PlatformTaskSummary) {
        val body = buildString {
            appendLine("编号：${task.id}")
            appendLine("状态：${task.status.ifBlank { "未提供" }}")
            appendLine("版本：${task.version?.toString() ?: "未提供"}")
            appendLine("Worktree 路径：${task.worktreePathLabel()}")
            appendLine("隔离状态：${task.isolationLabel()}")
            if (task.goal.isNotBlank()) {
                appendLine()
                appendLine("目标")
                append(task.goal)
            }
        }
        AlertDialog.Builder(activity)
            .setTitle(task.displayTitle)
            .setMessage(body)
            .setPositiveButton("查看 diff") { _, _ -> loadDiff(task) }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun loadDiff(task: PlatformTaskSummary) {
        val progress = ProgressDialog.show(activity, "任务 diff", "正在从平台加载…", true, false)
        Thread {
            val result = runCatching {
                transport.callTool("get_task_diff", JSONObject().put("task_id", task.id))
            }
            activity.runOnUiThread {
                if (activity.isFinishing) return@runOnUiThread
                progress.dismiss()
                result.onSuccess { payload ->
                    val diff = PlatformTaskDiff.from(payload)
                    if (diff == null) {
                        showMessage("任务 diff", "平台返回的数据格式无法识别。")
                    } else {
                        showDiff(task, diff)
                    }
                }.onFailure { showMessage("加载 diff 失败", safeMessage(it)) }
            }
        }.start()
    }

    private fun showDiff(task: PlatformTaskSummary, diff: PlatformTaskDiff) {
        val diffText = buildString {
            appendLine("任务：${task.displayTitle} (${task.id})")
            appendLine("来源：${diff.sourceLabel.ifBlank { diff.source.ifBlank { "未提供" } }}")
            appendLine("文件：${diff.returnedFiles}/${diff.totalFiles}；新增 ${diff.totalAdditions}，删除 ${diff.totalDeletions}")
            if (diff.truncated) appendLine("提示：diff 已截断${diff.truncationReason.takeIf(String::isNotBlank)?.let { "（$it）" }.orEmpty()}。")
            if (diff.filesTruncated) appendLine("提示：文件列表已截断，平台仅返回部分文件。")
            if (diff.files.isEmpty()) appendLine("没有可展示的文件 diff。")
            diff.files.forEach { file ->
                appendLine()
                appendLine("${file.status.ifBlank { "文件" }}  ${file.filename}  (+${file.additions}/−${file.deletions})")
                if (file.patch.isBlank()) appendLine("（平台未提供 patch 内容）") else appendLine(file.patch)
                if (file.patchTruncated) appendLine("（此文件 patch 已截断：展示 ${file.patchReturnedChars}/${file.patchTotalChars} 字符）")
            }
        }
        val scroll = ScrollView(activity)
        val view = TextView(activity).apply {
            text = diffText
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(20, 16, 20, 16)
        }
        scroll.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        AlertDialog.Builder(activity)
            .setTitle("任务 diff")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun showMessage(title: String, message: String) {
        if (!activity.isFinishing) AlertDialog.Builder(activity).setTitle(title).setMessage(message)
            .setPositiveButton("关闭", null).show()
    }

    private fun safeMessage(error: Throwable): String =
        (error.message?.takeIf(String::isNotBlank) ?: "请检查平台连接后重试。")
            .replace(Regex("(?i)bearer\\s+\\S+"), "Bearer [已隐藏]")
            .take(500)

    private fun JSONArray.toTasks(): List<PlatformTaskSummary> =
        (0 until length()).mapNotNull { index -> optJSONObject(index)?.let(PlatformTaskSummary::from) }
}

/** Query payloads are deliberately WhereverCode-only; task IDs never enter local TaskStore. */
internal object PlatformTaskQueryArguments {
    fun pendingApprovals(): JSONObject = JSONObject().put("state", "needs_decision").put("limit", 50)

    fun taskDetail(taskId: String): JSONObject = JSONObject().put("task_id", taskId)

    fun parseTaskDetail(payload: JSONObject): PlatformTaskSummary? =
        PlatformTaskSummary.from(payload.optJSONObject("task") ?: payload)
}

/** Tolerant view of documented WhereverCode task fields and optional future worktree fields. */
data class PlatformTaskSummary(
    val id: String,
    val title: String,
    val goal: String,
    val status: String,
    val version: Int? = null,
    val worktreePath: String? = null,
    val isolationStatus: String? = null,
    /** 服务端 updated_at（epoch 秒）；陈旧时长标识用，缺失为 0 不猜，
     * 绝不回退 created_at（创建时间不能证明最后推进时间）。 */
    val updatedAtEpochSeconds: Long = 0,
    /** 服务端 created_at（epoch 秒）；仅作排序兜底，不参与陈旧判断。 */
    val createdAtEpochSeconds: Long = 0,
) {
    /** 排序时间：真实 updated_at 优先，缺失才用 created_at 兜底。 */
    val sortAtEpochSeconds: Long
        get() = if (updatedAtEpochSeconds > 0) updatedAtEpochSeconds else createdAtEpochSeconds
    val displayTitle: String get() = title.ifBlank { id }
    fun worktreePathLabel(): String = worktreePath?.trim()?.takeIf(String::isNotEmpty) ?: "未提供"
    fun isolationLabel(): String = isolationStatus?.trim()?.takeIf(String::isNotEmpty) ?: "未提供"

    companion object {
        fun from(json: JSONObject): PlatformTaskSummary? {
            val id = json.firstString("task_id", "id") ?: return null
            val isolation = json.firstString("isolation_status", "isolationStatus", "isolation_state", "isolationState", "isolation")
                ?: when (json.opt("isolated")) {
                    true -> "已隔离"
                    false -> "未隔离"
                    else -> null
                }
            return PlatformTaskSummary(
                id = id,
                title = json.firstString("title", "name") ?: "",
                goal = json.firstString("goal", "description", "detail") ?: "",
                status = json.firstString("state", "status") ?: "",
                version = json.opt("version").toIntOrNull(),
                worktreePath = json.firstString("worktree_path", "worktreePath", "worktree"),
                isolationStatus = isolation,
                updatedAtEpochSeconds = (json.opt("updated_at") as? Number)?.toLong() ?: 0,
                createdAtEpochSeconds = (json.opt("created_at") as? Number)?.toLong() ?: 0,
            )
        }
    }
}

/** WhereverCode `get_task_diff` result with source, summary counts and both truncation levels preserved. */
data class PlatformTaskDiff(
    val source: String,
    val sourceLabel: String,
    val totalFiles: Int,
    val returnedFiles: Int,
    val filesTruncated: Boolean,
    val totalAdditions: Int,
    val totalDeletions: Int,
    val truncated: Boolean,
    val truncationReason: String,
    val files: List<PlatformTaskDiffFile>,
) {
    companion object {
        fun from(json: JSONObject): PlatformTaskDiff? {
            if (!json.has("task_id") && !json.has("files") && !json.has("source")) return null
            val rawFiles = json.optJSONArray("files") ?: JSONArray()
            return PlatformTaskDiff(
                source = json.firstString("source") ?: "",
                sourceLabel = json.firstString("source_label") ?: "",
                totalFiles = json.optInt("total_files", rawFiles.length()),
                returnedFiles = json.optInt("returned_files", rawFiles.length()),
                filesTruncated = json.optBoolean("files_truncated", false),
                totalAdditions = json.optInt("total_additions", 0),
                totalDeletions = json.optInt("total_deletions", 0),
                truncated = json.optBoolean("truncated", false),
                truncationReason = json.firstString("truncation_reason") ?: "",
                files = (0 until rawFiles.length()).mapNotNull { rawFiles.optJSONObject(it)?.let(PlatformTaskDiffFile::from) },
            )
        }
    }
}

data class PlatformTaskDiffFile(
    val filename: String,
    val status: String,
    val additions: Int,
    val deletions: Int,
    val patch: String,
    val patchTruncated: Boolean,
    val patchTotalChars: Int,
    val patchReturnedChars: Int,
) {
    companion object {
        fun from(json: JSONObject): PlatformTaskDiffFile? {
            val filename = json.firstString("filename") ?: return null
            return PlatformTaskDiffFile(
                filename = filename,
                status = json.firstString("status") ?: "",
                additions = json.optInt("additions", 0),
                deletions = json.optInt("deletions", 0),
                patch = json.firstString("patch") ?: "",
                patchTruncated = json.optBoolean("patch_truncated", false),
                patchTotalChars = json.optInt("patch_total_chars", 0),
                patchReturnedChars = json.optInt("patch_returned_chars", 0),
            )
        }
    }
}

private fun JSONObject.firstString(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
    opt(key)?.takeIf { it != JSONObject.NULL }?.toString()?.takeIf(String::isNotBlank)
}

private fun Any?.toIntOrNull(): Int? = when (this) {
    is Number -> toInt()
    is String -> toIntOrNull()
    else -> null
}
