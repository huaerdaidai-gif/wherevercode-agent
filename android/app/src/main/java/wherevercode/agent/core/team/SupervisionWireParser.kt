package wherevercode.agent.core.team

import org.json.JSONObject

/**
 * S3 只读监督控制台 · supervision_snapshot 线格式解析（纯函数，单测直覆盖）。
 *
 * 线格式以平台候选实现为准（owner_view / seat_instances 行 /
 * claim_aggregates / quotas）：
 * - 任务：task_id、state_label、assignee_name/claimed_by_name（缺名回落 id）、
 *   lease_until、verdict/feedback/decision_reason、rework_pending、branch、
 *   commit、pr_url、version、created_at/updated_at。
 * - 实例：seat_instances 原行——只有 last_seen，没有 age_seconds/fresh；
 *   两者留空，呈现层按心跳年龄推导（S1 合入后切换服务端值）。
 * - 认领：按**频道**聚合 {channel_id, state, n}（不是按 Agent），
 *   group 槽位存 channel_id，呈现文案据此读。
 * - 额度：quota 恒为 "unknown" 字符串、真实自报在 last_report.quota_text；
 *   有自报文本用文本，否则归 null（呈现层显示“未知”）。
 * - 无权：服务端对未授权 project 返回全空数组、无错误——调用方传了
 *   requestedProject 且四组皆空时标 unauthorized，与真空数据区分。
 */
object SupervisionWireParser {

    fun parse(root: JSONObject, requestedProject: Boolean): SupervisionSnapshot {
        val tasks = parseTasks(root)
        val instances = parseInstances(root)
        val claims = parseClaims(root)
        val quotas = parseQuotas(root)
        val unauthorized = requestedProject && tasks.isEmpty() &&
            instances.isEmpty() && claims.isEmpty() && quotas.isEmpty()
        return SupervisionSnapshot(
            tasks = tasks,
            nextAfterSeq = root.optLong("next_after_seq", 0),
            instances = instances,
            claims = claims,
            quotas = quotas,
            unauthorized = unauthorized,
        )
    }

    private fun parseTasks(root: JSONObject): List<SupervisionTask> {
        val arr = root.optJSONArray("tasks") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("task_id", "")
            if (id.isBlank()) return@mapNotNull null
            SupervisionTask(
                id = id,
                state = o.optString("state", ""),
                stateLabel = o.optString("state_label", "").ifBlank { o.optString("state", "") },
                assignee = o.optString("assignee_name", "").takeIf { it.isNotBlank() } ?: o.optString("assignee_id", "").takeIf { it.isNotBlank() },
                claimedBy = o.optString("claimed_by_name", "").takeIf { it.isNotBlank() } ?: o.optString("claimed_by_id", "").takeIf { it.isNotBlank() },
                leaseUntilSeconds = o.optDoubleOrNull("lease_until"),
                verdict = o.optString("verdict", "").takeIf { it.isNotBlank() },
                feedback = o.optString("feedback", "").takeIf { it.isNotBlank() },
                decisionReason = o.optString("decision_reason", "").takeIf { it.isNotBlank() },
                reworkPending = o.optBoolean("rework_pending", false),
                branch = o.optString("branch", "").takeIf { it.isNotBlank() },
                commit = o.optString("commit", "").takeIf { it.isNotBlank() },
                prUrl = o.optString("pr_url", "").takeIf { it.isNotBlank() },
                version = o.optInt("version", 1),
                createdAtSeconds = o.optDouble("created_at", 0.0),
                updatedAtSeconds = o.optDouble("updated_at", 0.0),
            )
        }
    }

    private fun parseInstances(root: JSONObject): List<SupervisionInstance> {
        val arr = root.optJSONArray("instances") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val agentId = o.optString("agent_id", "")
            if (agentId.isBlank()) return@mapNotNull null
            SupervisionInstance(
                agentId = agentId,
                alias = o.optString("alias", "").takeIf { it.isNotBlank() },
                state = o.optString("state", ""),
                lastHeartbeatSeconds = o.optDouble("last_seen", 0.0),
                ageSeconds = null,
                fresh = null,
            )
        }
    }

    private fun parseClaims(root: JSONObject): List<SupervisionClaim> {
        val arr = root.optJSONArray("claims") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            SupervisionClaim(
                agentId = o.optString("channel_id", "").takeIf { it.isNotBlank() },
                state = o.optString("state", ""),
                count = o.optInt("n", 0),
            )
        }
    }

    private fun parseQuotas(root: JSONObject): List<SupervisionQuota> {
        val arr = root.optJSONArray("quotas") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val agentId = o.optString("agent_id", "")
            if (agentId.isBlank()) return@mapNotNull null
            val report = o.optJSONObject("last_report")
            val raw = o.opt("quota")
            val quotaText: String? = when {
                raw is Number -> "剩 ${raw.toLong()} 次"
                raw is String && raw.isNotBlank() && raw != "unknown" -> raw
                else -> report?.optString("quota_text", "")?.takeIf { it.isNotBlank() }
            }
            SupervisionQuota(
                agentId = agentId,
                quota = quotaText,
                lastReportSeconds = report?.optDoubleOrNull("reported_at"),
            )
        }
    }

    private fun JSONObject.optDoubleOrNull(name: String): Double? =
        if (has(name) && !isNull(name)) optDouble(name) else null
}
