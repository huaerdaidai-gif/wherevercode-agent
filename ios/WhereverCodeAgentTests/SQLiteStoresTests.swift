import XCTest
@testable import WhereverCodeAgent

final class SQLiteStoresTests: XCTestCase {
    func testConversationAndTaskStorePersistence() throws {
        let db = try SQLiteDatabase(path: ":memory:")
        let convStore = try SQLiteConversationStore(db: db)
        let taskStore = try LocalTaskStore(db: db)

        let conv = try convStore.createConversation(brainId: "deepseek", title: "测试会话")
        try convStore.appendMessage(ConversationMessage(conversationId: conv.id, role: "user", content: "你好"))
        let msgs = try convStore.listMessages(conversationId: conv.id)
        XCTAssertEqual(msgs.count, 1)
        XCTAssertEqual(msgs.first?.content, "你好")

        let created = try taskStore.createTask(LocalTask(title: "验证 iOS 70 屏装配", state: "queued"))
        let working = try taskStore.transition(taskId: created.taskId, to: "working", note: "开始执行")
        XCTAssertEqual(working.state, "working")
        let events = try taskStore.listEvents(taskId: created.taskId)
        XCTAssertEqual(events.count, 2)
    }

    func testConversationDeletionCascade() throws {
        let db = try SQLiteDatabase(path: ":memory:")
        let convStore = try SQLiteConversationStore(db: db)

        let conv = try convStore.createConversation(brainId: "deepseek", title: "待删除会话")
        try convStore.appendMessage(ConversationMessage(conversationId: conv.id, role: "user", content: "消息1"))
        try convStore.appendMessage(ConversationMessage(conversationId: conv.id, role: "assistant", content: "消息2"))
        XCTAssertEqual(try convStore.listMessages(conversationId: conv.id).count, 2)
        XCTAssertEqual(try convStore.listConversations().count, 1)

        let deleted = try convStore.deleteConversation(id: conv.id)
        XCTAssertTrue(deleted)
        XCTAssertEqual(try convStore.listConversations().count, 0)
        XCTAssertEqual(try convStore.listMessages(conversationId: conv.id).count, 0)
    }

    func testAssistantThoughtRoundTripsSeparateFromContent() throws {
        let db = try SQLiteDatabase(path: ":memory:")
        let convStore = try SQLiteConversationStore(db: db)
        let conv = try convStore.createConversation(brainId: "opencode", title: "思考折叠")
        try convStore.appendMessage(ConversationMessage(
            conversationId: conv.id, role: "assistant", content: "在。",
            thought: "thinking aloud"))
        let msgs = try convStore.listMessages(conversationId: conv.id)
        XCTAssertEqual(msgs.first?.content, "在。")
        XCTAssertEqual(msgs.first?.thought, "thinking aloud")
    }

    func testLegacySchemaWithoutThoughtColumnUpgrades() throws {
        let db = try SQLiteDatabase(path: ":memory:")
        // 旧版 schema：conversation_messages 无 thought 列，含一条旧消息。
        try db.execute("""
        CREATE TABLE conversations (
            id TEXT PRIMARY KEY, brainId TEXT, title TEXT NOT NULL,
            createdAtEpochSeconds INTEGER NOT NULL)
        """)
        try db.execute("""
        CREATE TABLE conversation_messages (
            id TEXT PRIMARY KEY, conversationId TEXT NOT NULL, role TEXT NOT NULL,
            content TEXT NOT NULL, source TEXT NOT NULL,
            createdAtEpochSeconds INTEGER NOT NULL, taskId TEXT,
            toolCallsJson TEXT NOT NULL DEFAULT '[]', toolCallId TEXT)
        """)
        try db.execute(
            "INSERT INTO conversations (id, brainId, title, createdAtEpochSeconds) VALUES (?, ?, ?, ?)",
            [.text("c1"), .text("opencode"), .text("旧会话"), .int(1)])
        try db.execute(
            "INSERT INTO conversation_messages (id, conversationId, role, content, source, createdAtEpochSeconds, taskId, toolCallsJson, toolCallId) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            [.text("m1"), .text("c1"), .text("assistant"), .text("旧回复"), .text("chat"),
             .int(2), .null, .text("[]"), .null])
        // 打开 store 触发 ALTER 迁移。
        let convStore = try SQLiteConversationStore(db: db)
        let msgs = try convStore.listMessages(conversationId: "c1")
        XCTAssertEqual(msgs.count, 1)
        XCTAssertEqual(msgs.first?.content, "旧回复")
        XCTAssertEqual(msgs.first?.thought, "")
        // 迁移后新消息 thought 可写可读。
        try convStore.appendMessage(ConversationMessage(
            conversationId: "c1", role: "assistant", content: "新回复", thought: "new thought"))
        let after = try convStore.listMessages(conversationId: "c1")
        XCTAssertEqual(after.count, 2)
        XCTAssertEqual(after.last?.thought, "new thought")
    }

    func testSecretRedactorMasksSensitiveTokens() {
        let raw = "Authorization: Bearer secret_token_123456789 and sk-abcdefghijklmnop1234"
        let redacted = SecretRedactor.redact(raw)
        XCTAssertFalse(redacted.contains("secret_token_123456789"))
        XCTAssertFalse(redacted.contains("sk-abcdefghijklmnop1234"))
        XCTAssertTrue(redacted.contains(SecretRedactor.redacted))
    }
}
