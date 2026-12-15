import Foundation

/// Key-value persistence over the shared local database — the iOS
/// counterpart of Android's SharedPreferences-backed stores
/// (AgentStore's JSON, ChatHistoryStore's prefs, cursor stores).
public final class KeyValueStore {
    private let db: SQLiteDatabase

    public init(db: SQLiteDatabase) {
        self.db = db
    }

    public func get(_ key: String) throws -> String? {
        try db.query("SELECT value FROM kv WHERE key = ?", [.text(key)]).first?["value"]?.textValue
    }

    public func set(_ key: String, _ value: String?) throws {
        if let value {
            try db.execute(
                "INSERT INTO kv (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                [.text(key), .text(value)])
        } else {
            try db.execute("DELETE FROM kv WHERE key = ?", [.text(key)])
        }
    }

    public func getJSON<T: Decodable>(_ key: String, as type: T.Type) throws -> T? {
        guard let raw = try get(key), let data = raw.data(using: .utf8) else { return nil }
        return try? JSONDecoder().decode(T.self, from: data)
    }

    public func setJSON<T: Encodable>(_ key: String, _ value: T?) throws {
        guard let value else {
            try set(key, nil)
            return
        }
        let data = try JSONEncoder().encode(value)
        try set(key, String(data: data, encoding: .utf8))
    }
}

/// Per-channel read cursor: the last platform message id the App
/// has seen per channel (Android: PlatformReplyCursorStore).
public final class ReplyCursorStore {
    private let kv: KeyValueStore

    public init(kv: KeyValueStore) {
        self.kv = kv
    }

    private func key(channelId: String) -> String { "channelCursor.\(channelId)" }

    public func lastSeenMessageId(channelId: String) throws -> String? {
        try kv.get(key(channelId: channelId))
    }

    public func setLastSeenMessageId(channelId: String, messageId: String?) throws {
        try kv.set(key(channelId: channelId), messageId)
    }
}

/// Chat-UI prefs mirroring Android's `ui/ChatHistoryStore.kt`:
/// current session id, session→project bindings, direct-agent
/// session flags. (The saved-turns payload itself moves to the
/// conversation store; these small bindings stay key-value, as on
/// Android.)
public final class ChatHistoryPrefs {
    private let kv: KeyValueStore

    public init(kv: KeyValueStore) {
        self.kv = kv
    }

    public var currentSessionId: String? {
        get { try? kv.get("chat.currentSessionId") ?? nil }
        set { try? kv.set("chat.currentSessionId", newValue) }
    }

    public func sessionProjects() throws -> [String: String] {
        try kv.getJSON("chat.sessionProjects", as: [String: String].self) ?? [:]
    }

    public func setSessionProjects(_ bindings: [String: String]) throws {
        try kv.setJSON("chat.sessionProjects", bindings)
    }

    /// 统一对话：agentId -> "same"/"independent"。
    public func conversationContinuity() throws -> [String: String] {
        try kv.getJSON("chat.conversationContinuity", as: [String: String].self) ?? [:]
    }

    public func setConversationContinuity(_ modes: [String: String]) throws {
        try kv.setJSON("chat.conversationContinuity", modes)
    }

    /// 通用模型切换（ACP）：agentId -> 已知清单/当前/已选模型。
    public func acpModelChoices() throws -> [String: AcpModelChoice] {
        try kv.getJSON("chat.acpModelChoice", as: [String: AcpModelChoice].self) ?? [:]
    }

    public func setAcpModelChoices(_ choices: [String: AcpModelChoice]) throws {
        try kv.setJSON("chat.acpModelChoice", choices)
    }

    /// hello 学到的 ACP 模型清单合并进持久化选择（保留用户已选）。
    public func noteHelloAcpModels(_ hello: RemoteHello) {
        var choices = (try? acpModelChoices()) ?? [:]
        var changed = false
        for agent in hello.agents {
            if agent.acpModels.isEmpty && agent.selectedModel == nil { continue }
            var next = choices[agent.agentId] ?? AcpModelChoice()
            if !agent.acpModels.isEmpty { next.models = agent.acpModels }
            if let selected = agent.selectedModel { next.currentModel = selected }
            if choices[agent.agentId] != next {
                choices[agent.agentId] = next
                changed = true
            }
        }
        if changed { try? setAcpModelChoices(choices) }
    }
}

/// 通用模型切换的按 Agent 状态（双端同形）。
public struct AcpModelChoice: Codable, Equatable, Sendable {
    public var models: [AcpModelOption]
    public var currentModel: String?
    public var selectedModel: String?
    public init(models: [AcpModelOption] = [], currentModel: String? = nil,
                selectedModel: String? = nil) {
        self.models = models
        self.currentModel = currentModel
        self.selectedModel = selectedModel
    }
}
