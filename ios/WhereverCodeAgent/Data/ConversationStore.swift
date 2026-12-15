import Foundation

/// Multi-turn conversation history, ported from the Android
/// baseline (`brain/ConversationStore.kt` + `ConversationDatabase.kt`
/// on main @4496658e). History belongs to the conversation, not to
/// the brain: switching brains only changes `brainId`.
///
/// Storage shape (same as Android's Room tables in the shared
/// wherevercode-tasks.db):
/// - conversations(id, brainId, title, createdAtEpochSeconds)
/// - conversation_messages(id, conversationId, role, content,
///   source, createdAtEpochSeconds, taskId, toolCallsJson, toolCallId)
/// `toolCallsJson` is a JSON array string; a corrupt cell decodes to
/// an empty list and never breaks reads. Ordering is by
/// createdAtEpochSeconds with rowid as the tiebreak.

public struct ChatToolCall: Equatable, Codable, Identifiable, Sendable {
    public var id: String
    public var name: String
    public var argumentsJson: String

    public init(id: String, name: String, argumentsJson: String) {
        self.id = id
        self.name = name
        self.argumentsJson = argumentsJson
    }
}

public struct Conversation: Equatable, Codable, Identifiable, Sendable {
    public var id: String
    public var brainId: String?
    public var title: String
    public var createdAtEpochSeconds: Int64

    public init(id: String, brainId: String?, title: String, createdAtEpochSeconds: Int64) {
        self.id = id
        self.brainId = brainId
        self.title = title
        self.createdAtEpochSeconds = createdAtEpochSeconds
    }
}

public struct ConversationMessage: Equatable, Codable, Identifiable, Sendable {
    public static let roles: Set<String> = ["user", "assistant", "tool", "system"]

    public var id: String
    public var conversationId: String
    /// One of user / assistant / tool / system.
    public var role: String
    public var content: String
    /// The real origin of the message (model id or Agent id), so the
    /// UI can always label where a bubble came from.
    public var source: String
    public var createdAtEpochSeconds: Int64
    /// Task this message belongs to, when part of a task discussion.
    public var taskId: String?
    /// Structured tool calls requested by an assistant message.
    public var toolCalls: [ChatToolCall]
    /// For a tool message: the call it answers.
    public var toolCallId: String?
    /// ACP thought/reasoning, folded in UI; never part of `content`.
    public var thought: String

    public init(
        id: String = UUID().uuidString,
        conversationId: String,
        role: String,
        content: String,
        source: String = "ios_user",
        createdAtEpochSeconds: Int64 = Int64(Date().timeIntervalSince1970),
        taskId: String? = nil,
        toolCalls: [ChatToolCall] = [],
        toolCallId: String? = nil,
        thought: String = ""
    ) {
        self.id = id
        self.conversationId = conversationId
        self.role = role
        self.content = content
        self.source = source
        self.createdAtEpochSeconds = createdAtEpochSeconds
        self.taskId = taskId
        self.toolCalls = toolCalls
        self.toolCallId = toolCallId
        self.thought = thought
    }
}

public enum ConversationStoreError: Error, Equatable {
    case unknownConversation(String)
    case invalidRole(String)
    case duplicateConversation(String)
}

/// 270 默认会话口径：启动恢复的当前会话（chatPrefs.currentSessionId）
/// 为默认会话，只显示「清空记录」、不显示删除；其余会话显示删除。
public enum DefaultConversationRules {
    public static func isDefaultConversation(id: String, defaultId: String?) -> Bool {
        guard let defaultId, !defaultId.isEmpty else { return false }
        return id == defaultId
    }
    public static func destructiveMenuTitle(id: String, defaultId: String?) -> String {
        isDefaultConversation(id: id, defaultId: defaultId) ? "清空记录" : "删除会话"
    }
}

/// 270 频道管理纯规则：删除仅 owner 可见（服务端仍二次校验），
/// 归档文案私聊/频道同口径。供单测断言。
/// 注：原计划放 FlagshipRouteDestinations.swift，因该文件 628586 字节
/// 经 WhereverCode 接口读取/补丁持续 IncompleteRead，先落此小文件保证可编译；
/// Flagship 批次落地时勿重复定义。
public enum ChannelManagementRules {
    public static func canDeleteChannel(myRole: String?) -> Bool { myRole == "owner" }
    public static func archiveLabel(isArchived: Bool, isDM: Bool) -> String {
        if isArchived { return "移出归档" }
        return isDM ? "归档私聊" : "归档频道"
    }
}
// DmMiddlePresentation（折叠/芯片/图标行 + muse4 GPT 呈现与按轮去重）
// 在 DmMiddlePresentation.swift，与 Android DmMiddlePresentation.kt 同口径。

/// 单聊中间区纯规则：内部状态/优先级永不外露，过程只收成一行，
/// 一条用户消息只对应一轮回复（同 task 同正文的重复助手消息去重，
/// 过程折叠只锚定该 task 的最后一条非用户消息，不重复出卡）。
public enum DmMiddleRules {
    public static func statusLabel(state: String?, isPaused: Bool) -> String {
        if isPaused { return "已暂停" }
        switch (state ?? "").lowercased() {
        case "completed", "done", "succeeded", "success": return "已完成"
        case "failed", "error": return "未完成"
        case "cancelled", "canceled": return "已取消"
        case "blocked", "needs_decision", "needs_attention": return "等待处理"
        case "review", "in_review": return "待确认"
        case "queued", "assigned", "pending", "pending_claim": return "排队中"
        default: return "处理中"
        }
    }

    public static func elapsedSeconds(
        createdAt: Int64, startedAt: Int64?, finishedAt: Int64?,
        updatedAt: Int64, now: Int64, isFinished: Bool
    ) -> Int64 {
        let start = (startedAt ?? 0) > 0 ? startedAt! : createdAt
        guard start > 0 else { return 0 }
        let end: Int64
        if let finishedAt, finishedAt > 0 { end = finishedAt }
        else if isFinished { end = max(updatedAt, start) }
        else { end = now }
        return max(0, end - start)
    }

    public static func processLine(elapsedSeconds: Int64) -> String {
        elapsedSeconds <= 0 ? "已处理 <1s" : "已处理 \(elapsedSeconds)s"
    }

    /// 步骤只显示映射后的中文标签，绝不透传事件 note（可能含内部 id/状态词）。
    public static func stepLabel(kind: String, toState: String?) -> String {
        if kind == "created" { return "已收到" }
        switch (toState ?? "").lowercased() {
        case "completed", "done", "succeeded", "success": return "已完成"
        case "failed", "error": return "未完成"
        case "cancelled", "canceled": return "已取消"
        case "blocked", "needs_decision": return "等待处理"
        case "queued", "assigned": return "排队中"
        default: return "开始处理"
        }
    }

    /// 交付成果只在 result 本身是单个文件路径时做文件芯片；正文结论不解析、不伪造芯片。
    public static func deliverableFileName(result: String?) -> String? {
        guard let raw = result?.trimmingCharacters(in: .whitespacesAndNewlines),
              !raw.isEmpty, !raw.contains("\n"), !raw.contains(" ") else { return nil }
        let name = (raw as NSString).lastPathComponent
        guard name.contains("."), !name.hasPrefix("."), name.count <= 120 else { return nil }
        return name
    }

    public static func deduplicated(_ messages: [ConversationMessage]) -> [ConversationMessage] {
        var seenIDs = Set<String>()
        var out: [ConversationMessage] = []
        for message in messages {
            if !seenIDs.insert(message.id).inserted { continue }
            if let last = out.last, last.role != "user", message.role != "user",
               let taskId = message.taskId, last.taskId == taskId,
               last.content == message.content { continue }
            out.append(message)
        }
        return out
    }

    public static func isProcessAnchor(
        _ message: ConversationMessage, in messages: [ConversationMessage]
    ) -> Bool {
        guard message.role != "user", let taskId = message.taskId else { return false }
        return messages.last(where: { $0.role != "user" && $0.taskId == taskId })?.id == message.id
    }
}


public protocol ConversationStore {
    func createConversation(brainId: String?, title: String) throws -> Conversation
    func getConversation(id: String) throws -> Conversation?
    /// Get by id, creating under that same id when missing — the
    /// caller-supplied id is reused, never replaced (the chat UI
    /// owns the session id; the engine must not mint a fresh row
    /// per turn).
    func getOrCreateConversation(id: String, brainId: String?, title: String) throws -> Conversation
    func listConversations() throws -> [Conversation]
    func updateConversationBrain(id: String, brainId: String?) throws
    func updateConversationTitle(id: String, title: String) throws
    @discardableResult
    func deleteConversation(id: String) throws -> Bool
    /// 270 默认会话清空记录：只删消息，保留会话本体。
    func clearMessages(conversationId: String) throws
    /// 清空记录并把标题重置（如「新对话」）：两步必须原子，
    /// 不许出现标题已重置但消息还在（或反之）的假清空。
    /// 会话不存在返回 false，存储失败抛错——调用方不得假成功。
    @discardableResult
    func clearConversation(id: String, title: String) throws -> Bool
    @discardableResult
    func addMessage(_ message: ConversationMessage) throws -> ConversationMessage
    /// All messages in insertion order; with a limit, the last N.
    func listMessages(conversationId: String, limit: Int?) throws -> [ConversationMessage]
    /// All messages bound to a task, across conversations.
    func listMessagesForTask(taskId: String) throws -> [ConversationMessage]
}

extension ConversationStore {
    public func listMessages(conversationId: String) throws -> [ConversationMessage] {
        try listMessages(conversationId: conversationId, limit: nil)
    }

    public func appendMessage(_ message: ConversationMessage) throws {
        _ = try addMessage(message)
    }

    // No default clearConversation: the contract is atomic, so
    // every conformer must implement it in one transaction/lock
    // (SQLiteConversationStore: db.transaction;
    // InMemoryConversationStore: single lock). A two-step default
    // could leave title reset with messages intact on failure.
}

/// In-memory implementation with the same contract (Android ships
/// both; this one backs previews and fast tests).
public final class InMemoryConversationStore: ConversationStore {
    private var conversations: [String: Conversation] = [:]
    private var messages: [String: [ConversationMessage]] = [:]
    private let lock = NSLock()

    public init() {}

    public func createConversation(brainId: String?, title: String) throws -> Conversation {
        let conversation = Conversation(
            id: UUID().uuidString, brainId: brainId, title: title,
            createdAtEpochSeconds: Int64(Date().timeIntervalSince1970))
        lock.lock(); defer { lock.unlock() }
        conversations[conversation.id] = conversation
        messages[conversation.id] = []
        return conversation
    }

    public func getConversation(id: String) throws -> Conversation? {
        lock.lock(); defer { lock.unlock() }
        return conversations[id]
    }

    public func getOrCreateConversation(id: String, brainId: String?, title: String) throws -> Conversation {
        lock.lock(); defer { lock.unlock() }
        if let existing = conversations[id] { return existing }
        let conversation = Conversation(
            id: id, brainId: brainId, title: title,
            createdAtEpochSeconds: Int64(Date().timeIntervalSince1970))
        conversations[id] = conversation
        messages[id] = []
        return conversation
    }

    public func listConversations() throws -> [Conversation] {
        lock.lock(); defer { lock.unlock() }
        return conversations.values.sorted { $0.createdAtEpochSeconds > $1.createdAtEpochSeconds }
    }

    public func updateConversationBrain(id: String, brainId: String?) throws {
        lock.lock(); defer { lock.unlock() }
        conversations[id]?.brainId = brainId
    }

    public func updateConversationTitle(id: String, title: String) throws {
        lock.lock(); defer { lock.unlock() }
        conversations[id]?.title = title
    }

    @discardableResult
    public func deleteConversation(id: String) throws -> Bool {
        lock.lock(); defer { lock.unlock() }
        messages.removeValue(forKey: id)
        return conversations.removeValue(forKey: id) != nil
    }

    public func clearMessages(conversationId: String) throws {
        lock.lock(); defer { lock.unlock() }
        if messages[conversationId] != nil { messages[conversationId] = [] }
    }

    @discardableResult
    public func clearConversation(id: String, title: String) throws -> Bool {
        lock.lock(); defer { lock.unlock() }
        guard conversations[id] != nil else { return false }
        messages[id] = []
        conversations[id]?.title = title
        return true
    }

    @discardableResult
    public func addMessage(_ message: ConversationMessage) throws -> ConversationMessage {
        guard ConversationMessage.roles.contains(message.role) else {
            throw ConversationStoreError.invalidRole(message.role)
        }
        lock.lock(); defer { lock.unlock() }
        guard messages[message.conversationId] != nil else {
            throw ConversationStoreError.unknownConversation(message.conversationId)
        }
        messages[message.conversationId]?.append(message)
        return message
    }

    public func listMessages(conversationId: String, limit: Int?) throws -> [ConversationMessage] {
        lock.lock(); defer { lock.unlock() }
        let list = messages[conversationId] ?? []
        guard let limit else { return list }
        return Array(list.suffix(limit))
    }

    public func listMessagesForTask(taskId: String) throws -> [ConversationMessage] {
        lock.lock(); defer { lock.unlock() }
        return messages.values.flatMap { $0 }.filter { $0.taskId == taskId }
    }
}

/// SQLite-backed store; schema is created by `LocalData`.
public final class SQLiteConversationStore: ConversationStore {
    private let db: SQLiteDatabase

    public init(db: SQLiteDatabase) {
        self.db = db
        try? db.execute("""
        CREATE TABLE IF NOT EXISTS conversations (
            id TEXT PRIMARY KEY,
            brainId TEXT,
            title TEXT NOT NULL,
            createdAtEpochSeconds INTEGER NOT NULL
        )
        """)
        try? db.execute("""
        CREATE TABLE IF NOT EXISTS conversation_messages (
            id TEXT PRIMARY KEY,
            conversationId TEXT NOT NULL,
            role TEXT NOT NULL,
            content TEXT NOT NULL,
            source TEXT NOT NULL,
            createdAtEpochSeconds INTEGER NOT NULL,
            taskId TEXT,
            toolCallsJson TEXT NOT NULL DEFAULT '[]',
            toolCallId TEXT,
            thought TEXT NOT NULL DEFAULT ''
        )
        """)
        // Existing installs: add the thought column (no-op if present).
        try? db.execute("ALTER TABLE conversation_messages ADD COLUMN thought TEXT NOT NULL DEFAULT ''")
    }

    private func conversation(from row: [String: SQLiteValue]) -> Conversation {
        Conversation(
            id: row["id"]?.textValue ?? "",
            brainId: row["brainId"]?.textValue,
            title: row["title"]?.textValue ?? "",
            createdAtEpochSeconds: row["createdAtEpochSeconds"]?.intValue ?? 0)
    }

    private func message(from row: [String: SQLiteValue]) -> ConversationMessage {
        let toolCalls: [ChatToolCall]
        if let json = row["toolCallsJson"]?.textValue,
           let data = json.data(using: .utf8),
           let decoded = try? JSONDecoder().decode([ChatToolCall].self, from: data) {
            toolCalls = decoded
        } else {
            toolCalls = []
        }
        return ConversationMessage(
            id: row["id"]?.textValue ?? "",
            conversationId: row["conversationId"]?.textValue ?? "",
            role: row["role"]?.textValue ?? "",
            content: row["content"]?.textValue ?? "",
            source: row["source"]?.textValue ?? "",
            createdAtEpochSeconds: row["createdAtEpochSeconds"]?.intValue ?? 0,
            taskId: row["taskId"]?.textValue,
            toolCalls: toolCalls,
            toolCallId: row["toolCallId"]?.textValue,
            thought: row["thought"]?.textValue ?? "")
    }

    public func createConversation(brainId: String?, title: String) throws -> Conversation {
        let conversation = Conversation(
            id: UUID().uuidString, brainId: brainId, title: title,
            createdAtEpochSeconds: Int64(Date().timeIntervalSince1970))
        try insert(conversation)
        return conversation
    }

    private func insert(_ conversation: Conversation) throws {
        do {
            try db.execute(
                "INSERT INTO conversations (id, brainId, title, createdAtEpochSeconds) VALUES (?, ?, ?, ?)",
                [.text(conversation.id),
                 conversation.brainId.map(SQLiteValue.text) ?? .null,
                 .text(conversation.title),
                 .int(conversation.createdAtEpochSeconds)])
        } catch {
            throw ConversationStoreError.duplicateConversation(conversation.id)
        }
    }

    public func getConversation(id: String) throws -> Conversation? {
        try db.query("SELECT * FROM conversations WHERE id = ?", [.text(id)]).first.map(conversation(from:))
    }

    public func getOrCreateConversation(id: String, brainId: String?, title: String) throws -> Conversation {
        if let existing = try getConversation(id: id) { return existing }
        let conversation = Conversation(
            id: id, brainId: brainId, title: title,
            createdAtEpochSeconds: Int64(Date().timeIntervalSince1970))
        do {
            try insert(conversation)
        } catch {
            // Lost the insert race with the same id: return the row
            // that won instead of failing the turn.
            if let raced = try getConversation(id: id) { return raced }
            throw error
        }
        return conversation
    }

    public func listConversations() throws -> [Conversation] {
        try db.query(
            "SELECT * FROM conversations ORDER BY createdAtEpochSeconds DESC, rowid ASC"
        ).map(conversation(from:))
    }

    public func updateConversationBrain(id: String, brainId: String?) throws {
        try db.execute(
            "UPDATE conversations SET brainId = ? WHERE id = ?",
            [brainId.map(SQLiteValue.text) ?? .null, .text(id)])
    }

    public func updateConversationTitle(id: String, title: String) throws {
        try db.execute(
            "UPDATE conversations SET title = ? WHERE id = ?",
            [.text(title), .text(id)])
    }

    @discardableResult
    public func deleteConversation(id: String) throws -> Bool {
        try db.transaction {
            try db.execute("DELETE FROM conversation_messages WHERE conversationId = ?", [.text(id)])
            let before = try db.query("SELECT COUNT(*) AS c FROM conversations WHERE id = ?", [.text(id)])
            try db.execute("DELETE FROM conversations WHERE id = ?", [.text(id)])
            return (before.first?["c"]?.intValue ?? 0) > 0
        }
    }

    public func clearMessages(conversationId: String) throws {
        try db.execute("DELETE FROM conversation_messages WHERE conversationId = ?", [.text(conversationId)])
    }

    @discardableResult
    public func clearConversation(id: String, title: String) throws -> Bool {
        try db.transaction {
            let before = try db.query("SELECT COUNT(*) AS c FROM conversations WHERE id = ?", [.text(id)])
            guard (before.first?["c"]?.intValue ?? 0) > 0 else { return false }
            try db.execute("DELETE FROM conversation_messages WHERE conversationId = ?", [.text(id)])
            try db.execute("UPDATE conversations SET title = ? WHERE id = ?", [.text(title), .text(id)])
            return true
        }
    }

    @discardableResult
    public func addMessage(_ message: ConversationMessage) throws -> ConversationMessage {
        guard ConversationMessage.roles.contains(message.role) else {
            throw ConversationStoreError.invalidRole(message.role)
        }
        guard try getConversation(id: message.conversationId) != nil else {
            throw ConversationStoreError.unknownConversation(message.conversationId)
        }
        let toolCallsJson: String
        if let data = try? JSONEncoder().encode(message.toolCalls),
           let json = String(data: data, encoding: .utf8) {
            toolCallsJson = json
        } else {
            toolCallsJson = "[]"
        }
        try db.execute(
            """
            INSERT INTO conversation_messages
            (id, conversationId, role, content, source, createdAtEpochSeconds, taskId, toolCallsJson, toolCallId, thought)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            [.text(message.id), .text(message.conversationId), .text(message.role),
             .text(message.content), .text(message.source), .int(message.createdAtEpochSeconds),
             message.taskId.map(SQLiteValue.text) ?? .null, .text(toolCallsJson),
             message.toolCallId.map(SQLiteValue.text) ?? .null, .text(message.thought)])
        return message
    }

    public func listMessages(conversationId: String, limit: Int?) throws -> [ConversationMessage] {
        let rows = try db.query(
            """
            SELECT * FROM conversation_messages WHERE conversationId = ?
            ORDER BY createdAtEpochSeconds ASC, rowid ASC
            """,
            [.text(conversationId)])
        let list = rows.map(message(from:))
        guard let limit else { return list }
        return Array(list.suffix(limit))
    }

    public func listMessagesForTask(taskId: String) throws -> [ConversationMessage] {
        try db.query(
            """
            SELECT * FROM conversation_messages WHERE taskId = ?
            ORDER BY createdAtEpochSeconds ASC, rowid ASC
            """,
            [.text(taskId)]).map(message(from:))
    }
}
