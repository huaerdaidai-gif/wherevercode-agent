import Foundation

/// Key-value persistence over the shared local database — the iOS
/// counterpart of Android's SharedPreferences-backed stores
/// (AgentStore's JSON, ChatHistoryStore's prefs, cursor stores).
public final class KeyValueStore {
    private let db: SQLiteDatabase
    private let rust: RustKVBackend?
    private let rustNamespace: String

    /// 底层库是否落磁盘（false = 内存 fallback，重启即丢）。
    public var isPersistent: Bool { db.isPersistent }

    /// wc-storage 新路径是否已接通（false = 纯旧 SQLite 路径）。
    public var rustStorageActive: Bool { rust != nil }

    public init(db: SQLiteDatabase, rust: RustKVBackend? = nil,
                rustNamespace: String = "kv") {
        self.db = db
        self.rust = rust
        self.rustNamespace = rustNamespace
    }

    private func legacyGet(_ key: String) throws -> String? {
        try db.query("SELECT value FROM kv WHERE key = ?", [.text(key)]).first?["value"]?.textValue
    }

    private func legacySet(_ key: String, _ value: String?) throws {
        if let value {
            try db.execute(
                "INSERT INTO kv (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                [.text(key), .text(value)])
        } else {
            try db.execute("DELETE FROM kv WHERE key = ?", [.text(key)])
        }
    }

    /// 新旧并存读：wc-storage 命中即返回；未命中读旧表并回填
    /// 新路径（旧数据迁移读穿）；原生不可用/键被拒时回退旧表，
    /// 不因新路径失败丢读。
    public func get(_ key: String) throws -> String? {
        if let rust {
            do {
                if let value = try rust.rustGet(namespace: rustNamespace, key: key) {
                    return value
                }
                let legacy = try legacyGet(key)
                if let legacy {
                    try? rust.rustSet(namespace: rustNamespace, key: key, value: legacy)
                }
                return legacy
            } catch {
                return try legacyGet(key)
            }
        }
        return try legacyGet(key)
    }

    /// 新旧并存写：旧表先落（回退与对照、原子语义不变），再双写
    /// wc-storage；新路径失败不回滚旧表、不报假失败，下次读走
    /// 旧表回填。旧表写失败照旧抛错。
    public func set(_ key: String, _ value: String?) throws {
        try legacySet(key, value)
        if let rust {
            try? rust.rustSet(namespace: rustNamespace, key: key, value: value)
        }
    }

    /// 原子批量写：全部条目包在同一个 SQLite transaction 里，
    /// 任一写失败整体 rollback，不留下部分更新（个人资料
    /// nickname/email 双字段保存依赖此保证；第二写失败回滚
    /// 由 DataLayerTests 触发器注入用例覆盖）。
    public func setAtomically(_ entries: [(key: String, value: String?)]) throws {
        try db.transaction {
            for entry in entries {
                try legacySet(entry.key, entry.value)
            }
        }
        // 旧表事务提交后双写新路径；失败不回滚已提交事务，
        // 读路径会从旧表回填。
        if let rust {
            for entry in entries {
                try? rust.rustSet(
                    namespace: rustNamespace, key: entry.key, value: entry.value)
            }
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
/// 个人资料（设置 T1）：昵称/邮箱的专属持久化，与安卓
/// SharedPreferences 的 profile_nickname/profile_email 同义，
/// iOS 落共享 SQLite 的 kv 表（重启保留）。读写均 throws：
/// 保存失败必须由页面显错，绝不假成功。
public struct UserProfile: Equatable, Sendable {
    public var nickname: String
    public var email: String
    public init(nickname: String = "", email: String = "") {
        self.nickname = nickname
        self.email = email
    }
}

public enum ProfileStoreError: Error, Equatable, CustomStringConvertible {
    /// 存储落在内存 fallback（磁盘打开/初始化失败），保存不会跨重启。
    case nonPersistentStorage

    public var description: String {
        switch self {
        case .nonPersistentStorage:
            return "本地存储不可持久化（磁盘数据库打开失败，已回退内存），个人资料未落盘"
        }
    }
}

public final class ProfileStore {
    private let kv: KeyValueStore
    static let nicknameKey = "profile.nickname"
    static let emailKey = "profile.email"

    public init(kv: KeyValueStore) {
        self.kv = kv
    }

    /// 非持久存储（内存 fallback）一律拒绝：读到的不是重启后
    /// 还在的资料，写进去重启即丢，均不得报成功。
    private func requirePersistent() throws {
        guard kv.isPersistent else { throw ProfileStoreError.nonPersistentStorage }
    }

    /// 未保存过返回空资料（页面显示占位，不再硬编码假值）。
    public func load() throws -> UserProfile {
        try requirePersistent()
        return UserProfile(
            nickname: try kv.get(Self.nicknameKey) ?? "",
            email: try kv.get(Self.emailKey) ?? "")
    }

    /// 去首尾空白后落盘；双字段同一 transaction 原子写入，
    /// 任一写入失败整体 rollback 并抛错，调用方不得报已保存，
    /// 持久状态也不得留下新昵称+旧邮箱的部分更新。
    public func save(nickname: String, email: String) throws {
        try requirePersistent()
        let name = nickname.trimmingCharacters(in: .whitespacesAndNewlines)
        let mail = email.trimmingCharacters(in: .whitespacesAndNewlines)
        try kv.setAtomically([
            (key: Self.nicknameKey, value: name),
            (key: Self.emailKey, value: mail),
        ])
    }
}
