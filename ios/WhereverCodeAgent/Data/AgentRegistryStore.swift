import Foundation

/// Agent registry record, mirroring the Android baseline
/// `core/agent/AgentRecord.kt` field for field. Secrets never live
/// in the record: `authRef` / `webhookSecretRef` are reference names
/// only; values live in the credential vault (Keychain), exactly
/// the Android rule.
public enum AgentKind: String, Codable, CaseIterable, Equatable, Sendable {
    case cloud = "CLOUD"
    case device = "DEVICE"
    case localModel = "LOCAL_MODEL"
}

public enum AgentAccess: String, Codable, CaseIterable, Equatable, Sendable {
    case cli = "CLI"
    case app = "APP"
    case connector = "CONNECTOR"
    case webhook = "WEBHOOK"
    case api = "API"
    case manual = "MANUAL"
}

public enum AgentLoginState: String, Codable, CaseIterable, Equatable, Sendable {
    case unknown = "UNKNOWN"
    case loggedIn = "LOGGED_IN"
    case notLoggedIn = "NOT_LOGGED_IN"
}


/// 席位唤醒方式：webhook（签名 POST）或 API（Bearer key POST）。
/// 与 Android SeatWakeMethod 同口径；key/secret 只存 Keychain，
/// 记录里只存引用名。
public enum SeatWakeMethod: String, Codable, CaseIterable, Equatable, Sendable {
    case webhook = "WEBHOOK"
    case api = "API"
}

public enum SeatWakeResult: Equatable, Sendable {
    case ok(httpStatus: Int)
    case failed(String)
}

public enum SeatWakeDispatcher {
    // URL 解析后 host 精确匹配：https 放行，HTTP 仅 localhost/127.0.0.1。
    public static func isAllowedApiUrl(_ raw: String) -> Bool {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let components = URLComponents(string: trimmed),
              let scheme = components.scheme?.lowercased(),
              let host = components.host?.lowercased(), !host.isEmpty,
              components.user == nil, components.password == nil else {
            return false
        }
        if scheme == "https" { return true }
        return scheme == "http" && (host == "localhost" || host == "127.0.0.1")
    }

    public static func payload(seatId: String, taskId: String, title: String) -> [String: String] {
        [
            "event": "task_assigned",
            "source": "wherevercode-app",
            "seat_id": seatId,
            "task_id": taskId,
            "title": title,
            "action": "claim_via_connector",
            "supervisor": "supervision_panel",
        ]
    }

    /// 成功门禁：派单 ok=false 绝不唤醒；ok=true 只唤醒一次。
    public static func dispatchIfAssigned(
        assignedOk: Bool,
        record: AgentRecord,
        taskId: String,
        title: String,
        secret: String?,
        transport: ((URL, [String: String], Data) async throws -> Int)? = nil
    ) async -> SeatWakeResult? {
        guard assignedOk else { return nil }
        return await dispatch(record: record, taskId: taskId, title: title, secret: secret, transport: transport)
    }

    /// 派单叫醒：API 带 Bearer key，webhook 带 HMAC 签名。
    /// 2xx 只证明端点收到叫醒，不证明席位已领单。
    public static func dispatch(
        record: AgentRecord,
        taskId: String,
        title: String,
        secret: String?,
        transport: ((URL, [String: String], Data) async throws -> Int)? = nil
    ) async -> SeatWakeResult {
        let seatId = (record.platformAgentId?.isEmpty == false ? record.platformAgentId! : record.agentId)
        guard !seatId.isEmpty, !taskId.isEmpty else { return .failed("席位或任务为空，未叫醒") }
        let method = record.effectiveWakeMethod
        let urlString: String?
        var headers = ["Content-Type": "application/json"]
        let bodyObject = payload(seatId: seatId, taskId: taskId, title: title)
        guard let body = try? JSONSerialization.data(withJSONObject: bodyObject, options: [.sortedKeys]) else {
            return .failed("叫醒载荷组装失败")
        }
        switch method {
        case .api:
            urlString = record.wakeApiUrl
            guard let urlString, isAllowedApiUrl(urlString) else {
                return .failed("API 唤醒地址须为 https（本机允许 http://127.0.0.1/localhost）")
            }
            guard let secret, !secret.isEmpty else { return .failed("API key 未保存，未叫醒") }
            headers["Authorization"] = "Bearer \(secret)"
        case .webhook:
            urlString = record.webhookUrl
            guard let urlString, urlString.hasPrefix("http://") || urlString.hasPrefix("https://") else {
                return .failed("webhook 地址未填，未叫醒")
            }
            if let secret, !secret.isEmpty {
                for (k, v) in WebhookSigning.signedHeaders(secret: secret, timestamp: Int(Date().timeIntervalSince1970), eventId: taskId, body: body) { headers[k] = v }
            }
        }
        guard let urlString, let url = URL(string: urlString) else { return .failed("唤醒地址无效") }
        do {
            let status: Int
            if let transport {
                status = try await transport(url, headers, body)
            } else {
                var request = URLRequest(url: url)
                request.httpMethod = "POST"
                request.httpBody = body
                for (k, v) in headers { request.setValue(v, forHTTPHeaderField: k) }
                let (_, response) = try await URLSession.shared.data(for: request)
                status = (response as? HTTPURLResponse)?.statusCode ?? 0
            }
            return (200..<300).contains(status) ? .ok(httpStatus: status) : .failed("叫醒端点回 HTTP \(status)")
        } catch {
            return .failed("叫醒请求失败：\(error.localizedDescription)")
        }
    }
}

public struct AgentRecord: Equatable, Codable, Identifiable, Sendable {
    public var id: String { agentId }
    public var agentId: String
    public var displayName: String
    public var kind: AgentKind
    public var access: AgentAccess
    /// Brain kind wire value (e.g. "API_KEY", "MEMBERSHIP"); kept as
    /// a string at the registry layer, as Android serializes it.
    public var brainKind: String
    public var adapterId: String
    public var binary: String?
    public var baseUrl: String?
    public var model: String?
    public var authRef: String?
    public var capabilities: [String] = []
    public var quotaRule: String?
    public var dispatchable: Bool = true
    public var enabled: Bool = true
    public var knownLimits: String?
    public var addHint: String?
    public var loginState: AgentLoginState = .unknown
    public var lastTestedAtEpochSeconds: Int64?
    public var lastTestSummary: String?
    public var memberRole: String?
    public var memberConnectionState: String = "NOT_CONNECTED"
    public var authorizedProjectIds: [String] = []
    public var lastMemberStateUpdatedAtEpochSeconds: Int64?
    // Device-agent fields.
    public var deviceId: String?
    public var deviceFolder: String?
    // Platform-agent fields (the platform connection item).
    public var platformAgentId: String?
    public var platformHost: String?
    public var platformChannelId: String?
    public var webhookUrl: String?
    public var webhookSecretRef: String?
    /// 唤醒方式（老记录缺省 webhook）；API key 只存引用名，值在 Keychain。
    public var wakeMethod: SeatWakeMethod?
    public var wakeApiUrl: String?
    public var wakeApiKeyRef: String?
    public var directGithubRead: Bool = false
    // Cloud-agent fields.
    public var cloudRoles: [String] = []
    public var canDispatch: Bool = true
    public var cloudHomeDeviceId: String?
    public var createdAtEpochSeconds: Int64 = 0
    public var updatedAtEpochSeconds: Int64 = 0

    public var effectiveWakeMethod: SeatWakeMethod { wakeMethod ?? .webhook }

    /// 唤醒配置校验（与 Android AgentRecord.validate 同口径）。
    public func wakeValidationErrors() -> [String] {
        guard effectiveWakeMethod == .api else { return [] }
        var errors: [String] = []
        if let url = wakeApiUrl, SeatWakeDispatcher.isAllowedApiUrl(url) {} else {
            errors.append("API 唤醒地址须为 https（本机允许 http://127.0.0.1/localhost）")
        }
        if (wakeApiKeyRef ?? "").isEmpty {
            errors.append("API 唤醒需要填写 API key（只存本机 Keychain，记录里只存引用名）")
        }
        return errors
    }

    public var isDeviceHost: Bool {
        kind == .device && access == .app && agentId == deviceId
    }

    public init(
        agentId: String,
        displayName: String,
        kind: AgentKind = .cloud,
        access: AgentAccess = .api,
        brainKind: String = "MODEL_API",
        adapterId: String = "model-api-generic",
        baseUrl: String? = nil,
        authRef: String? = nil,
        lastTestSummary: String? = nil,
        memberConnectionState: String = "NOT_CONNECTED",
        deviceId: String? = nil,
        deviceFolder: String? = nil
    ) {
        self.agentId = agentId
        self.displayName = displayName
        self.kind = kind
        self.access = access
        self.brainKind = brainKind
        self.adapterId = adapterId
        self.baseUrl = baseUrl
        self.authRef = authRef
        self.lastTestSummary = lastTestSummary
        self.memberConnectionState = memberConnectionState
        self.deviceId = deviceId
        self.deviceFolder = deviceFolder
    }
}

/// The platform connection item as a registry record — the exact
/// shape Android creates from PlatformAgentForm (adapterId
/// "platform-agent", kind CLOUD, access WEBHOOK).
public extension AgentRecord {
    static let platformAdapterId = "platform-agent"

    static func platformAgent(
        agentId: String,
        displayName: String,
        platformAgentId: String,
        platformHost: String,
        platformChannelId: String? = nil
    ) -> AgentRecord {
        var record = AgentRecord(
            agentId: agentId, displayName: displayName, kind: .cloud,
            access: .webhook, brainKind: "NONE", adapterId: platformAdapterId)
        record.platformAgentId = platformAgentId
        record.platformHost = platformHost
        record.platformChannelId = platformChannelId
        return record
    }
}

/// The web-seat record as a registry agent — a web seat is a real
/// conversation partner （对话走它自己的私聊通道）, so it materializes
/// in the Agent registry under this adapter marker: the conversation
/// partner picker reads only the registry, and the Agent page hides
/// marker rows (the seat keeps its own row there). Synced from the
/// seat lifecycle by WebSeatEngine; never edited by hand.
public extension AgentRecord {
    static let webSeatAdapterId = "web-seat"

    static func webSeat(seatId: String, displayName: String, platformAgentId: String, enabled: Bool) -> AgentRecord {
        var record = AgentRecord(
            agentId: "webseat:\(seatId)", displayName: displayName, kind: .cloud,
            access: .app, brainKind: "WEB_SEAT", adapterId: webSeatAdapterId)
        record.platformAgentId = platformAgentId
        record.dispatchable = false
        record.canDispatch = false
        record.enabled = enabled
        record.capabilities = ["chat"]
        return record
    }

    var isWebSeat: Bool { adapterId == AgentRecord.webSeatAdapterId }
}

/// Registry persistence with the Android AgentStore contract
/// (listAgents / getAgent / saveAgent / deleteAgent). Android
/// persists the whole registry as one JSON list in
/// SharedPreferences; iOS keeps the same shape in the kv table.
public final class AgentRegistryStore {
    private let kv: KeyValueStore
    private let storageKey = "agents.records.v1"

    public var keyStore: BrainKeyStore?
    public var brainConfigStore: BrainConfigStore?
    public var modelConfigStore: ModelConfigStore?

    public init(
        kv: KeyValueStore,
        keyStore: BrainKeyStore? = nil,
        brainConfigStore: BrainConfigStore? = nil,
        modelConfigStore: ModelConfigStore? = nil
    ) {
        self.kv = kv
        self.keyStore = keyStore
        self.brainConfigStore = brainConfigStore
        self.modelConfigStore = modelConfigStore
    }

    public func listAgents() throws -> [AgentRecord] {
        try kv.getJSON(storageKey, as: [AgentRecord].self) ?? []
    }

    private let deletedDevicesKey = "devices.deleted.v1"

    public func markDeviceDeleted(deviceId: String) throws {
        var deleted = (try? kv.getJSON(deletedDevicesKey, as: [String].self)) ?? []
        if !deleted.contains(deviceId) {
            deleted.append(deviceId)
            try kv.setJSON(deletedDevicesKey, deleted)
        }
    }

    public func isDeviceDeleted(deviceId: String) -> Bool {
        let deleted = (try? kv.getJSON(deletedDevicesKey, as: [String].self)) ?? []
        return deleted.contains(deviceId)
    }

    public func unmarkDeviceDeleted(deviceId: String) throws {
        var deleted = (try? kv.getJSON(deletedDevicesKey, as: [String].self)) ?? []
        deleted.removeAll { $0 == deviceId }
        try kv.setJSON(deletedDevicesKey, deleted)
    }

    public func deletedDeviceIds() -> [String] {
        (try? kv.getJSON(deletedDevicesKey, as: [String].self)) ?? []
    }

    public func getAgent(agentId: String) throws -> AgentRecord? {
        try listAgents().first { $0.agentId == agentId }
    }

    public func saveAgent(_ record: AgentRecord) throws {
        var record = record
        let timestamp = Int64(Date().timeIntervalSince1970)
        if record.createdAtEpochSeconds == 0 { record.createdAtEpochSeconds = timestamp }
        record.updatedAtEpochSeconds = timestamp
        if record.kind == .device {
            let devId = record.deviceId ?? record.agentId
            try? unmarkDeviceDeleted(deviceId: devId)
        }
        var agents = try listAgents()
        if let index = agents.firstIndex(where: { $0.agentId == record.agentId }) {
            agents[index] = record
        } else {
            agents.append(record)
        }
        try kv.setJSON(storageKey, agents)
    }

    public func deleteAgent(agentId: String) throws {
        let target = try? getAgent(agentId: agentId)
        var agents = try listAgents()
        agents.removeAll { $0.agentId == agentId }
        try kv.setJSON(storageKey, agents)

        if let authRef = target?.authRef, let keyStore = self.keyStore {
            // 密钥引用计数：仅当剩余 Agent 记录、brainStore、modelStore 三处均不再引用该 authRef 时，才清理 Keychain 密钥；任一处仍引用则保留
            let otherAgentRefs = agents.contains { $0.authRef == authRef }
            let brainRefs = brainConfigStore?.listConfigs().contains { $0.authRef == authRef } ?? false
            let modelRefs = modelConfigStore?.listConfigs().contains { $0.authRef == authRef } ?? false

            if !otherAgentRefs && !brainRefs && !modelRefs {
                keyStore.deleteSecret(authRef: authRef)
            }
        }
    }

    /// 安全删除指定设备并写入墓碑（保证重启与局域网探测绝不复活）；
    /// 严格遵循核心原则：删除设备绝不连带删除任何云端/自定义 Agent 或模型！
    /// 仅清理该设备宿主记录并清理配对公钥，名下 AgentRecord 一字不改（展示态派生不落盘）。
    public func deleteDeviceCascade(deviceId: String) throws {
        try markDeviceDeleted(deviceId: deviceId)
        HandIdentityManager.deleteDeviceCredentials(deviceId: deviceId)
        var agents = try listAgents()
        agents.removeAll { $0.agentId == deviceId }
        try kv.setJSON(storageKey, agents)
    }

    /// 安全迁移历史设备记录：
    /// 1. 墓碑拦截：已删除设备绝对不复活；
    /// 2. 稳定身份规范化：补全缺失的 deviceId 字段；
    /// 3. 识别历史演示模板设备并清晰标注，绝不盲目按设备名称猜测合并；
    /// 4. 严格保护云端 Agent、本地模型、设备上的子 Agent 不受任何影响。
    ///
    /// 本迁移只处理「设备宿主记录」（kind == .device 且 access == .app，
    /// 且不是 `<deviceId>:<agentId>` 形式的子 Agent），绝不回填或改写
    /// access == .cli 的设备子 Agent。
    public func migrateLegacyDeviceRecords() throws {
        let deleted = deletedDeviceIds()
        var agents = try listAgents()

        // 宿主形状：配对产生的设备记录（.app 接入），排除设备上的子 Agent（.cli）。
        func isHostShape(_ ag: AgentRecord) -> Bool {
            ag.kind == .device && ag.access == .app && !ag.agentId.contains(":")
        }

        var modified = false

        // 1. 稳定身份回填：先规范宿主形状的 deviceId，供后续墓碑判定使用。
        for i in agents.indices where isHostShape(agents[i]) {
            if agents[i].deviceId == nil || agents[i].deviceId?.isEmpty == true {
                agents[i].deviceId = agents[i].agentId
                modified = true
            }
        }

        // 2. 墓碑拦截：只删已删除设备的宿主记录。
        if !deleted.isEmpty {
            let before = agents.count
            agents.removeAll { ag in
                guard ag.isDeviceHost else { return false }
                return deleted.contains(ag.agentId)
            }
            if agents.count != before { modified = true }
        }

        // 3. 概念分离硬规则：agy 是 Agent，不得登记为一台设备。
        let beforeAgy = agents.count
        agents.removeAll { ag in
            ag.isDeviceHost &&
            (ag.agentId.lowercased() == "agy" || ag.displayName.lowercased() == "agy")
        }
        if agents.count != beforeAgy { modified = true }

        // 4. 历史模板设备诚实状态标注：只标注宿主记录。
        for i in agents.indices where agents[i].isDeviceHost {
            let aid = agents[i].agentId
            let isPrototype = aid == "device-mac-workstation" || aid == "device-redmi-k70" || aid == "device-xiaomi-12" || aid == "device-iphone-local"
            if isPrototype && agents[i].authRef == nil && agents[i].memberConnectionState == "NOT_CONNECTED" {
                if agents[i].lastTestSummary == nil || agents[i].lastTestSummary == "本地登记 · 未验证在线" {
                    agents[i].lastTestSummary = "演示模板设备 · 点击可配置真实地址或删除"
                    modified = true
                }
            }
        }
        if modified {
            try kv.setJSON(storageKey, agents)
        }
    }

    /// The Agent switch (Android AgentToggle): takes effect
    /// immediately, no restart.
    public func setEnabled(agentId: String, enabled: Bool) throws {
        guard var record = try getAgent(agentId: agentId) else { return }
        record.enabled = enabled
        try saveAgent(record)
    }

    /// The first platform-agent record, if any — the platform
    /// connection item the channel and platform tasks hang off
    /// (Android reads it exactly this way).
    public func platformAgent() throws -> AgentRecord? {
        try listAgents().first { $0.adapterId == AgentRecord.platformAdapterId }
    }

    /// 开源纯净模式：彻底清空所有预存、缓存或残留的 Agent 与设备数据
    public func clearAllAgents() throws {
        try kv.setJSON(storageKey, [AgentRecord]())
        try kv.setJSON(deletedDevicesKey, [String]())
    }
}
