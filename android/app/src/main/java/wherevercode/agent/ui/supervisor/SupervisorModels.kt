package wherevercode.agent.ui.supervisor

import org.json.JSONArray
import org.json.JSONObject

/**
 * 席位监督卡数据模型。字段口径与 iOS SwiftUI 版本一致；解析对旧服务端缺字段容错，
 * 未知状态保持 null，不伪造在线、不伪造任务进度。
 */
object SupervisorSpec {
    const val STALLED_AFTER_SECONDS = 900.0
    const val LEASE_EXPIRING_BEFORE_SECONDS = 600.0
}

data class SupervisorCurrentTask(
    val id: String,
    val title: String,
    val status: String,
    val claimedAt: Double?,
    val leaseExpiresAt: Double?,
    val lastProgressAt: Double?,
)

data class SupervisorSeat(
    val id: String,
    val name: String,
    val presenceState: String?,
    val lastActionAt: Double?,
    val currentTask: SupervisorCurrentTask?,
    val queuedCount: Int,
) {
    fun isStalled(now: Double): Boolean {
        val progressAt = currentTask?.lastProgressAt ?: return false
        return now - progressAt > SupervisorSpec.STALLED_AFTER_SECONDS
    }

    fun isLeaseExpiring(now: Double): Boolean {
        val leaseExpiresAt = currentTask?.leaseExpiresAt ?: return false
        val remaining = leaseExpiresAt - now
        return remaining > 0 && remaining <= SupervisorSpec.LEASE_EXPIRING_BEFORE_SECONDS
    }
}

object SupervisorTime {
    fun minutesAgo(seconds: Double?, now: Double): String {
        if (seconds == null || seconds <= 0.0) return "—"
        val elapsed = maxOf(0.0, now - seconds)
        val minutes = (elapsed / 60.0).toInt()
        return if (minutes < 1) "刚刚" else "$minutes 分钟前"
    }
}

object SupervisorSeatJson {
    fun parseSeats(root: JSONObject): List<SupervisorSeat> {
        val raw: JSONArray = root.optJSONArray("seats") ?: return emptyList()
        val result = mutableListOf<SupervisorSeat>()
        for (index in 0 until raw.length()) {
            val item = raw.optJSONObject(index) ?: continue
            parseSeat(item)?.let(result::add)
        }
        return result
    }

    private fun parseSeat(obj: JSONObject): SupervisorSeat? {
        val id = firstString(obj, listOf("seat_id", "agent_id", "id"))
        if (id.isBlank()) return null
        val presence = obj.optJSONObject("presence")
        val task = obj.optJSONObject("current_task")?.let(::parseTask)
        return SupervisorSeat(
            id = id,
            name = firstString(obj, listOf("seat_name", "agent_name", "name")).ifBlank { id },
            presenceState = presence?.let { firstString(it, listOf("state", "status")) }.takeIf { !it.isNullOrBlank() },
            lastActionAt = presence?.let { firstDouble(it, listOf("last_action_at", "last_seen", "last_action_at_epoch")) },
            currentTask = task,
            queuedCount = firstInt(obj, listOf("queued_count", "queued")),
        )
    }

    private fun parseTask(obj: JSONObject): SupervisorCurrentTask? {
        val id = firstString(obj, listOf("task_id", "id"))
        if (id.isBlank()) return null
        return SupervisorCurrentTask(
            id = id,
            title = firstString(obj, listOf("title")),
            status = firstString(obj, listOf("status", "state", "state_label")),
            claimedAt = firstDouble(obj, listOf("claimed_at", "claimed_at_epoch")),
            leaseExpiresAt = firstDouble(obj, listOf("lease_expires_at", "lease_until", "lease_expires_at_epoch")),
            lastProgressAt = firstDouble(obj, listOf("last_progress_at", "progress_at", "last_progress_at_epoch")),
        )
    }

    private fun firstString(obj: JSONObject, keys: List<String>): String {
        for (key in keys) {
            if (obj.has(key) && !obj.isNull(key)) {
                val value = obj.optString(key, "")
                if (value.isNotBlank()) return value
            }
        }
        return ""
    }

    private fun firstInt(obj: JSONObject, keys: List<String>): Int {
        for (key in keys) {
            if (obj.has(key) && !obj.isNull(key)) return obj.optInt(key, 0)
        }
        return 0
    }

    private fun firstDouble(obj: JSONObject, keys: List<String>): Double? {
        for (key in keys) {
            if (obj.has(key) && !obj.isNull(key)) {
                val value = obj.optDouble(key, 0.0)
                if (value > 0.0) return value
            }
        }
        return null
    }
}
