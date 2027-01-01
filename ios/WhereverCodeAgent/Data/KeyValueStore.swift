import Foundation

/// Key-value persistence over the shared local database — the iOS
/// counterpart of Android's SharedPreferences-backed stores
/// (AgentStore's JSON, ChatHistoryStore's prefs, cursor stores).
///
/// Degradation state shared by every `KeyValueStore` using the
/// same Rust backend instance (e.g. two `LocalData` stacks on one
/// directory share the per-root backend): a dual-write failure
/// seen by one instance must stop the others serving the stale
/// Rust value too, and their get/set operations serialize on one
/// lock so a read cannot race the failure marking.
private final class RustKVSharedState {
    let operationLock = NSLock()
    /// `namespace + "\0" + key` entries; guarded by `operationLock`.
    var degradedKeys: Set<String> = []

    func isDegraded(namespace: String, key: String) -> Bool {
        degradedKeys.contains(namespace + "\0" + key)
    }

    func markDegraded(namespace: String, key: String) {
        degradedKeys.insert(namespace + "\0" + key)
    }

    func clearDegraded(namespace: String, key: String) {
        degradedKeys.remove(namespace + "\0" + key)
    }
}

private final class RustKVSharedStateRegistry {
    private final class Entry {
        weak var backend: RustKVBackend?
        let state = RustKVSharedState()
        init(backend: RustKVBackend) { self.backend = backend }
    }

    private static let lock = NSLock()
    private static var entries: [ObjectIdentifier: Entry] = [:]

    static func state(for backend: RustKVBackend) -> RustKVSharedState {
        lock.lock()
        defer { lock.unlock() }
        let id = ObjectIdentifier(backend)
        if let entry = entries[id], entry.backend === backend {
            return entry.state
        }
        // No entry, or a dead backend whose identifier was reused:
        // start fresh rather than inheriting stale degradation.
        let entry = Entry(backend: backend)
        entries[id] = entry
        return entry.state
    }
}

public final class KeyValueStore {
    private let db: SQLiteDatabase
    private let rust: RustKVBackend?
    private let rustNamespace: String
    /// Shared with every store on the same Rust backend; nil on
    /// the pure-legacy path. Holds the operation lock serializing
    /// get/set and the degraded-key set: keys whose last Rust
    /// dual-write (or read-through backfill) failed after legacy
    /// SQLite committed. Rust may still hold a stale value (or a
    /// deleted value) for these keys, so it must not be the
    /// primary read path again until a repair write of the legacy
    /// value succeeds.
    private let sharedState: RustKVSharedState?
    private let operationLock: NSLock

    /// 底层库是否落磁盘（false = 内存 fallback，重启即丢）。
    public var isPersistent: Bool { db.isPersistent }

    /// wc-storage 新路径是否已接通（false = 纯旧 SQLite 路径）。
    public var rustStorageActive: Bool { rust != nil }

    public init(db: SQLiteDatabase, rust: RustKVBackend? = nil,
                rustNamespace: String = "kv") {
        self.db = db
        self.rust = rust
        self.rustNamespace = rustNamespace
        let sharedState = rust.map { RustKVSharedStateRegistry.state(for: $0) }
        self.sharedState = sharedState
        self.operationLock = sharedState?.operationLock ?? NSLock()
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

    // MARK: - Persistent pending journal (crash recovery)
    //
    // `degradedKeys` alone is process memory: if the process dies
    // after legacy SQLite commits but before the Rust dual-write
    // lands (or the dual-write fails and the app is then killed),
    // a fresh process would trust the stale Rust value again —
    // update lost, delete resurrected. So every write first
    // records a per-key pending row in the SAME SQLite
    // transaction as the legacy value; the row is deleted only
    // after the Rust write succeeds. A surviving row means
    // "legacy is authoritative for this key until a repair write
    // succeeds", across restarts. Crash before the transaction
    // commits leaves neither legacy nor journal (both stores
    // still hold the old value); crash after the Rust write but
    // before the journal delete just replays an idempotent
    // repair of the same value.
    /// Rollback-safe schema initialization. Journal inserts run
    /// inside the legacy write transaction, so a CREATE TABLE
    /// there can be rolled back together with the value and the
    /// pending row. An in-memory "ensured" flag would survive
    /// that rollback and wrongly skip recreation, leaving every
    /// later journal operation aimed at a missing table. Verify
    /// the table in `sqlite_master` on every journal operation
    /// instead: after a rollback the next operation sees it is
    /// missing and recreates it; once creation has committed,
    /// the check is a plain read with no DDL. Every journal
    /// caller holds `operationLock`.
    private func ensureJournalTable() throws {
        let exists = try !db.query(
            "SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'kv_rust_pending'"
        ).isEmpty
        if exists { return }
        try db.execute(
            """
            CREATE TABLE IF NOT EXISTS kv_rust_pending (
                namespace TEXT NOT NULL,
                key TEXT NOT NULL,
                PRIMARY KEY (namespace, key)
            )
            """)
    }

    /// Run one idempotent journal operation, re-ensuring the
    /// schema and retrying once if it fails (e.g. the table was
    /// rolled back or dropped between the check and the
    /// operation). Insert-or-ignore, delete and contains are
    /// all safe to replay.
    private func journalOperation<T>(_ body: () throws -> T) throws -> T {
        try ensureJournalTable()
        do {
            return try body()
        } catch {
            try ensureJournalTable()
            return try body()
        }
    }

    private func journalInsert(_ key: String) throws {
        try journalOperation {
            try db.execute(
                "INSERT OR IGNORE INTO kv_rust_pending (namespace, key) VALUES (?, ?)",
                [.text(rustNamespace), .text(key)])
        }
    }

    private func journalDelete(_ key: String) throws {
        try journalOperation {
            try db.execute(
                "DELETE FROM kv_rust_pending WHERE namespace = ? AND key = ?",
                [.text(rustNamespace), .text(key)])
        }
    }

    private func journalContains(_ key: String) throws -> Bool {
        try journalOperation {
            try !db.query(
                "SELECT key FROM kv_rust_pending WHERE namespace = ? AND key = ?",
                [.text(rustNamespace), .text(key)]).isEmpty
        }
    }

    /// Degraded = in-memory mark or surviving journal row. A
    /// journal read failure fails closed to legacy-authoritative:
    /// never trust Rust when we cannot prove no write is pending.
    private func isDegraded(_ key: String) -> Bool {
        if sharedState?.isDegraded(namespace: rustNamespace, key: key) == true {
            return true
        }
        return (try? journalContains(key)) ?? true
    }

    /// Mark degraded in memory and persist the journal row
    /// (best effort: the in-memory mark still guards this
    /// process if the journal write itself fails).
    private func markDegraded(_ key: String) {
        sharedState?.markDegraded(namespace: rustNamespace, key: key)
        try? journalInsert(key)
    }

    /// Repair-write the legacy truth to Rust; only a successful
    /// write plus journal delete clears degradation. Caller holds
    /// `operationLock`.
    private func repair(_ key: String, legacy: String?) {
        guard let rust else { return }
        do {
            try rust.rustSet(namespace: rustNamespace, key: key, value: legacy)
            try journalDelete(key)
            sharedState?.clearDegraded(namespace: rustNamespace, key: key)
        } catch {
            markDegraded(key)
        }
    }

    /// 新旧并存读：wc-storage 命中即返回；未命中读旧表并回填
    /// 新路径（旧数据迁移读穿）；原生不可用/键被拒时回退旧表，
    /// 不因新路径失败丢读。
    ///
    /// 一致性降级：某 key 的 Rust 双写/回填曾失败时，该 key 进入
    /// degraded 集，旧表恢复为该 key 的主读路径——Rust 里可能还
    /// 留着更新前的旧值或已删除值，恢复可读后也不能先命中它。
    /// 降级读先取旧表值并尝试修复写回 Rust（删除则修复删除），
    /// 修复成功才解除降级；修复仍失败则继续旧表主读。其他 key
    /// 不受影响，仍走 Rust 主读。
    public func get(_ key: String) throws -> String? {
        operationLock.lock()
        defer { operationLock.unlock() }
        guard let rust else { return try legacyGet(key) }
        if isDegraded(key) {
            // 含重启后 journal 残留：旧表权威，修复成功才解除。
            let legacy = try legacyGet(key)
            repair(key, legacy: legacy)
            return legacy
        }
        do {
            if let value = try rust.rustGet(namespace: rustNamespace, key: key) {
                return value
            }
            let legacy = try legacyGet(key)
            if let legacy {
                // 回填前先落 journal：回填失败/崩溃后该 key 降级，
                // 之后 Rust 出现旧值也不得被主读命中。
                markDegraded(key)
                repair(key, legacy: legacy)
            }
            return legacy
        } catch {
            // Rust 读抛错（暂时性 I/O 等）：它可能仍持有旧值。
            // 必须先标记降级（内存 + 可持久 journal）再读旧表：
            // 若旧表查询同时抛错，本次 get 向调用方抛错，但降级
            // 标记已落下，恢复后仍先走旧表修复、不得再命中
            // Rust 旧值。仅旧表真值取到且修复写回 + journal
            // 删除成功后才解除降级（见 repair）。
            markDegraded(key)
            let legacy = try legacyGet(key)
            repair(key, legacy: legacy)
            return legacy
        }
    }

    /// 双写一个已提交旧表的条目到 Rust：成功解除该 key 的降级，
    /// 失败标记降级（旧表已是真值，Rust 可能过期）。调用方须持
    /// `operationLock`。
    private func dualWrite(_ key: String, _ value: String?) {
        guard let rust else { return }
        do {
            try rust.rustSet(namespace: rustNamespace, key: key, value: value)
            // journal 删除失败同样保持降级：重启后修复重放同值。
            try journalDelete(key)
            sharedState?.clearDegraded(namespace: rustNamespace, key: key)
        } catch {
            markDegraded(key)
        }
    }

    /// 新旧并存写：旧表先落（回退与对照、原子语义不变），再双写
    /// wc-storage；新路径失败不回滚旧表、不报假失败，但该 key
    /// 降级为旧表主读（见 `get`），Rust 过期值不得再被命中，
    /// 直到修复写成功。旧表写失败照旧抛错。
    public func set(_ key: String, _ value: String?) throws {
        operationLock.lock()
        defer { operationLock.unlock() }
        if rust == nil {
            try legacySet(key, value)
            return
        }
        // 旧表值与 pending journal 同事务提交：崩溃窗口内重启
        // 后 journal 仍在，旧表权威（见 journal 说明）。
        try db.transaction {
            try legacySet(key, value)
            try journalInsert(key)
        }
        dualWrite(key, value)
    }

    /// 原子批量写：全部条目包在同一个 SQLite transaction 里，
    /// 任一写失败整体 rollback，不留下部分更新（个人资料
    /// nickname/email 双字段保存依赖此保证；第二写失败回滚
    /// 由 DataLayerTests 触发器注入用例覆盖）。
    public func setAtomically(_ entries: [(key: String, value: String?)]) throws {
        operationLock.lock()
        defer { operationLock.unlock() }
        try db.transaction {
            for entry in entries {
                try legacySet(entry.key, entry.value)
                if rust != nil { try journalInsert(entry.key) }
            }
        }
        // 旧表事务提交后逐条双写新路径；部分失败不回滚已提交
        // 事务，失败的 key 单独降级为旧表主读（见 `get`），
        // 成功的 key 保持 Rust 主读，不整批降级。
        for entry in entries {
            dualWrite(entry.key, entry.value)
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
