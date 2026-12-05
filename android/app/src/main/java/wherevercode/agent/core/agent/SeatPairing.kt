// WhereverCode Agent — Android
//
// 云端席（MCP）一键添加预设 + 扫码/粘贴配对 URI 解析与校验（608150d2）。
//
// 安全边界：
// 1. 配对码/QR URI 只携带连接坐标与一次性 6 位配对码或席位元数据，
//    严禁携带密码、私钥、Cookie、Bearer 令牌或 API Key（含敏感参数直接拒收）。
// 2. 云端席的 Bearer 钥匙一律在保存时于本机现生成并写入 Keystore
//    （CloudAgentCredentialStore），绝不进日志或 URI。
// 3. 四分法严格保持：设备配对归设备页，云端 MCP 席归 Agent 页，删谁只删谁、不级联。

package wherevercode.agent.core.agent

import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/** 云端席（MCP 连接器）一键添加预设。 */
data class CloudSeatPreset(
    val id: String,
    val displayName: String,
    val defaultAgentIdPrefix: String,
    val defaultRoles: List<String>,
    val defaultCanDispatch: Boolean,
    val setupHint: String,
) {
    companion object {
        val CHATGPT = CloudSeatPreset(
            id = "chatgpt-mcp",
            displayName = "ChatGPT（云端 MCP）",
            defaultAgentIdPrefix = "chatgpt-mcp",
            defaultRoles = CloudAgent.DEFAULT_ROLES,
            defaultCanDispatch = false,
            setupHint = "身份验证选“无”，填连接地址与 Bearer 钥匙；可建多个每天定时任务覆盖轮询时段。",
        )
        val GROK = CloudSeatPreset(
            id = "grok-mcp",
            displayName = "Grok（云端 MCP）",
            defaultAgentIdPrefix = "grok-mcp",
            defaultRoles = CloudAgent.DEFAULT_ROLES,
            defaultCanDispatch = false,
            setupHint = "身份验证选“无”，在 Grok 自定义连接器里填连接地址与 Authorization: Bearer 钥匙。",
        )
        val MANUS = CloudSeatPreset(
            id = "manus-mcp",
            displayName = "Manus（云端 MCP）",
            defaultAgentIdPrefix = "manus-mcp",
            defaultRoles = CloudAgent.DEFAULT_ROLES,
            defaultCanDispatch = false,
            setupHint = "身份验证选“无”，填 Authorization: Bearer 钥匙并附加 User-Agent: WhereverCode-CloudAgent/1.0。",
        )
        val MUSE = CloudSeatPreset(
            id = "muse-mcp",
            displayName = "Muse（云端 MCP）",
            defaultAgentIdPrefix = "muse-mcp",
            defaultRoles = listOf(CloudAgent.ROLE_DEVELOP, CloudAgent.ROLE_REVIEW, CloudAgent.ROLE_DELIVER),
            defaultCanDispatch = true,
            setupHint = "身份验证选“无”，在 Muse 连接器设置里填连接地址与 Authorization: Bearer 钥匙。",
        )
        val CLAUDE = CloudSeatPreset(
            id = "claude-mcp",
            displayName = "Claude（云端 MCP）",
            defaultAgentIdPrefix = "claude-mcp",
            defaultRoles = CloudAgent.DEFAULT_ROLES,
            defaultCanDispatch = false,
            setupHint = "身份验证选“无”，在自定义 MCP 连接器里填连接地址与 Authorization: Bearer 钥匙。",
        )

        val ALL: List<CloudSeatPreset> = listOf(CHATGPT, GROK, MANUS, MUSE, CLAUDE)

        fun byId(id: String): CloudSeatPreset? =
            ALL.firstOrNull { it.id.equals(id, ignoreCase = true) }
    }

    fun buildRecord(
        agentId: String,
        keyRef: String,
        cloudHomeDeviceId: String? = null,
    ): CloudAgentForm.Result = CloudAgentForm.buildRecord(
        name = displayName,
        agentId = agentId,
        cloudHomeDeviceId = cloudHomeDeviceId,
        roles = defaultRoles,
        canDispatch = defaultCanDispatch,
        keyRef = keyRef,
        capabilities = listOf("mcp", "cloud-seat"),
        dispatchable = true,
        knownLimits = null,
        existing = null,
    )
}

/** 扫码或粘贴解析出的配对/席位载荷。 */
sealed class PairingQrPayload {
    data class HandDevicePair(
        val displayName: String,
        val host: String,
        val port: Int,
        val pairCode: String?,
        val fingerprintPrefix: String?,
        val publicHost: String?,
    ) : PairingQrPayload()

    data class CloudMcpSeat(
        val displayName: String,
        val roles: List<String>,
        val canDispatch: Boolean,
        val endpointUrl: String?,
    ) : PairingQrPayload()
}

sealed class PairingParseResult {
    data class Ok(val payload: PairingQrPayload) : PairingParseResult()
    data class Rejected(val message: String) : PairingParseResult()
}

/**
 * 扫码/配对码解析与构造（纯 Kotlin，可单测）。
 *
 * 支持两种格式：
 * 1. URI：`wherevercode://pair?host=...&port=18743&code=123456&name=...&fp=...`
 *    或 `wherevercode://seat?kind=cloud_mcp&name=...&roles=dev,review&dispatch=false`
 * 2. JSON：`{"type":"hand_pair", ...}` 或 `{"type":"cloud_mcp", ...}`
 */
object SeatPairingParser {
    private const val DEFAULT_HAND_PORT = 18743
    private val SIX_DIGITS = Regex("^\\d{6}$")
    private val FORBIDDEN_SECRET_KEYS = setOf(
        "token", "key", "api_key", "apikey", "secret", "password", "passwd",
        "authorization", "bearer", "cookie", "private_key", "privatekey",
    )

    fun parse(rawInput: String): PairingParseResult {
        val trimmed = rawInput.trim()
        if (trimmed.isBlank()) {
            return PairingParseResult.Rejected("配对内容不能为空。")
        }
        return if (trimmed.startsWith("{")) {
            parseJson(trimmed)
        } else if (trimmed.startsWith("wherevercode://", ignoreCase = true)) {
            parseUri(trimmed)
        } else {
            PairingParseResult.Rejected("不支持的配对格式：请扫描或粘贴 wherevercode:// 配对链接或标准配对 JSON。")
        }
    }

    fun formatHandPairingUri(
        host: String,
        port: Int = DEFAULT_HAND_PORT,
        displayName: String? = null,
        pairCode: String? = null,
        fingerprintPrefix: String? = null,
        publicHost: String? = null,
    ): String {
        val params = mutableListOf<String>()
        params += "host=${encode(host.trim())}"
        params += "port=$port"
        displayName?.trim()?.takeIf { it.isNotEmpty() }?.let { params += "name=${encode(it)}" }
        pairCode?.trim()?.takeIf { SIX_DIGITS.matches(it) }?.let { params += "code=$it" }
        fingerprintPrefix?.trim()?.takeIf { it.isNotEmpty() }?.let { params += "fp=${encode(it)}" }
        publicHost?.trim()?.takeIf { it.isNotEmpty() }?.let { params += "public_host=${encode(it)}" }
        return "wherevercode://pair?${params.joinToString("&")}"
    }

    private fun parseUri(raw: String): PairingParseResult {
        val uri = try {
            URI(raw)
        } catch (_: Exception) {
            return PairingParseResult.Rejected("配对链接格式无效。")
        }
        val params = parseQuery(uri.rawQuery.orEmpty())
        val forbidden = params.keys.firstOrNull { it.lowercase() in FORBIDDEN_SECRET_KEYS }
        if (forbidden != null) {
            return PairingParseResult.Rejected("安全拒绝：配对链接不得包含凭证参数（$forbidden），钥匙须在本地 Keystore 生成。")
        }
        return when (uri.host?.lowercase()) {
            "pair" -> validateHandPair(
                host = params["host"].orEmpty(),
                portStr = params["port"],
                displayName = params["name"],
                pairCode = params["code"],
                fingerprintPrefix = params["fp"],
                publicHost = params["public_host"],
            )
            "seat" -> {
                val kind = params["kind"]?.lowercase().orEmpty()
                if (kind != "cloud_mcp") {
                    return PairingParseResult.Rejected("不支持的席位类型：$kind（仅支持 cloud_mcp）。")
                }
                val roles = params["roles"]
                    ?.split(",")
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?.takeIf { it.isNotEmpty() }
                    ?: CloudAgent.DEFAULT_ROLES
                validateCloudMcpSeat(
                    displayName = params["name"].orEmpty(),
                    roles = roles,
                    canDispatch = params["dispatch"].equals("true", ignoreCase = true),
                    endpointUrl = params["endpoint"],
                )
            }
            else -> PairingParseResult.Rejected("未知配对动作：${uri.host ?: "(空)"}（支持 pair / seat）。")
        }
    }

    private fun parseJson(raw: String): PairingParseResult {
        val obj = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return PairingParseResult.Rejected("配对 JSON 无法解析。")
        }
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k.lowercase() in FORBIDDEN_SECRET_KEYS) {
                return PairingParseResult.Rejected("安全拒绝：配对 JSON 不得包含凭证字段（$k）。")
            }
        }
        return when (obj.optString("type").lowercase()) {
            "hand_pair" -> validateHandPair(
                host = obj.optString("host", ""),
                portStr = if (obj.has("port")) obj.optInt("port", DEFAULT_HAND_PORT).toString() else null,
                displayName = obj.optString("name", "").takeIf { it.isNotBlank() },
                pairCode = obj.optString("code", "").takeIf { it.isNotBlank() },
                fingerprintPrefix = obj.optString("fp", "").takeIf { it.isNotBlank() },
                publicHost = obj.optString("public_host", "").takeIf { it.isNotBlank() },
            )
            "cloud_mcp" -> {
                val rolesArr = obj.optJSONArray("roles")
                val roles = mutableListOf<String>()
                if (rolesArr != null) {
                    for (i in 0 until rolesArr.length()) {
                        rolesArr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { roles += it }
                    }
                }
                validateCloudMcpSeat(
                    displayName = obj.optString("name", ""),
                    roles = roles.ifEmpty { CloudAgent.DEFAULT_ROLES },
                    canDispatch = obj.optBoolean("dispatch", false),
                    endpointUrl = obj.optString("endpoint", "").takeIf { it.isNotBlank() },
                )
            }
            else -> PairingParseResult.Rejected("未知配对 JSON 类型：${obj.optString("type")}")
        }
    }

    private fun validateHandPair(
        host: String,
        portStr: String?,
        displayName: String?,
        pairCode: String?,
        fingerprintPrefix: String?,
        publicHost: String?,
    ): PairingParseResult {
        val cleanHost = host.trim()
        if (cleanHost.isBlank()) {
            return PairingParseResult.Rejected("配对信息缺少设备主机地址（host）。")
        }
        val port = if (portStr.isNullOrBlank()) {
            DEFAULT_HAND_PORT
        } else {
            portStr.trim().toIntOrNull()
                ?: return PairingParseResult.Rejected("端口号无效：$portStr")
        }
        if (port !in 1..65535) {
            return PairingParseResult.Rejected("端口号超出范围（1-65535）：$port")
        }
        val cleanCode = pairCode?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanCode != null && !SIX_DIGITS.matches(cleanCode)) {
            return PairingParseResult.Rejected("配对码必须是 6 位数字。")
        }
        val name = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: cleanHost
        return PairingParseResult.Ok(
            PairingQrPayload.HandDevicePair(
                displayName = name,
                host = cleanHost,
                port = port,
                pairCode = cleanCode,
                fingerprintPrefix = fingerprintPrefix?.trim()?.takeIf { it.isNotEmpty() },
                publicHost = publicHost?.trim()?.takeIf { it.isNotEmpty() },
            ),
        )
    }

    private fun validateCloudMcpSeat(
        displayName: String,
        roles: List<String>,
        canDispatch: Boolean,
        endpointUrl: String?,
    ): PairingParseResult {
        val cleanName = displayName.trim()
        if (cleanName.isBlank()) {
            return PairingParseResult.Rejected("云端 MCP 席位缺少名称（name）。")
        }
        val unknownRole = roles.firstOrNull { it !in CloudAgent.ALL_ROLES }
        if (unknownRole != null) {
            return PairingParseResult.Rejected("云端 MCP 席位包含未知角色：$unknownRole")
        }
        val cleanEndpoint = endpointUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanEndpoint != null) {
            val uri = try {
                URI(cleanEndpoint)
            } catch (_: Exception) {
                return PairingParseResult.Rejected("云端 MCP 连接地址无效。")
            }
            if (!uri.scheme.equals("https", ignoreCase = true)) {
                return PairingParseResult.Rejected("云端 MCP 连接地址必须使用 HTTPS。")
            }
            val host = uri.host?.lowercase().orEmpty()
            if (host.isBlank() || host == "localhost" || host == "127.0.0.1" || host == "::1") {
                return PairingParseResult.Rejected("云端 MCP 连接地址不能使用本机回环地址（云端 Agent 无法连入）。")
            }
        }
        return PairingParseResult.Ok(
            PairingQrPayload.CloudMcpSeat(
                displayName = cleanName,
                roles = roles.distinct(),
                canDispatch = canDispatch,
                endpointUrl = cleanEndpoint,
            ),
        )
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in query.split("&")) {
            if (pair.isBlank()) continue
            val idx = pair.indexOf('=')
            val key = if (idx >= 0) decode(pair.substring(0, idx)) else decode(pair)
            val value = if (idx >= 0) decode(pair.substring(idx + 1)) else ""
            if (key.isNotBlank()) out[key] = value
        }
        return out
    }

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")
    private fun decode(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (_: Exception) {
        s
    }
}
