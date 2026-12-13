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

    public init(
        id: String = UUID().uuidString,
        conversationId: String,
        role: String,
        content: String,
        source: String = "ios_user",
        createdAtEpochSeconds: Int64 = Int64(Date().timeIntervalSince1970),
        taskId: String? = nil,
        toolCalls: [ChatToolCall] = [],
        toolCallId: String? = nil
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
/// 经 V5 接口读取/补丁持续 IncompleteRead，先落此小文件保证可编译；
/// Flagship 批次落地时勿重复定义。
public enum ChannelManagementRules {
    public static func canDeleteChannel(myRole: String?) -> Bool { myRole == "owner" }
    public static func archiveLabel(isArchived: Bool, isDM: Bool) -> String {
        if isArchived { return "移出归档" }
        return isDM ? "归档私聊" : "归档频道"
    }
}
/// 单聊中间区呈现规则（2026-12-13，GPT 网页版呈现对齐）：只改中间
/// 消息区的呈现口径，不动顶栏/输入区/频道。一条用户消息只对应一轮
/// 回复（同 taskId 同内容的重复回复只留一条，不重复出卡）；过程收成
/// 一行「已处理 Ns ›」折叠；状态只做行内中文标签，内部字段
/// （working / 优先级 P 等）永不外露，未知状态宁可不显示也不露原值；
/// 交付成果以回复末尾文件芯片呈现（正文提及的文件名去重提取）。
/// 安卓对应实现：DmMiddlePresentation.kt + ChatTurnView。
public enum DmMiddlePresentation {
    /// 内部任务状态 → 行内标签。未知/空状态返回 nil（不外露原值）。
    public static func statusLabel(state: String?, isPaused: Bool = false) -> String? {
        if isPaused { return "已暂停" }
        switch (state ?? "").lowercased() {
        case "queued", "pending", "waiting": return "等待中"
        case "working", "running", "claimed", "in_progress": return "进行中"
        case "completed", "complete", "done", "succeeded": return "已完成"
        case "failed", "error": return "失败"
        case "cancelled", "canceled", "stopped": return "已停止"
        case "paused": return "已暂停"
        default: return nil
        }
    }

    /// 过程折叠行文案：「已处理 Ns ›」（满分钟写 Mm Ss）。负数/未知不显示。
    public static func processLabel(elapsedSeconds: Int64?) -> String? {
        guard let elapsedSeconds, elapsedSeconds >= 0 else { return nil }
        if elapsedSeconds < 60 { return "已处理 \(elapsedSeconds)s ›" }
        return "已处理 \(elapsedSeconds / 60)m \(elapsedSeconds % 60)s ›"
    }

    /// 本轮耗时：用户消息 → 回复消息的时间差（秒）；倒挂/缺失返回 nil。
    public static func elapsedSeconds(userAt: Int64?, replyAt: Int64) -> Int64? {
        guard let userAt, replyAt >= userAt else { return nil }
        return replyAt - userAt
    }

    /// 展开过程折叠后看到的步骤：只写真实状态，不编造工具步骤。
    public static func processSteps(state: String?, isPaused: Bool = false) -> [String] {
        switch statusLabel(state: state, isPaused: isPaused) {
        case "已完成": return ["已发送", "对方已回复"]
        case "进行中": return ["已发送", "正在处理"]
        case "等待中": return ["已发送", "等待处理"]
        case "已暂停": return ["已发送", "已暂停"]
        case "已停止": return ["已发送", "已停止"]
        case "失败": return ["已发送", "处理失败"]
        default: return ["已发送"]
        }
    }

    /// 一问一答去重：同 taskId 且内容相同的后续回复丢弃；无 user 消息
    /// 相隔的连续同内容回复也只留一条。去重按轮次清理：新 user 轮次
    /// 重置 seen 集合，跨轮（中间有 user）的相同回复保留——同 taskId
    /// 跨轮相同回复也不丢。
    public static func deduplicated(_ messages: [ConversationMessage]) -> [ConversationMessage] {
        var seenTaskReply: Set<String> = []
        var lastKeptReply: String? = nil
        var out: [ConversationMessage] = []
        for message in messages {
            if message.role == "user" {
                seenTaskReply.removeAll()
                lastKeptReply = nil
                out.append(message)
                continue
            }
            let body = message.content.trimmingCharacters(in: .whitespacesAndNewlines)
            if message.role == "assistant", !body.isEmpty {
                if let taskId = message.taskId, !taskId.isEmpty {
                    let key = taskId + "\u{1}" + body
                    if seenTaskReply.contains(key) { continue }
                    seenTaskReply.insert(key)
                } else if body == lastKeptReply {
                    continue
                }
                lastKeptReply = body
            }
            out.append(message)
        }
        return out
    }

    /// 回复正文里提及的交付文件名（芯片）：已知扩展名、去重、保序、上限 6。
    public static func fileChips(in content: String) -> [String] {
        let pattern = "[A-Za-z0-9_\\-一-鿿]+(?:\\.[A-Za-z0-9]+)?\\.(?:pdf|docx?|xlsx?|pptx?|md|txt|csv|json|zip|png|jpe?g|gif|webp|mp3|mp4|swift|kt|py|js|ts|html|css)\\b"
        guard let regex = try? NSRegularExpression(pattern: pattern, options: [.caseInsensitive]) else {
            return []
        }
        let range = NSRange(content.startIndex..., in: content)
        var seen: Set<String> = []
        var chips: [String] = []
        for match in regex.matches(in: content, range: range) {
            guard let r = Range(match.range, in: content) else { continue }
            let name = String(content[r])
            let key = name.lowercased()
            if seen.contains(key) { continue }
            seen.insert(key)
            chips.append(name)
            if chips.count >= 6 { break }
        }
        return chips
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
    @discardableResult
    func deleteConversation(id: String) throws -> Bool
    /// 270 默认会话清空记录：只删消息，保留会话本体。
    func clearMessages(conversationId: String) throws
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
            toolCallId TEXT
        )
        """)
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
            toolCallId: row["toolCallId"]?.textValue)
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
            (id, conversationId, role, content, source, createdAtEpochSeconds, taskId, toolCallsJson, toolCallId)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            [.text(message.id), .text(message.conversationId), .text(message.role),
             .text(message.content), .text(message.source), .int(message.createdAtEpochSeconds),
             message.taskId.map(SQLiteValue.text) ?? .null, .text(toolCallsJson),
             message.toolCallId.map(SQLiteValue.text) ?? .null])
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
