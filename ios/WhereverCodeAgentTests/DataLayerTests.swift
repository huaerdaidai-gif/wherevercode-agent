// WhereverCode Agent — local data layer tests (checklist group A)
//
// Proves the Swift data layer implements the Android baseline
// contracts (main @4496658e): ConversationStore + Room mapping
// rules, TaskStates transitions/canonical mapping, the local task
// store with its audit trail, the Agent registry's JSON store
// shape, the project store's deterministic location ids and slug
// rules, and the key-value stores behind cursors/prefs.

import Foundation
import XCTest
@testable import WhereverCodeAgent


// SeatWake URL host exact-match + assigned-ok gate regression (round3, dual CI).
final class SeatWakeTests: XCTestCase {
    private func apiRecord() -> AgentRecord {
        var r = AgentRecord.platformAgent(agentId: "seat1", displayName: "Seat1", platformAgentId: "muse9", platformHost: "example.com")
        r.access = .api
        r.wakeMethod = .api
        r.wakeApiUrl = "https://wake.example.com/hook"
        r.wakeApiKeyRef = "platform-agent:seat1:wake-api-key"
        return r
    }

    func testApiWakeBearerAndPayload() async {
        var seenHeaders: [String: String] = [:]
        var seenBody = ""
        let result = await SeatWakeDispatcher.dispatch(record: apiRecord(), taskId: "task-1", title: "T", secret: "sk-test") { _, headers, body in
            seenHeaders = headers
            seenBody = String(data: body, encoding: .utf8) ?? ""
            return 200
        }
        XCTAssertEqual(result, .ok(httpStatus: 200))
        XCTAssertEqual(seenHeaders["Authorization"], "Bearer sk-test")
        XCTAssertTrue(seenBody.contains("task-1"))
        XCTAssertTrue(seenBody.contains("claim_via_connector"))
        XCTAssertTrue(seenBody.contains("supervision_panel"))
        XCTAssertFalse(seenBody.contains("sk-test"))
    }

    func testApiWakeWithoutKeyDoesNotSend() async {
        var sent = false
        let result = await SeatWakeDispatcher.dispatch(record: apiRecord(), taskId: "task-1", title: "T", secret: nil) { _, _, _ in
            sent = true
            return 200
        }
        XCTAssertFalse(sent)
        if case .ok = result { XCTFail("无 key 不应成功") }
    }

    func testWebhookWakeSigned() async {
        var r = AgentRecord.platformAgent(agentId: "seat1", displayName: "Seat1", platformAgentId: "muse9", platformHost: "example.com")
        r.webhookUrl = "https://example.com/hook"
        var seenHeaders: [String: String] = [:]
        var seenBody = ""
        let result = await SeatWakeDispatcher.dispatch(record: r, taskId: "task-2", title: "T", secret: "whsec") { _, headers, body in
            seenHeaders = headers
            seenBody = String(data: body, encoding: .utf8) ?? ""
            return 202
        }
        XCTAssertEqual(result, .ok(httpStatus: 202))
        XCTAssertTrue((seenHeaders["X-WhereverCode-Signature"] ?? "").hasPrefix("sha256="))
        XCTAssertFalse(seenBody.contains("whsec"))
    }

    func testApiUrlRulesAndValidation() {
        XCTAssertTrue(SeatWakeDispatcher.isAllowedApiUrl("https://a.example.com"))
        XCTAssertTrue(SeatWakeDispatcher.isAllowedApiUrl("http://127.0.0.1:8080"))
        XCTAssertTrue(SeatWakeDispatcher.isAllowedApiUrl("http://localhost:8080"))
        XCTAssertFalse(SeatWakeDispatcher.isAllowedApiUrl("http://a.example.com"))
        XCTAssertFalse(SeatWakeDispatcher.isAllowedApiUrl("http://localhost.attacker.example"))
        XCTAssertFalse(SeatWakeDispatcher.isAllowedApiUrl("http://127.0.0.1.attacker.example"))
        XCTAssertFalse(SeatWakeDispatcher.isAllowedApiUrl("http://localhost.evil"))
        XCTAssertFalse(SeatWakeDispatcher.isAllowedApiUrl("https:///wake"))
        XCTAssertFalse(SeatWakeDispatcher.isAllowedApiUrl("https://user@a.example.com"))
        XCTAssertFalse(SeatWakeDispatcher.isAllowedApiUrl("http://user@localhost:8080"))
        XCTAssertTrue(apiRecord().wakeValidationErrors().isEmpty)
        var bad = apiRecord()
        bad.wakeApiUrl = "http://a.example.com"
        bad.wakeApiKeyRef = nil
        XCTAssertEqual(bad.wakeValidationErrors().count, 2)
    }

    func testAssignedOkGateWakesOnceAndFailureWakesZero() async {
        var calls = 0
        let failed = await SeatWakeDispatcher.dispatchIfAssigned(assignedOk: false, record: apiRecord(), taskId: "t", title: "T", secret: "k") { _, _, _ in
            calls += 1
            return 200
        }
        XCTAssertNil(failed)
        XCTAssertEqual(calls, 0)
        let ok = await SeatWakeDispatcher.dispatchIfAssigned(assignedOk: true, record: apiRecord(), taskId: "t", title: "T", secret: "k") { _, _, _ in
            calls += 1
            return 200
        }
        XCTAssertEqual(ok, .ok(httpStatus: 200))
        XCTAssertEqual(calls, 1)
    }

    func testOldRecordDefaultsWebhook() throws {
        // 老记录 JSON 没有 wake* 键：编码现记录后删掉这三个键再解码。
        let data = try JSONEncoder().encode(apiRecord())
        var obj = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        obj.removeValue(forKey: "wakeMethod")
        obj.removeValue(forKey: "wakeApiUrl")
        obj.removeValue(forKey: "wakeApiKeyRef")
        let oldData = try JSONSerialization.data(withJSONObject: obj)
        let r = try JSONDecoder().decode(AgentRecord.self, from: oldData)
        XCTAssertEqual(r.effectiveWakeMethod, .webhook)
        XCTAssertNil(r.wakeApiUrl)
    }
}

final class DataLayerTests: XCTestCase {

    private func makeData() throws -> LocalData {
        try LocalData.inMemory()
    }

    private func message(
        _ id: String, conversation: String, role: String = "user",
        content: String = "hi", at seconds: Int64, taskId: String? = nil
    ) -> ConversationMessage {
        ConversationMessage(
            id: id, conversationId: conversation, role: role, content: content,
            source: "test", createdAtEpochSeconds: seconds, taskId: taskId)
    }

    // MARK: - Conversations

    func testConversationCreateGetListAndBrainSwitch() throws {
        let data = try makeData()
        let first = try data.conversations.createConversation(brainId: "brain-a", title: "第一")
        let second = try data.conversations.createConversation(brainId: nil, title: "第二")
        XCTAssertEqual(try data.conversations.getConversation(id: first.id)?.title, "第一")
        XCTAssertEqual(try data.conversations.listConversations().count, 2)
        try data.conversations.updateConversationBrain(id: second.id, brainId: "brain-b")
        XCTAssertEqual(try data.conversations.getConversation(id: second.id)?.brainId, "brain-b")
    }

    func testGetOrCreateReusesCallerId() throws {
        let data = try makeData()
        let created = try data.conversations.getOrCreateConversation(id: "ui-session-1", brainId: nil, title: "会话")
        XCTAssertEqual(created.id, "ui-session-1")
        let again = try data.conversations.getOrCreateConversation(id: "ui-session-1", brainId: "x", title: "别的标题")
        XCTAssertEqual(again.id, "ui-session-1")
        XCTAssertEqual(try data.conversations.listConversations().count, 1)
    }

    func testMessagesOrderingLimitAndTaskBinding() throws {
        let data = try makeData()
        let conversation = try data.conversations.createConversation(brainId: nil, title: "t")
        try data.conversations.addMessage(message("m2", conversation: conversation.id, at: 200))
        try data.conversations.addMessage(message("m1", conversation: conversation.id, at: 100))
        try data.conversations.addMessage(message("m3", conversation: conversation.id, at: 300, taskId: "task-9"))
        let all = try data.conversations.listMessages(conversationId: conversation.id)
        XCTAssertEqual(all.map(\.id), ["m1", "m2", "m3"])
        let lastTwo = try data.conversations.listMessages(conversationId: conversation.id, limit: 2)
        XCTAssertEqual(lastTwo.map(\.id), ["m2", "m3"])
        XCTAssertEqual(try data.conversations.listMessagesForTask(taskId: "task-9").map(\.id), ["m3"])
    }

    func testDmMiddleRulesHideInternalStateAndDedupeTurn() {
        XCTAssertEqual(DmMiddleRules.statusLabel(state: "working", isPaused: false), "处理中")
        XCTAssertEqual(DmMiddleRules.statusLabel(state: "completed", isPaused: false), "已完成")
        XCTAssertEqual(DmMiddleRules.statusLabel(state: "working", isPaused: true), "已暂停")
        XCTAssertFalse(DmMiddleRules.statusLabel(state: "working", isPaused: false).contains("working"))
        XCTAssertEqual(DmMiddleRules.processLine(elapsedSeconds: 12), "已处理 12s")
        XCTAssertEqual(DmMiddleRules.elapsedSeconds(
            createdAt: 100, startedAt: 110, finishedAt: 122,
            updatedAt: 122, now: 999, isFinished: true), 12)
        XCTAssertEqual(DmMiddleRules.deliverableFileName(result: "/tmp/report.pdf"), "report.pdf")
        XCTAssertNil(DmMiddleRules.deliverableFileName(result: "已完成，请查看"))
        let user = message("u1", conversation: "c", role: "user", content: "做", at: 1, taskId: "t1")
        let reply = message("a1", conversation: "c", role: "assistant", content: "好", at: 2, taskId: "t1")
        let duplicate = message("a2", conversation: "c", role: "assistant", content: "好", at: 3, taskId: "t1")
        XCTAssertEqual(DmMiddleRules.deduplicated([user, reply, duplicate]).map(\.id), ["u1", "a1"])
        XCTAssertTrue(DmMiddleRules.isProcessAnchor(reply, in: [user, reply]))
        XCTAssertFalse(DmMiddleRules.isProcessAnchor(user, in: [user, reply]))
    }

    func testAddMessageToUnknownConversationThrows() throws {
        let data = try makeData()
        XCTAssertThrowsError(try data.conversations.addMessage(message("x", conversation: "nope", at: 1))) { error in
            XCTAssertEqual(error as? ConversationStoreError, .unknownConversation("nope"))
        }
    }

    func testInvalidRoleRejected() throws {
        let data = try makeData()
        let conversation = try data.conversations.createConversation(brainId: nil, title: "t")
        XCTAssertThrowsError(try data.conversations.addMessage(
            message("x", conversation: conversation.id, role: "robot", at: 1))) { error in
            XCTAssertEqual(error as? ConversationStoreError, .invalidRole("robot"))
        }
    }

    func testDeleteConversationCascadesMessages() throws {
        let data = try makeData()
        let conversation = try data.conversations.createConversation(brainId: nil, title: "t")
        try data.conversations.addMessage(message("m1", conversation: conversation.id, at: 1))
        XCTAssertTrue(try data.conversations.deleteConversation(id: conversation.id))
        XCTAssertEqual(try data.conversations.listMessages(conversationId: conversation.id).count, 0)
        XCTAssertFalse(try data.conversations.deleteConversation(id: conversation.id))
    }

    func testClearConversationResetsTitleAndEmptiesMessages() throws {
        let data = try makeData()
        let conversation = try data.conversations.createConversation(
            brainId: nil, title: "第一条消息的标题")
        try data.conversations.addMessage(message("m1", conversation: conversation.id, at: 1))
        XCTAssertTrue(try data.conversations.clearConversation(
            id: conversation.id, title: "新对话"))
        XCTAssertEqual(try data.conversations.getConversation(id: conversation.id)?.title, "新对话")
        XCTAssertTrue(try data.conversations.listMessages(conversationId: conversation.id).isEmpty)
        // The conversation itself survives and accepts new history.
        try data.conversations.addMessage(message("m2", conversation: conversation.id, at: 2))
        XCTAssertEqual(
            try data.conversations.listMessages(conversationId: conversation.id).map(\.id),
            ["m2"])
        XCTAssertFalse(try data.conversations.clearConversation(id: "missing", title: "新对话"))
    }

    func testInMemoryClearConversationIsAtomicShape() throws {
        let store = InMemoryConversationStore()
        let conversation = try store.createConversation(
            brainId: nil, title: "第一条消息的标题")
        try store.addMessage(message("m1", conversation: conversation.id, at: 1))
        XCTAssertTrue(try store.clearConversation(
            id: conversation.id, title: "新对话"))
        XCTAssertEqual(try store.getConversation(id: conversation.id)?.title, "新对话")
        XCTAssertTrue(try store.listMessages(conversationId: conversation.id).isEmpty)
        XCTAssertFalse(try store.clearConversation(id: "missing", title: "新对话"))
    }

    func testDeletedConversationRecreatesEmptyAndHistoryRestoresOthers() throws {
        let data = try makeData()
        let keep = try data.conversations.createConversation(brainId: nil, title: "保留的会话")
        let gone = try data.conversations.createConversation(brainId: nil, title: "默认对话")
        try data.conversations.addMessage(message("m1", conversation: gone.id, at: 1))
        XCTAssertTrue(try data.conversations.deleteConversation(id: gone.id))
        XCTAssertEqual(try data.conversations.listConversations().map(\.id), [keep.id])
        let recreated = try data.conversations.getOrCreateConversation(
            id: gone.id, brainId: nil, title: "新对话")
        XCTAssertEqual(recreated.title, "新对话")
        XCTAssertTrue(try data.conversations.listMessages(conversationId: gone.id).isEmpty)
        XCTAssertEqual(try data.conversations.getConversation(id: keep.id)?.title, "保留的会话")
    }

    func testToolCallsRoundTripAndCorruptCellTolerance() throws {
        let data = try makeData()
        let conversation = try data.conversations.createConversation(brainId: nil, title: "t")
        var withCalls = message("a1", conversation: conversation.id, role: "assistant", at: 10)
        withCalls.toolCalls = [ChatToolCall(id: "call-1", name: "read_file", argumentsJson: "{\"path\":\"a.txt\"}")]
        try data.conversations.addMessage(withCalls)
        let read = try data.conversations.listMessages(conversationId: conversation.id)
        XCTAssertEqual(read.first?.toolCalls.first?.name, "read_file")
        // Corrupt the stored JSON directly: reads must degrade to
        // an empty call list, never fail (baseline rule).
        try data.database.execute(
            "UPDATE conversation_messages SET toolCallsJson = '{broken' WHERE id = 'a1'")
        let degraded = try data.conversations.listMessages(conversationId: conversation.id)
        XCTAssertEqual(degraded.first?.toolCalls.count, 0)
        XCTAssertEqual(degraded.first?.content, "hi")
    }

    func testPersistenceAcrossReopen() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("wc-data-test-\(UUID().uuidString)")
        let path = directory.appendingPathComponent("wherevercode-tasks.db").path
        defer { try? FileManager.default.removeItem(at: directory) }
        do {
            let db = try SQLiteDatabase(path: path)
            let data = try LocalData(database: db)
            let conversation = try data.conversations.createConversation(brainId: nil, title: "持久")
            try data.conversations.addMessage(message("m1", conversation: conversation.id, at: 5))
        }
        let reopened = try LocalData(database: SQLiteDatabase(path: path))
        XCTAssertEqual(try reopened.conversations.listConversations().first?.title, "持久")
        XCTAssertEqual(try reopened.conversations.listMessages(conversationId: try XCTUnwrap(
            reopened.conversations.listConversations().first?.id)).count, 1)
    }

    // MARK: - TaskStates

    func testTaskStatesLegalAndIllegalTransitions() throws {
        XCTAssertNoThrow(try TaskStates.checkTransition(fromState: nil, toState: "queued"))
        XCTAssertThrowsError(try TaskStates.checkTransition(fromState: nil, toState: "working"))
        XCTAssertNoThrow(try TaskStates.checkTransition(fromState: "queued", toState: "assigned"))
        XCTAssertNoThrow(try TaskStates.checkTransition(fromState: "review", toState: "rework"))
        XCTAssertThrowsError(try TaskStates.checkTransition(fromState: "review", toState: "working")) { error in
            XCTAssertEqual(error as? TaskStates.TaskStateError, .invalidTransition(from: "review", to: "working"))
        }
        XCTAssertThrowsError(try TaskStates.checkTransition(fromState: "completed", toState: "queued"))
        XCTAssertThrowsError(try TaskStates.checkTransition(fromState: "bogus", toState: "queued")) { error in
            XCTAssertEqual(error as? TaskStates.TaskStateError, .unknownCanonicalState("bogus"))
        }
    }

    func testTaskStatesCanonicalMapping() throws {
        XCTAssertEqual(try TaskStates.canonical(system: "task_assignment", rawState: "waiting").state, "queued")
        XCTAssertEqual(try TaskStates.canonical(system: "task_assignment", rawState: "stopped").state, "cancelled")
        XCTAssertEqual(try TaskStates.canonical(system: "conversation_task", rawState: "running").state, "working")
        XCTAssertEqual(try TaskStates.canonical(system: "execution_host", rawState: "cancelled").state, "cancelled")
        XCTAssertThrowsError(try TaskStates.canonical(system: "nope", rawState: "queued"))
        XCTAssertThrowsError(try TaskStates.canonical(system: "task_assignment", rawState: "nope"))
        XCTAssertTrue(TaskStates.isTerminal("failed"))
        XCTAssertFalse(TaskStates.isTerminal("working"))
        XCTAssertTrue(TaskStates.isClaimable("rework"))
        XCTAssertTrue(TaskStates.isClaimable("requeued"))
        XCTAssertFalse(TaskStates.isClaimable("assigned"))
    }

    func testTaskStateLabelsMatchAndroidKanban() {
        // 照片批 E：控制台总览面板的状态标签与安卓 KanbanStatus.labelOf 逐字一致。
        XCTAssertEqual(TaskStates.label(of: "queued"), "待办")
        XCTAssertEqual(TaskStates.label(of: "assigned"), "已接收")
        XCTAssertEqual(TaskStates.label(of: "working"), "进行中")
        XCTAssertEqual(TaskStates.label(of: "review"), "待审核")
        XCTAssertEqual(TaskStates.label(of: "rework"), "返工")
        XCTAssertEqual(TaskStates.label(of: "requeued"), "已回队")
        XCTAssertEqual(TaskStates.label(of: "blocked"), "已阻塞")
        XCTAssertEqual(TaskStates.label(of: "completed"), "已完成")
        XCTAssertEqual(TaskStates.label(of: "failed"), "失败")
        XCTAssertEqual(TaskStates.label(of: "cancelled"), "已停止")
        XCTAssertEqual(TaskStates.label(of: "bogus"), "处理中")
    }

    // MARK: - Local task store

    func testLocalTaskLifecycleWithAuditTrail() throws {
        let data = try makeData()
        var task = LocalTask(taskId: "t-1")
        task.title = "实现数据层"
        task.projectId = "p-1"
        let created = try data.tasks.createTask(task)
        XCTAssertEqual(created.state, "queued")
        XCTAssertEqual(created.version, 1)
        let assigned = try data.tasks.transition(taskId: "t-1", to: "assigned")
        XCTAssertEqual(assigned.version, 2)
        let working = try data.tasks.transition(taskId: "t-1", to: "working")
        XCTAssertNotNil(working.startedAt)
        XCTAssertThrowsError(try data.tasks.transition(taskId: "t-1", to: "completed"))
        try data.tasks.transition(taskId: "t-1", to: "review")
        let done = try data.tasks.transition(taskId: "t-1", to: "completed")
        XCTAssertNotNil(done.finishedAt)
        let events = try data.tasks.listEvents(taskId: "t-1")
        XCTAssertEqual(events.map(\.kind), ["created", "state", "state", "state", "state"])
        XCTAssertEqual(events.last?.toState, "completed")
    }

    func testLocalTaskCreateRejectsNonQueuedAndDuplicates() throws {
        let data = try makeData()
        var bad = LocalTask(taskId: "t-bad")
        bad.state = "working"
        XCTAssertThrowsError(try data.tasks.createTask(bad))
        try data.tasks.createTask(LocalTask(taskId: "t-1"))
        XCTAssertThrowsError(try data.tasks.createTask(LocalTask(taskId: "t-1"))) { error in
            XCTAssertEqual(error as? LocalTaskStoreError, .duplicateTask("t-1"))
        }
        XCTAssertThrowsError(try data.tasks.transition(taskId: "ghost", to: "assigned")) { error in
            XCTAssertEqual(error as? LocalTaskStoreError, .unknownTask("ghost"))
        }
    }

    func testLocalTaskListFiltersAndUpdateBumpsVersion() throws {
        let data = try makeData()
        var first = LocalTask(taskId: "t-1"); first.projectId = "p-1"; first.sessionId = "s-1"
        var second = LocalTask(taskId: "t-2"); second.projectId = "p-2"
        try data.tasks.createTask(first)
        try data.tasks.createTask(second)
        XCTAssertEqual(try data.tasks.listTasks().count, 2)
        XCTAssertEqual(try data.tasks.listTasks(projectId: "p-1").map(\.taskId), ["t-1"])
        XCTAssertEqual(try data.tasks.listTasks(sessionId: "s-1").map(\.taskId), ["t-1"])
        var edited = try XCTUnwrap(data.tasks.getTask(taskId: "t-2"))
        edited.title = "改名"
        edited.dependencies = ["t-1"]
        try data.tasks.updateTask(edited)
        let reread = try XCTUnwrap(data.tasks.getTask(taskId: "t-2"))
        XCTAssertEqual(reread.title, "改名")
        XCTAssertEqual(reread.dependencies, ["t-1"])
        XCTAssertEqual(reread.version, 2)
    }

    // MARK: - Agent registry

    func testAgentRegistryCrudToggleAndPlatformLookup() throws {
        let data = try makeData()
        let platform = AgentRecord.platformAgent(
            agentId: "platform-main", displayName: "平台",
            platformAgentId: "ios-app", platformHost: "example.com")
        try data.agents.saveAgent(platform)
        var cli = AgentRecord(
            agentId: "codex-mac", displayName: "Codex", kind: .device,
            access: .cli, brainKind: "MEMBERSHIP", adapterId: "cli-agent")
        cli.deviceId = "mac-1"
        try data.agents.saveAgent(cli)
        XCTAssertEqual(try data.agents.listAgents().count, 2)
        XCTAssertEqual(try data.agents.platformAgent()?.agentId, "platform-main")
        XCTAssertEqual(try data.agents.platformAgent()?.platformChannelId, nil)
        try data.agents.setEnabled(agentId: "codex-mac", enabled: false)
        XCTAssertEqual(try data.agents.getAgent(agentId: "codex-mac")?.enabled, false)
        try data.agents.deleteAgent(agentId: "codex-mac")
        XCTAssertEqual(try data.agents.listAgents().count, 1)
        // Secrets rule: only references are stored, never values.
        XCTAssertNil(try data.agents.getAgent(agentId: "platform-main")?.authRef)
    }

    // MARK: - Projects

    func testProjectSlugAndLocationIdRules() {
        XCTAssertEqual(slugProjectId("WhereverCode Agent"), "wherevercode-agent")
        XCTAssertEqual(slugProjectId("  Hello   World! "), "hello-world")
        XCTAssertEqual(slugProjectId("纯中文名"), "project")
        XCTAssertEqual(normalizeFolderPath(" /a/b/ "), "/a/b")
        XCTAssertEqual(normalizeFolderPath("/"), "/")
        let id = projectLocationId(projectId: "p", hostId: "mac", workspacePath: "/a/b/")
        XCTAssertTrue(id.hasPrefix("loc-"))
        XCTAssertEqual(id.count, 4 + 32)
        XCTAssertEqual(id, projectLocationId(projectId: "p", hostId: "mac", workspacePath: "/a/b"))
        XCTAssertNotEqual(id, projectLocationId(projectId: "p", hostId: "mac", workspacePath: "/a/c"))
        XCTAssertTrue(isValidLocalWorkspacePath("a/b"))
        XCTAssertFalse(isValidLocalWorkspacePath("/a/b"))
        XCTAssertFalse(isValidLocalWorkspacePath("a/../b"))
        XCTAssertFalse(isValidLocalWorkspacePath("a//b"))
    }

    func testProjectStoreHomesAndActiveGitHome() throws {
        let data = try makeData()
        let project = Project(projectId: slugProjectId("Demo Repo"), name: "Demo Repo", repoUrl: "https://github.com/example/demo")
        try data.projects.saveProject(project)
        let deviceHome = ProjectLocation(projectId: project.projectId, hostId: "mac-1", workspacePath: "/Users/x/demo/", homeKind: "DEVICE")
        try data.projects.addLocation(deviceHome)
        var gitHome = ProjectLocation(projectId: project.projectId, hostId: "github", workspacePath: "example/demo", homeKind: "GITHUB")
        gitHome.sourceType = "GIT_HOST"
        try data.projects.addLocation(gitHome)
        var loaded = try XCTUnwrap(data.projects.getProject(projectId: project.projectId))
        XCTAssertEqual(loaded.homes.count, 2)
        XCTAssertEqual(loaded.activeHome?.homeKind, "DEVICE")
        XCTAssertNil(activeGitHome(loaded))
        try data.projects.setActiveHome(projectId: project.projectId, locationId: gitHome.locationId)
        loaded = try XCTUnwrap(data.projects.getProject(projectId: project.projectId))
        XCTAssertEqual(loaded.activeHome?.homeKind, "GITHUB")
        XCTAssertEqual(activeGitHome(loaded)?.1.workspacePath, "example/demo")
        try data.projects.deleteProject(projectId: project.projectId)
        XCTAssertNil(try data.projects.getProject(projectId: project.projectId))
    }

    // MARK: - Key-value stores

    func testKeyValueCursorsAndChatPrefs() throws {        let data = try makeData()
        try data.kv.set("k", "v")
        XCTAssertEqual(try data.kv.get("k"), "v")
        try data.kv.set("k", nil)
        XCTAssertNil(try data.kv.get("k"))
        try data.cursors.setLastSeenMessageId(channelId: "chan-1", messageId: "msg-42")
        XCTAssertEqual(try data.cursors.lastSeenMessageId(channelId: "chan-1"), "msg-42")
        try data.chatPrefs.setSessionProjects(["s-1": "p-1"])
        XCTAssertEqual(try data.chatPrefs.sessionProjects(), ["s-1": "p-1"])
        data.chatPrefs.currentSessionId = "s-1"
        XCTAssertEqual(data.chatPrefs.currentSessionId, "s-1")
    }

    // MARK: - Channel list cache (data layer in real use)

    func testChannelListCacheRoundTrip() throws {
        let data = try makeData()
        let cache = ChannelListCache(kv: data.kv)
        XCTAssertEqual(cache.load().count, 0)
        let channels = [
            ChannelInfo(id: "chan-1", name: "团队频道", participants: ["App", "GPT"], lastMessageText: "在吗"),
            ChannelInfo(id: "chan-2", name: "", participants: [], lastMessageText: nil),
        ]
        cache.save(channels)
        let loaded = cache.load()
        XCTAssertEqual(loaded, channels)
        cache.clear()
        XCTAssertEqual(cache.load().count, 0)
    }
}
/// 单聊中间区呈现规则（2026-12-13）：一问一答去重、状态行内标签
/// 不外露内部字段、过程折叠文案、交付文件芯片提取。
final class DmMiddleGptPresentationTests: XCTestCase {

    private func msg(
        _ id: String, role: String, content: String, at: Int64 = 0, taskId: String? = nil
    ) -> ConversationMessage {
        ConversationMessage(
            id: id, conversationId: "c1", role: role, content: content,
            source: "test", createdAtEpochSeconds: at, taskId: taskId)
    }

    func testStatusLabelNeverExposesInternalState() {
        XCTAssertEqual(DmMiddlePresentation.statusLabel(state: "working"), "进行中")
        XCTAssertEqual(DmMiddlePresentation.statusLabel(state: "completed"), "已完成")
        XCTAssertEqual(DmMiddlePresentation.statusLabel(state: "cancelled"), "已停止")
        XCTAssertEqual(DmMiddlePresentation.statusLabel(state: "working", isPaused: true), "已暂停")
        XCTAssertNil(DmMiddlePresentation.statusLabel(state: "P0"))
        XCTAssertNil(DmMiddlePresentation.statusLabel(state: "some_internal_state"))
        XCTAssertNil(DmMiddlePresentation.statusLabel(state: nil))
    }

    func testProcessLabelAndElapsed() {
        XCTAssertEqual(DmMiddlePresentation.processLabel(elapsedSeconds: 12), "已处理 12s ›")
        XCTAssertEqual(DmMiddlePresentation.processLabel(elapsedSeconds: 83), "已处理 1m 23s ›")
        XCTAssertNil(DmMiddlePresentation.processLabel(elapsedSeconds: nil))
        XCTAssertNil(DmMiddlePresentation.processLabel(elapsedSeconds: -1))
        XCTAssertEqual(DmMiddlePresentation.elapsedSeconds(userAt: 100, replyAt: 112), 12)
        XCTAssertNil(DmMiddlePresentation.elapsedSeconds(userAt: 112, replyAt: 100))
        XCTAssertNil(DmMiddlePresentation.elapsedSeconds(userAt: nil, replyAt: 100))
    }

    func testProcessStepsAreHonestStateOnly() {
        XCTAssertEqual(
            DmMiddlePresentation.processSteps(state: "completed"),
            ["已发送", "对方已回复"])
        XCTAssertEqual(
            DmMiddlePresentation.processSteps(state: "working"),
            ["已发送", "正在处理"])
        XCTAssertEqual(DmMiddlePresentation.processSteps(state: "???"), ["已发送"])
    }

    func testDeduplicatedOneReplyPerUserMessage() {
        let messages = [
            msg("u1", role: "user", content: "做个报告", taskId: "t1"),
            msg("a1", role: "assistant", content: "报告好了", taskId: "t1"),
            msg("a2", role: "assistant", content: "报告好了", taskId: "t1"),
            msg("u2", role: "user", content: "再来一份", taskId: "t2"),
            msg("a3", role: "assistant", content: "报告好了", taskId: "t2"),
        ]
        XCTAssertEqual(
            DmMiddlePresentation.deduplicated(messages).map(\.id),
            ["u1", "a1", "u2", "a3"])
    }

    func testDeduplicatedSameTaskSameReplyAcrossRoundsKept() {
        // 回归：seenTaskReply 曾贯穿整个数组，同 taskId 跨轮相同回复被误丢。
        let messages = [
            msg("u1", role: "user", content: "做个报告", taskId: "t1"),
            msg("a1", role: "assistant", content: "报告好了", taskId: "t1"),
            msg("a2", role: "assistant", content: "报告好了", taskId: "t1"),
            msg("u2", role: "user", content: "再确认一次", taskId: "t1"),
            msg("a3", role: "assistant", content: "报告好了", taskId: "t1"),
        ]
        XCTAssertEqual(
            DmMiddlePresentation.deduplicated(messages).map(\.id),
            ["u1", "a1", "u2", "a3"])
    }

    func testDeduplicatedConsecutiveRepliesWithoutTask() {
        let messages = [
            msg("u1", role: "user", content: "在吗"),
            msg("a1", role: "assistant", content: "在的"),
            msg("a2", role: "assistant", content: "在的"),
            msg("u2", role: "user", content: "在吗"),
            msg("a3", role: "assistant", content: "在的"),
        ]
        XCTAssertEqual(
            DmMiddlePresentation.deduplicated(messages).map(\.id),
            ["u1", "a1", "u2", "a3"])
    }

    func testFileChipsExtractDedupeAndCap() {
        let content = "已交付 report.pdf 和 数据表.xlsx，另见 report.pdf 与 notes.md。"
        XCTAssertEqual(
            DmMiddlePresentation.fileChips(in: content),
            ["report.pdf", "数据表.xlsx", "notes.md"])
        XCTAssertEqual(DmMiddlePresentation.fileChips(in: "没有文件，只是聊天。"), [])
    }
    // MARK: - Profile store (设置 T1 个人资料保存)

    func testProfileStoreDefaultsEmptyAndRoundTrips() throws {
        // 文件库往返：内存库已被 ProfileStore 拒绝（见 fallback 用例）。
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("profile-roundtrip-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let data = try LocalData(database: SQLiteDatabase(
            path: dir.appendingPathComponent("profile.db").path))
        XCTAssertTrue(data.isPersistent)
        let store = ProfileStore(kv: data.kv)
        XCTAssertEqual(try store.load(), UserProfile())
        try store.save(nickname: "  sunny  ", email: " sunny@example.com ")
        XCTAssertEqual(try store.load(),
                       UserProfile(nickname: "sunny", email: "sunny@example.com"))
        // 新 Store 实例重读同一 kv（页面重进/重启等价路径）。
        let reread = ProfileStore(kv: data.kv)
        XCTAssertEqual(try reread.load().nickname, "sunny")
    }

    func testProfileStoreSurvivesDatabaseReopen() throws {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("profile-store-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let path = dir.appendingPathComponent("profile.db").path
        let first = try LocalData(database: SQLiteDatabase(path: path))
        try ProfileStore(kv: first.kv).save(nickname: "重启保留", email: "keep@example.com")
        // 全新连接打开同一文件 = App 重启后重读。
        let second = try LocalData(database: SQLiteDatabase(path: path))
        XCTAssertEqual(try ProfileStore(kv: second.kv).load(),
                       UserProfile(nickname: "重启保留", email: "keep@example.com"))
    }

    func testProfileStoreRejectsInMemoryFallbackStorage() throws {
        // LocalData.shared 磁盘打开/schema 初始化失败时静默回退
        // SQLiteDatabase.inMemory()，构造与 LocalData.inMemory() 相同。
        // 该 fallback 下保存不得报成功：save/load 必须抛
        // nonPersistentStorage，页面据此显错而非「已保存」。
        let fallback = try LocalData.inMemory()
        XCTAssertFalse(fallback.isPersistent)
        XCTAssertFalse(fallback.kv.isPersistent)
        let store = ProfileStore(kv: fallback.kv)
        XCTAssertThrowsError(try store.save(nickname: "x", email: "y@example.com")) { error in
            XCTAssertEqual(error as? ProfileStoreError, .nonPersistentStorage)
        }
        XCTAssertThrowsError(try store.load()) { error in
            XCTAssertEqual(error as? ProfileStoreError, .nonPersistentStorage)
        }
    }

    func testProfileStoreSecondWriteFailureRollsBackBothFields() throws {
        // 双字段原子性：先存旧资料，再用触发器令 email 第二写
        // 失败（upsert 的 INSERT/UPDATE 两路都拦），save 必须抛错
        // 且 nickname 不得已更新——重新 load 两字段仍均为旧值。
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("profile-atomic-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let data = try LocalData(database: SQLiteDatabase(
            path: dir.appendingPathComponent("profile.db").path))
        let store = ProfileStore(kv: data.kv)
        try store.save(nickname: "旧昵称", email: "old@example.com")
        try data.database.execute("""
            CREATE TRIGGER fail_profile_email_insert
            BEFORE INSERT ON kv WHEN NEW.key = 'profile.email'
            BEGIN SELECT RAISE(ABORT, 'injected email write failure'); END
            """)
        try data.database.execute("""
            CREATE TRIGGER fail_profile_email_update
            BEFORE UPDATE ON kv WHEN NEW.key = 'profile.email'
            BEGIN SELECT RAISE(ABORT, 'injected email write failure'); END
            """)
        XCTAssertThrowsError(
            try store.save(nickname: "新昵称", email: "new@example.com"))
        XCTAssertEqual(try store.load(),
                       UserProfile(nickname: "旧昵称", email: "old@example.com"))
    }

    func testProfileStoreSaveFailureThrows() throws {
        // 无 kv 表的裸库：写入必失败，Store 必须抛错而非假成功。
        let bare = try SQLiteDatabase.inMemory()
        let store = ProfileStore(kv: KeyValueStore(db: bare))
        XCTAssertThrowsError(try store.save(nickname: "x", email: "y@example.com"))
        XCTAssertThrowsError(try store.load())
    }
}

// 87bb 双端同触 CI。

// 87bb access API 平台席位校验。
