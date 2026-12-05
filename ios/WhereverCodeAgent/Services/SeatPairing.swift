import Foundation

// MARK: - 云端席位与配对（与安卓 CloudAgent.kt / CloudAgentForm.kt / SeatPairing.kt 等价）
//
// 公开版席位两条路：
//  1) 云端席（MCP 直连）：按 CloudAgentForm 造一条 kind=cloud 的 AgentRecord，
//     钥匙只存引用名（key:<agentId>），真钥匙永不进记录、不进二维码。
//  2) 配对载荷（二维码/链接）：Hand 设备配对与云端 MCP 席位两种，解析时
//     命中任何敏感字段名（token/key/secret/...）整包拒绝——凭证永不走码。

/// 云端 Agent（MCP 连接器席位）的固定口径，与 Agent 页既有云端表单同源。
public enum CloudAgent {
    public static let adapterId = "cloud-agent"

    public static let roleDevelop = "dev"
    public static let roleReview = "review"
    public static let roleDeliver = "deliver"

    public static let allRoles: [String] = [roleDevelop, roleReview, roleDeliver]
    public static let defaultRoles: [String] = [roleDevelop, roleReview]

    public static func roleLabel(_ role: String) -> String {
        switch role {
        case roleDevelop: return "开发"
        case roleReview: return "审查"
        case roleDeliver: return "递代码"
        default: return role
        }
    }

    public static func rolesLabel(_ roles: [String]) -> String {
        roles.map { roleLabel($0) }.joined(separator: "、")
    }
}

/// 云端 Agent 记录构造：校验口径与安卓 CloudAgentForm.buildRecord 一致。
public enum CloudAgentForm {
    public enum Result: Equatable {
        case ok(AgentRecord)
        case rejected(String)
    }

    public static func buildRecord(
        name: String,
        agentId: String,
        cloudHomeDeviceId: String?,
        roles: [String],
        canDispatch: Bool,
        keyRef: String?,
        capabilities: [String],
        dispatchable: Bool,
        knownLimits: String?,
        existing: AgentRecord?
    ) -> Result {
        let trimmedName = name.trimmingCharacters(in: .whitespaces)
        guard !trimmedName.isEmpty else { return .rejected("云端 Agent 名称不能为空") }
        guard !roles.isEmpty else { return .rejected("云端 Agent 至少选择一个角色（开发/审查/递代码）") }
        let unknown = roles.filter { !CloudAgent.allRoles.contains($0) }
        guard unknown.isEmpty else { return .rejected("未知角色：\(unknown.joined(separator: ","))") }
        let ref = keyRef?.trimmingCharacters(in: .whitespaces)
        guard let ref, !ref.isEmpty else {
            return .rejected("云端 Agent 需要钥匙引用（key:<名称>），真钥匙只存本机钥匙串")
        }
        var record = AgentRecord(
            agentId: agentId,
            displayName: trimmedName,
            kind: .cloud,
            access: .connector,
            baseUrl: nil,
            authRef: ref,
            lastTestSummary: existing?.lastTestSummary ?? "本地已登记",
            memberConnectionState: existing?.memberConnectionState ?? "NOT_CONNECTED",
            deviceId: nil,
            deviceFolder: nil
        )
        record.brainKind = "CLOUD_AGENT"
        record.adapterId = CloudAgent.adapterId
        record.capabilities = capabilities
        record.dispatchable = dispatchable
        record.enabled = existing?.enabled ?? true
        record.knownLimits = knownLimits
        record.addHint = existing?.addHint
        record.loginState = existing?.loginState ?? .unknown
        record.lastTestedAtEpochSeconds = existing?.lastTestedAtEpochSeconds
        record.cloudRoles = roles
        record.canDispatch = canDispatch
        let home = cloudHomeDeviceId?.trimmingCharacters(in: .whitespaces)
        record.cloudHomeDeviceId = (home?.isEmpty == false) ? home : nil
        record.quotaRule = existing?.quotaRule ?? "按厂商额度"
        record.createdAtEpochSeconds = existing?.createdAtEpochSeconds ?? 0
        record.updatedAtEpochSeconds = existing?.updatedAtEpochSeconds ?? 0
        return .ok(record)
    }
}

/// 云端 MCP 席位预设：一键添加的现成席位（ChatGPT/Grok/Manus/Claude/Muse）。
/// agentIdPrefix 与 setupHint 与安卓 CloudSeatPreset 同义同文。
public struct CloudSeatPreset: Equatable, Sendable {
    public let presetId: String
    public let displayName: String
    public let agentIdPrefix: String
    public let defaultRoles: [String]
    public let defaultCanDispatch: Bool
    public let setupHint: String

    public static let chatgpt = CloudSeatPreset(presetId: "chatgpt-mcp", displayName: "ChatGPT", agentIdPrefix: "chatgpt-mcp", defaultRoles: CloudAgent.defaultRoles, defaultCanDispatch: false, setupHint: "身份验证选“无”，填连接地址与 Bearer 钥匙；可建多个每天定时任务覆盖轮询时段。")
    public static let grok = CloudSeatPreset(presetId: "grok-mcp", displayName: "Grok", agentIdPrefix: "grok-mcp", defaultRoles: CloudAgent.defaultRoles, defaultCanDispatch: false, setupHint: "身份验证选“无”，在 Grok 自定义连接器里填连接地址与 Authorization: Bearer 钥匙。")
    public static let manus = CloudSeatPreset(presetId: "manus-mcp", displayName: "Manus", agentIdPrefix: "manus-mcp", defaultRoles: CloudAgent.defaultRoles, defaultCanDispatch: false, setupHint: "身份验证选“无”，填 Authorization: Bearer 钥匙并附加 User-Agent: WhereverCode-CloudAgent/1.0。")
    public static let claude = CloudSeatPreset(presetId: "claude-mcp", displayName: "Claude", agentIdPrefix: "claude-mcp", defaultRoles: CloudAgent.defaultRoles, defaultCanDispatch: false, setupHint: "身份验证选“无”，在自定义 MCP 连接器里填连接地址与 Authorization: Bearer 钥匙。")
    public static let muse = CloudSeatPreset(presetId: "muse-mcp", displayName: "Muse", agentIdPrefix: "muse-mcp", defaultRoles: CloudAgent.allRoles, defaultCanDispatch: true, setupHint: "身份验证选“无”，在 Muse 连接器设置里填连接地址与 Authorization: Bearer 钥匙。")

    public static let all: [CloudSeatPreset] = [chatgpt, grok, manus, claude, muse]

    public static func byId(_ presetId: String) -> CloudSeatPreset? {
        all.first { $0.presetId == presetId }
    }

    public func buildRecord(agentId: String, keyRef: String, cloudHomeDeviceId: String? = nil) -> CloudAgentForm.Result {
        CloudAgentForm.buildRecord(
            name: displayName,
            agentId: agentId,
            cloudHomeDeviceId: cloudHomeDeviceId,
            roles: defaultRoles,
            canDispatch: defaultCanDispatch,
            keyRef: keyRef,
            capabilities: ["mcp", "cloud-seat"],
            dispatchable: true,
            knownLimits: nil,
            existing: nil
        )
    }
}


/// 云端席位 Agent 标识生成：一键添加与配对落座共用。把任意显示名
/// 压成 [a-z0-9-] 标识（压空了用 cloud-seat），与已有标识撞名时
/// 依次加 -2、-3……纯函数，可单测。
public enum CloudSeatIds {
    public static func slug(_ raw: String) -> String {
        var out = ""
        var lastDash = false
        for scalar in raw.lowercased().unicodeScalars {
            if (scalar.value >= 97 && scalar.value <= 122)
                || (scalar.value >= 48 && scalar.value <= 57) {
                out.unicodeScalars.append(scalar)
                lastDash = false
            } else if !lastDash && !out.isEmpty {
                out.append("-")
                lastDash = true
            }
        }
        while out.hasSuffix("-") { out.removeLast() }
        return out.isEmpty ? "cloud-seat" : out
    }

    public static func uniqueAgentId(base: String, existing: [String]) -> String {
        let root = slug(base)
        if !existing.contains(root) { return root }
        var n = 2
        while existing.contains("\(root)-\(n)") { n += 1 }
        return "\(root)-\(n)"
    }
}

/// 扫码或粘贴解析出的配对/席位载荷。
public enum PairingQrPayload: Equatable, Sendable {
    case handDevicePair(displayName: String, host: String, port: Int, pairCode: String?, fingerprintPrefix: String?, publicHost: String?)
    case cloudMcpSeat(displayName: String, roles: [String], canDispatch: Bool, endpointUrl: String?)
}

public enum PairingParseResult: Equatable, Sendable {
    case ok(PairingQrPayload)
    case rejected(String)
}

/// 配对载荷解析与生成。只接受 wherevercode:// 链接或约定 JSON；
/// 命中敏感字段名一律拒绝，凭证永不经二维码/链接传递。
public enum SeatPairingParser {
    public static let forbiddenSecretKeys: Set<String> = [
        "token", "key", "api_key", "apikey", "secret", "password", "passwd",
        "authorization", "bearer", "cookie", "private_key", "privatekey",
    ]

    public static func parse(_ raw: String) -> PairingParseResult {
        let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.isEmpty { return .rejected("配对内容为空") }
        if text.hasPrefix("{") { return parseJson(text) }
        if text.lowercased().hasPrefix("wherevercode://") { return parseUri(text) }
        return .rejected("无法识别的配对内容：只接受 wherevercode:// 配对链接或配对 JSON")
    }

    /// 生成 Hand 配对链接（字段顺序与安卓 formatHandPairingUri 一致）。
    public static func formatHandPairingUri(
        host: String,
        port: Int,
        displayName: String?,
        pairCode: String?,
        fingerprintPrefix: String?,
        publicHost: String?
    ) -> String {
        var params: [String] = []
        params.append("host=\(urlEncode(host))")
        params.append("port=\(port)")
        if let displayName, !displayName.isEmpty { params.append("name=\(urlEncode(displayName))") }
        if let pairCode, pairCode.count == 6, pairCode.allSatisfy({ $0.isNumber }) {
            params.append("code=\(urlEncode(pairCode))")
        }
        if let fingerprintPrefix, !fingerprintPrefix.isEmpty { params.append("fp=\(urlEncode(fingerprintPrefix))") }
        if let publicHost, !publicHost.isEmpty { params.append("public_host=\(urlEncode(publicHost))") }
        return "wherevercode://pair?" + params.joined(separator: "&")
    }

    // MARK: - JSON

    private static func parseJson(_ text: String) -> PairingParseResult {
        guard let data = text.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data),
              let json = obj as? [String: Any] else {
            return .rejected("配对 JSON 无法解析")
        }
        if let hit = json.keys.first(where: { forbiddenSecretKeys.contains($0.lowercased()) }) {
            return .rejected("配对内容包含敏感字段「\(hit)」，已拒绝：凭证永不经二维码传递")
        }
        let type = (json["type"] as? String)?.lowercased() ?? ""
        switch type {
        case "hand_pair", "hand", "device_pair":
            let name = optString(json, "name")
            let host = optString(json, "host")
            let port = optInt(json, "port", 18743)
            let codeRaw = optString(json, "code").trimmingCharacters(in: .whitespaces)
            let code: String? = codeRaw.isEmpty ? nil : codeRaw
            let fp = optString(json, "fp")
            let publicHost = optString(json, "public_host")
            return validateHandPair(
                displayName: name.isEmpty ? "设备 Hand" : name,
                host: host, port: port, pairCode: code,
                fingerprintPrefix: fp.isEmpty ? nil : fp,
                publicHost: publicHost.isEmpty ? nil : publicHost
            )
        case "cloud_mcp", "cloud_seat", "mcp_seat":
            let name = optString(json, "name")
            var roles: [String] = []
            if let arr = json["roles"] as? [Any] {
                roles = arr.compactMap { ($0 as? String)?.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
            }
            if roles.isEmpty {
                roles = optString(json, "roles").split(separator: ",")
                    .map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
            }
            let endpointRaw = optString(json, "endpoint")
            return validateCloudMcpSeat(
                displayName: name,
                roles: roles.isEmpty ? CloudAgent.defaultRoles : roles,
                canDispatch: optBool(json, "dispatch", false),
                endpointUrl: endpointRaw.isEmpty ? nil : endpointRaw
            )
        default:
            return .rejected("配对 JSON 的 type 不受支持：\(type.isEmpty ? "(空)" : type)")
        }
    }

    // MARK: - URI

    private static func parseUri(_ text: String) -> PairingParseResult {
        guard let schemeSep = text.range(of: "://") else {
            return .rejected("配对链接格式不正确")
        }
        let rest = String(text[schemeSep.upperBound...])
        let hostPart: String
        let queryPart: String
        if let q = rest.firstIndex(of: "?") {
            hostPart = String(rest[..<q])
            queryPart = String(rest[rest.index(after: q)...])
        } else {
            hostPart = rest
            queryPart = ""
        }
        let host = hostPart.lowercased()
        var params: [String: String] = [:]
        for pair in queryPart.split(separator: "&") {
            guard let eq = pair.firstIndex(of: "=") else { continue }
            let k = urlDecode(String(pair[..<eq])).lowercased()
            let v = urlDecode(String(pair[pair.index(after: eq)...]))
            params[k] = v
        }
        if let hit = params.keys.first(where: { forbiddenSecretKeys.contains($0) }) {
            return .rejected("配对链接包含敏感参数「\(hit)」，已拒绝：凭证永不经链接传递")
        }
        switch host {
        case "pair", "hand", "device":
            let portRaw = params["port"] ?? ""
            return validateHandPair(
                displayName: (params["name"]?.isEmpty == false) ? params["name"]! : "设备 Hand",
                host: params["host"] ?? "",
                port: Int(portRaw) ?? 18743,
                pairCode: (params["code"]?.isEmpty == false) ? params["code"] : nil,
                fingerprintPrefix: (params["fp"]?.isEmpty == false) ? params["fp"] : nil,
                publicHost: (params["public_host"]?.isEmpty == false) ? params["public_host"] : nil
            )
        case "seat", "cloud", "mcp":
            let kind = (params["kind"] ?? "").lowercased()
            if !kind.isEmpty && kind != "cloud_mcp" && kind != "cloud_seat" {
                return .rejected("seat 链接的 kind 不受支持：\(kind)")
            }
            let roles = (params["roles"] ?? "").split(separator: ",")
                .map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
            return validateCloudMcpSeat(
                displayName: params["name"] ?? "",
                roles: roles.isEmpty ? CloudAgent.defaultRoles : roles,
                canDispatch: (params["dispatch"] ?? "").lowercased() == "true",
                endpointUrl: (params["endpoint"]?.isEmpty == false) ? params["endpoint"] : nil
            )
        default:
            return .rejected("配对链接类型不受支持：\(host)")
        }
    }

    // MARK: - 校验

    private static func validateHandPair(
        displayName: String,
        host: String,
        port: Int,
        pairCode: String?,
        fingerprintPrefix: String?,
        publicHost: String?
    ) -> PairingParseResult {
        let h = host.trimmingCharacters(in: .whitespaces)
        if h.isEmpty { return .rejected("设备配对缺少主机地址（host）") }
        if port < 1 || port > 65535 { return .rejected("设备配对端口不合法：\(port)") }
        if let pairCode, !(pairCode.count == 6 && pairCode.allSatisfy { $0.isNumber }) {
            return .rejected("配对码必须是 6 位数字")
        }
        return .ok(.handDevicePair(
            displayName: displayName.isEmpty ? "设备 Hand" : displayName,
            host: h, port: port, pairCode: pairCode,
            fingerprintPrefix: fingerprintPrefix, publicHost: publicHost
        ))
    }

    private static func validateCloudMcpSeat(
        displayName: String,
        roles: [String],
        canDispatch: Bool,
        endpointUrl: String?
    ) -> PairingParseResult {
        let name = displayName.trimmingCharacters(in: .whitespaces)
        if name.isEmpty { return .rejected("云端席位缺少名称（name）") }
        let unknown = roles.filter { !CloudAgent.allRoles.contains($0) }
        if !unknown.isEmpty { return .rejected("云端席位包含未知角色：\(unknown.joined(separator: ","))") }
        if let endpointUrl, !endpointUrl.isEmpty {
            guard let comps = URLComponents(string: endpointUrl),
                  comps.scheme?.lowercased() == "https",
                  let host = comps.host?.lowercased(), !host.isEmpty,
                  host != "localhost", host != "127.0.0.1", host != "::1" else {
                return .rejected("云端席位端点必须是公网 https 地址")
            }
        }
        return .ok(.cloudMcpSeat(displayName: name, roles: roles, canDispatch: canDispatch, endpointUrl: endpointUrl))
    }

    // MARK: - 小工具（org.json opt* 与 java.net.URLEncoder 的等价语义）

    private static func optString(_ json: [String: Any], _ key: String) -> String {
        if let s = json[key] as? String { return s }
        if let n = json[key] as? NSNumber { return n.stringValue }
        return ""
    }

    private static func optInt(_ json: [String: Any], _ key: String, _ fallback: Int) -> Int {
        if let n = json[key] as? NSNumber { return n.intValue }
        if let s = json[key] as? String, let v = Int(s) { return v }
        return fallback
    }

    private static func optBool(_ json: [String: Any], _ key: String, _ fallback: Bool) -> Bool {
        if let b = json[key] as? Bool { return b }
        if let s = json[key] as? String { return s.lowercased() == "true" }
        return fallback
    }

    /// 与 java.net.URLEncoder 一致：字母数字与 .-_* 原样，空格转 +，其余 %XX（UTF-8 大写十六进制）。
    public static func urlEncode(_ value: String) -> String {
        var out = ""
        for byte in value.utf8 {
            // Only ASCII bytes may pass through or become '+';
            // every byte of a multi-byte UTF-8 sequence is %XX
            // (a raw byte like 0xE6 is not the letter it resembles
            // in Latin-1 — passing it through would corrupt the text).
            if byte < 0x80 {
                let c = Character(UnicodeScalar(byte))
                if c.isLetter || c.isNumber || c == "." || c == "-" || c == "*" || c == "_" {
                    out.append(c)
                    continue
                }
                if byte == 0x20 {
                    out.append("+")
                    continue
                }
            }
            out += String(format: "%%%02X", byte)
        }
        return out
    }

    /// 与安卓 URLDecoder.decode(..., UTF-8) 一致：+ 转空格，%XX 按 UTF-8 解码；坏序列原样保留。
    public static func urlDecode(_ value: String) -> String {
        var bytes: [UInt8] = []
        let chars = Array(value)
        var i = 0
        while i < chars.count {
            let c = chars[i]
            if c == "+" {
                bytes.append(0x20)
                i += 1
            } else if c == "%", i + 2 < chars.count,
                      let hi = chars[i + 1].hexDigitValue, let lo = chars[i + 2].hexDigitValue {
                bytes.append(UInt8(hi * 16 + lo))
                i += 3
            } else {
                bytes.append(contentsOf: String(c).utf8)
                i += 1
            }
        }
        return String(decoding: bytes, as: UTF8.self)
    }
}
