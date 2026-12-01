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
 * - 授权三态（S3 复审修正）：只认服务端显式 authorized 字段且必须
 *   是真布尔——true＝有权（数据照常）；false＝无权；字段缺失或类型
 *   错误（字符串/数字）＝授权未知 authUnknown，解析层直接丢弃四组
 *   数据、呈现层只显示未知提示，绝不把未知当有权展示快照。
 *   requestedProject 参数保留兼容调用点，不再参与授权判定。
 */
object SupervisionWireParser {

    fun parse(root: JSONObject, requestedProject: Boolean): SupervisionSnapshot {
        val tasks = parseTasks(root)
        val instances = parseInstances(root)
        val claims = parseClaims(root)
        val quotas = parseQuotas(root)
        // org.json: opt() 对真布尔返回 Boolean，缺失/NULL/字符串/数字
        // 都不是 Boolean —— 据此严格区分三态，不做默认猜测。
        val authorized = root.opt("authorized") as? Boolean
        val authUnknown = authorized == null
        val unauthorized = authorized == false
        return SupervisionSnapshot(
            tasks = if (authUnknown) emptyList() else tasks,
            nextAfterSeq = root.optLong("next_after_seq", 0),
            instances = if (authUnknown) emptyList() else instances,
            claims = if (authUnknown) emptyList() else claims,
            quotas = if (authUnknown) emptyList() else quotas,
            unauthorized = unauthorized,
            authUnknown = authUnknown,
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
