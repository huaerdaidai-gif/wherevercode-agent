package wherevercode.agent.core.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * 号池组（App 展示模型；与平台 `seat_pool_groups` 台账字段对应）。
 *
 * 这里只保存用户自填标签、能力与额度台账。界面和请求体都不接收令牌、
 * 密钥、端点、URL、IP 或主机名；服务/渠道名始终只是用户自填标签。
 */
data class SeatPoolGroup(
    val poolId: String,
    val label: String,
    val name: String,
    val strategy: String,
    val status: String,
    val members: List<SeatPoolMember> = emptyList(),
)

/** 号池成员席位；额度字段为平台抽象额度单位，不绑定任何具体服务。 */
data class SeatPoolMember(
    val memberId: String,
    val poolId: String,
    val agentId: String,
    val alias: String,
    val provider: String,
    val capabilities: List<String>,
    val ordinal: Int,
    val status: String,
    val quotaLimit: Int,
    val usedQuota: Int,
    val remainingQuota: Int,
    val quotaResetAt: String,
    val cooldownUntil: String,
    val lastError: String,
    val selectedCount: Int,
    val lastSelectedAt: String,
) {
    val enabled: Boolean get() = status != STATUS_DISABLED

    companion object {
        const val STATUS_ACTIVE = "active"
        const val STATUS_DISABLED = "disabled"
        const val STATUS_EXHAUSTED = "exhausted"
        const val STATUS_COOLDOWN = "cooldown"
        const val CAPABILITY_WORK = "work"
        const val CAPABILITY_REVIEW = "review"
    }
}

/**
 * App 号池界面到平台 MCP 工具的只读/自助操作适配层。
 *
 * [callTool] 便于单测替换为假实现；生产界面由 [PlatformChannelMcpTransport.callTool]
 * 注入。工具失败时直接抛出平台传输异常，界面如实展示错误，不在本地伪造成功状态。
 */
class SeatPoolRepository(
    private val callTool: (String, JSONObject) -> JSONObject,
) {
    constructor(transport: PlatformChannelMcpTransport) : this(transport::callTool)

    fun listGroups(): List<SeatPoolGroup> {
        val result = callTool(TOOL_LIST_GROUPS, JSONObject())
        return parseGroups(result)
    }

    fun listMembers(poolLabel: String): List<SeatPoolMember> {
        requireLabel(poolLabel)
        val result = callTool(
            TOOL_LIST_MEMBERS,
            JSONObject().put("pool_label", poolLabel),
        )
        return parseMembers(result.optJSONArray("members") ?: result.optJSONArray("seats"))
    }

    fun joinPool(
        poolLabel: String,
        alias: String,
        provider: String,
        capabilities: List<String>,
        quotaLimit: Int,
    ): SeatPoolMember {
        val arguments = buildJoinArguments(poolLabel, alias, provider, capabilities, quotaLimit)
        val result = callTool(TOOL_JOIN, arguments)
        return parseMember(result)
    }

    fun setMemberEnabled(poolLabel: String, memberId: String, enabled: Boolean): JSONObject {
        requireLabel(poolLabel)
        requireMemberId(memberId)
        return callTool(
            TOOL_SET_ENABLED,
            JSONObject()
                .put("pool_label", poolLabel)
                .put("member_id", memberId)
                .put("enabled", enabled),
        )
    }

    fun removeMember(poolLabel: String, memberId: String): JSONObject {
        requireLabel(poolLabel)
        requireMemberId(memberId)
        return callTool(
            TOOL_REMOVE_MEMBER,
            JSONObject()
                .put("pool_label", poolLabel)
                .put("member_id", memberId),
        )
    }

    internal fun buildJoinArguments(
        poolLabel: String,
        alias: String,
        provider: String,
        capabilities: List<String>,
        quotaLimit: Int,
    ): JSONObject {
        requireLabel(poolLabel)
        val cleanAlias = alias.trim()
        val cleanProvider = provider.trim()
        requireTextSafe(cleanAlias, "账号名", maxLength = 120)
        requireTextSafe(cleanProvider, "服务标签", maxLength = 120)

        val normalizedCapabilities = capabilities.map { it.trim().lowercase() }
            .filter { it == SeatPoolMember.CAPABILITY_WORK || it == SeatPoolMember.CAPABILITY_REVIEW }
            .distinct()
        require(normalizedCapabilities.isNotEmpty()) { "请至少选择一种可承接的任务类型。" }

        val limit = quotaLimit.coerceIn(0, MAX_QUOTA_LIMIT)
        val arguments = JSONObject()
            .put("pool_label", poolLabel.trim())
            .put("capabilities", JSONArray(normalizedCapabilities))
            .put("quota_limit", limit)
        if (cleanAlias.isNotBlank()) arguments.put("alias", cleanAlias)
        if (cleanProvider.isNotBlank()) arguments.put("provider", cleanProvider)
        return arguments
    }

    private fun parseGroups(result: JSONObject): List<SeatPoolGroup> {
        val raw = result.optJSONArray("groups") ?: result.optJSONArray("pools") ?: return emptyList()
        return buildList {
            for (index in 0 until raw.length()) {
                val obj = raw.optJSONObject(index) ?: continue
                add(parseGroup(obj))
            }
        }
    }

    private fun parseGroup(obj: JSONObject): SeatPoolGroup {
        val members = parseMembers(obj.optJSONArray("members"))
        return SeatPoolGroup(
            poolId = obj.optString("pool_id", obj.optString("id", "")),
            label = obj.optString("pool_label", obj.optString("label", "")),
            name = obj.optString("name", ""),
            strategy = obj.optString("strategy", "ordinal"),
            status = obj.optString("status", SeatPoolMember.STATUS_ACTIVE),
            members = members,
        )
    }

    private fun parseMembers(raw: JSONArray?): List<SeatPoolMember> {
        raw ?: return emptyList()
        return buildList {
            for (index in 0 until raw.length()) {
                val obj = raw.optJSONObject(index) ?: continue
                add(parseMember(obj))
            }
        }
    }

    private fun parseMember(obj: JSONObject): SeatPoolMember {
        val capabilities = when (val raw = obj.opt("capabilities")) {
            is JSONArray -> buildList {
                for (index in 0 until raw.length()) {
                    raw.optString(index, "").takeIf { it.isNotBlank() }?.let(::add)
                }
            }
            is String -> raw.split(',').map { it.trim() }.filter { it.isNotBlank() }
            else -> emptyList()
        }
        return SeatPoolMember(
            memberId = obj.optString("member_id", obj.optString("id", "")),
            poolId = obj.optString("pool_id", ""),
            agentId = obj.optString("agent_id", ""),
            alias = obj.optString("alias", ""),
            provider = obj.optString("provider", ""),
            capabilities = capabilities,
            ordinal = obj.optInt("ordinal", 0),
            status = obj.optString("status", SeatPoolMember.STATUS_ACTIVE),
            quotaLimit = obj.optInt("quota_limit", DEFAULT_QUOTA_LIMIT),
            usedQuota = obj.optInt("used_quota", 0),
            remainingQuota = obj.optInt("remaining_quota", obj.optInt("remaining", 0)),
            quotaResetAt = obj.optString("quota_reset_at", ""),
            cooldownUntil = obj.optString("cooldown_until", ""),
            lastError = obj.optString("last_error", ""),
            selectedCount = obj.optInt("selected_count", 0),
            lastSelectedAt = obj.optString("last_selected_at", ""),
        )
    }

    private fun requireLabel(value: String) {
        val label = value.trim()
        require(label.isNotBlank()) { "号池标签不能为空。" }
        requireTextSafe(label, "号池标签", maxLength = 120)
    }

    private fun requireMemberId(memberId: String) {
        require(memberId.isNotBlank()) { "成员编号不能为空。" }
    }

    private fun requireTextSafe(value: String, fieldName: String, maxLength: Int) {
        require(value.length <= maxLength) { "$fieldName 不能超过 $maxLength 个字符。" }
        require(!FORBIDDEN_PATTERN.containsMatchIn(value)) { "$fieldName 只能填写普通标签，不能填写地址、令牌或密钥。" }
    }

    private companion object {
        const val TOOL_LIST_GROUPS = "seat_pool_groups_list"
        const val TOOL_LIST_MEMBERS = "seat_pool_members_list"
        const val TOOL_JOIN = "seat_pool_join"
        const val TOOL_SET_ENABLED = "seat_pool_member_set_enabled"
        const val TOOL_REMOVE_MEMBER = "seat_pool_member_remove"
        const val DEFAULT_QUOTA_LIMIT = 100
        const val MAX_QUOTA_LIMIT = 1_000_000
        private val FORBIDDEN_PATTERN = Regex(
            """https?://|://|\b\d{1,3}(?:\.\d{1,3}){3}\b|token|secret|password|api[_-]?key""",
            RegexOption.IGNORE_CASE,
        )
    }
}
