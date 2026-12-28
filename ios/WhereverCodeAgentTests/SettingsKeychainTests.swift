// WhereverCode Agent — iOS MVP tests
//
// Settings validation and Keychain round-trip. Fixture hosts use
// example.invalid / example.test only — no real addresses, no real
// tokens (the token fixture is an obviously fake placeholder).

import Foundation
import XCTest
@testable import WhereverCodeAgent

final class SettingsKeychainTests: XCTestCase {

    func testDefaultSettingsStartUnconfigured() {
        // Fresh-install behaviour: no platform address is baked in.
        // The default is empty, no endpoint is derived, and the
        // validation honestly reports the address as missing.
        let settings = AppSettings()
        XCTAssertEqual(settings.platformBaseURLString, AppSettings.defaultPlatformBaseURLString)
        XCTAssertEqual(settings.platformBaseURLString, "")
        XCTAssertNil(settings.mcpEndpoint)
        XCTAssertEqual(settings.validation, .missingBaseURL)
    }

    func testExplicitlyEmptyAddressIsMissing() {
        // An address the user deliberately cleared is still reported
        // as missing — no default ever overrides an in-memory value.
        let settings = AppSettings(platformBaseURLString: "", channelID: "ch-1")
        XCTAssertNil(settings.validatedBaseURL)
        XCTAssertNil(settings.mcpEndpoint)
        XCTAssertEqual(settings.validation, .missingBaseURL)
    }

    func testFullEndpointAddressBehavesLikeBareHost() {
        // Pasting the whole MCP endpoint (what every other client
        // shows as "the platform address") must work exactly like
        // the bare host form: the path is stripped, then re-derived.
        let settings = AppSettings(
            platformBaseURLString: "https://example.invalid/api/open/v1/mcp",
            channelID: "ch-1"
        )
        XCTAssertEqual(settings.validation, .ok)
        XCTAssertEqual(settings.mcpEndpoint?.absoluteString, "https://example.invalid/api/open/v1/mcp")
    }

    func testLoadDefaultsWhenNothingWasSaved() {
        let suiteName = "wherevercode.agent.tests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defer { defaults.removePersistentDomain(forName: suiteName) }
        XCTAssertEqual(SettingsStore.load(defaults: defaults), AppSettings())
    }

    func testLoadKeepsSavedEmptyAddressUnconfigured() {
        // A saved empty address stays empty (unconfigured) — no
        // default is ever substituted — while the user's saved
        // channel survives.
        let suiteName = "wherevercode.agent.tests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defer { defaults.removePersistentDomain(forName: suiteName) }
        SettingsStore.save(AppSettings(platformBaseURLString: "", channelID: "ch-9"), defaults: defaults)
        let loaded = SettingsStore.load(defaults: defaults)
        XCTAssertEqual(loaded.platformBaseURLString, "")
        XCTAssertEqual(loaded.channelID, "ch-9")
    }

    func testLoadKeepsUserSavedAddress() {
        let suiteName = "wherevercode.agent.tests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defer { defaults.removePersistentDomain(forName: suiteName) }
        let original = AppSettings(platformBaseURLString: "https://example.invalid", channelID: "ch-9")
        SettingsStore.save(original, defaults: defaults)
        XCTAssertEqual(SettingsStore.load(defaults: defaults), original)
    }

    func testHttpsAddressValidatesAndDerivesEndpoints() {
        let settings = AppSettings(
            platformBaseURLString: "https://example.invalid/",
            channelID: "ch-1"
        )
        XCTAssertEqual(settings.validation, .ok)
        XCTAssertEqual(settings.mcpEndpoint?.absoluteString, "https://example.invalid/api/open/v1/mcp")
        XCTAssertEqual(
            settings.channelWebSocketURL(channelID: "ch-1")?.absoluteString,
            "wss://example.invalid/api/open/v1/channel/ws?channel_id=ch-1"
        )
    }

    func testHttpAddressIsRejected() {
        // ATS stays on: cleartext platform addresses are refused.
        let settings = AppSettings(platformBaseURLString: "http://example.invalid", channelID: "ch-1")
        XCTAssertNil(settings.validatedBaseURL)
        XCTAssertNotEqual(settings.validation, .ok)
    }

    func testAddressWithUserinfoIsRejected() {
        // A token must never hide inside the address.
        let settings = AppSettings(platformBaseURLString: "https://user:pass@example.invalid", channelID: "ch-1")
        XCTAssertNil(settings.validatedBaseURL)
    }

    func testAddressWithoutHostIsRejected() {
        XCTAssertNil(AppSettings(platformBaseURLString: "https://", channelID: "ch-1").validatedBaseURL)
        XCTAssertNil(AppSettings(platformBaseURLString: "not a url", channelID: "ch-1").validatedBaseURL)
    }

    func testMissingChannelIDIsReported() {
        let settings = AppSettings(platformBaseURLString: "https://example.invalid", channelID: "  ")
        XCTAssertEqual(settings.validation, .missingChannelID)
    }

    func testSettingsRoundTripThroughUserDefaults() {
        let suiteName = "wherevercode.agent.tests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defer { defaults.removePersistentDomain(forName: suiteName) }
        let original = AppSettings(platformBaseURLString: "https://example.invalid", channelID: "ch-9")
        SettingsStore.save(original, defaults: defaults)
        XCTAssertEqual(SettingsStore.load(defaults: defaults), original)
    }

    func testKeychainSaveLoadDeleteRoundTrip() throws {
        // A unique service per test run so parallel CI runs cannot
        // collide on the simulator Keychain.
        let store = KeychainStore(service: "wherevercode.agent.test.\(UUID().uuidString)")
        let fakeToken = "test-token-placeholder-not-real"
        try store.saveToken(fakeToken)
        XCTAssertEqual(try store.loadToken(), fakeToken)
        XCTAssertTrue(store.hasToken)
        // Overwrite keeps a single item.
        try store.saveToken("test-token-placeholder-2")
        XCTAssertEqual(try store.loadToken(), "test-token-placeholder-2")
        try store.deleteToken()
        XCTAssertFalse(store.hasToken)
        XCTAssertThrowsError(try store.loadToken()) { error in
            XCTAssertEqual(error as? KeychainError, .notFound)
        }
    }

    func testAutonomyPolicyExecutionPath() async {
        let key = "settings.autonomyFull"
        let old = UserDefaults.standard.object(forKey: key)
        defer { if let old { UserDefaults.standard.set(old, forKey: key) } else { UserDefaults.standard.removeObject(forKey: key) } }
        let action = BrainAction(tool: "list_tasks", requiresApproval: true, idempotencyKey: "k1")
        // 监督模式：不自动批准，入队待确认
        UserDefaults.standard.set(false, forKey: key)
        let supervised = InteractiveApprovalStore()
        let supervisedResult = await supervised.requestApproval(action: action)
        XCTAssertFalse(supervisedResult)
        XCTAssertEqual(supervised.items.count, 1)
        // 全权模式：自动批准、不入队、记审计
        UserDefaults.standard.set(true, forKey: key)
        let full = InteractiveApprovalStore()
        let fullResult = await full.requestApproval(action: action)
        XCTAssertTrue(fullResult)
        XCTAssertEqual(full.items.count, 0)
        XCTAssertTrue(full.auditTrail.contains { $0.contains("AUTO-APPROVED") })
        // 全权模式高风险不可绕过：删除类入队人工确认、不自动批准
        let risky = BrainAction(tool: "file.delete", requiresApproval: true, idempotencyKey: "k2")
        let riskyStore = InteractiveApprovalStore()
        let riskyResult = await riskyStore.requestApproval(action: risky)
        XCTAssertFalse(riskyResult)
        XCTAssertEqual(riskyStore.items.count, 1)
        XCTAssertTrue(riskyStore.auditTrail.contains { $0.contains("HIGH-RISK") })
        // 白名单是完整工具 ID 精确集合：登记内的只读工具才自动批准
        XCTAssertTrue(AutonomyPolicy.isAutoApprovable(tool: "list_tasks"))
        XCTAssertTrue(AutonomyPolicy.isAutoApprovable(tool: "read_file"))
        XCTAssertTrue(AutonomyPolicy.isAutoApprovable(tool: "agent_channel_messages"))
        // 未登记/未知工具默认人工审批（不认 read.*/get.*/query.* 前缀）
        for tool in ["unknown.tool", "read.anything", "get.anything",
                     "query.anything", "search.anything", "list.anything",
                     "status.anything", "task.list", "channel.read"] {
            XCTAssertFalse(AutonomyPolicy.isAutoApprovable(tool: tool), tool)
        }
        // 相似名/伪装名/变体一律拒绝：多后缀、改分隔符、大小写、空白
        for tool in ["read_files", "list_file", "read_file_backup",
                     "read.file", "read-file", "READ_FILE", "Read_File",
                     " read_file", "read_file ", "read_file.delete",
                     "list_tasks_all", "agent_channel_list_all",
                     "get_task2", "search_texts"] {
            XCTAssertFalse(AutonomyPolicy.isAutoApprovable(tool: tool), tool)
        }
        // 高风险不可绕过：含高风险词的名字即使形似只读也不自动批准
        XCTAssertTrue(AutonomyPolicy.isHighRisk(tool: "token.issue"))
        for tool in ["get_secret", "read_token", "list_credentials",
                     "file.delete", "deploy_release", "exec_shell"] {
            XCTAssertFalse(AutonomyPolicy.isAutoApprovable(tool: tool), tool)
        }
        // 执行路径：全权模式下伪装名工具入队人工确认、不自动批准
        let spoof = BrainAction(tool: "read_file_backup", requiresApproval: true, idempotencyKey: "k3")
        let spoofStore = InteractiveApprovalStore()
        let spoofResult = await spoofStore.requestApproval(action: spoof)
        XCTAssertFalse(spoofResult)
        XCTAssertEqual(spoofStore.items.count, 1)
        XCTAssertFalse(spoofStore.auditTrail.contains { $0.contains("AUTO-APPROVED") })
        // 执行路径：全权模式下未知工具同样入队人工确认
        let unknown = BrainAction(tool: "query_everything", requiresApproval: true, idempotencyKey: "k4")
        let unknownStore = InteractiveApprovalStore()
        let unknownResult = await unknownStore.requestApproval(action: unknown)
        XCTAssertFalse(unknownResult)
        XCTAssertEqual(unknownStore.items.count, 1)
        // 执行路径（与 Android 同向量）：全权模式下未登记白名单的
        // 只读形工具/只读命令/未知伪装名一律入队人工，不自动批准
        for tool in ["list_github_files", "read_github_file", "ask_user",
                     "run_command", "write_file", "unknown_extension_tool",
                     "list_github_files_all", "read_github_files", "ask_users",
                     "run_commands", "READ_GITHUB_FILE", " ask_user"] {
            XCTAssertFalse(AutonomyPolicy.isAutoApprovable(tool: tool), tool)
            let store = InteractiveApprovalStore()
            let result = await store.requestApproval(
                action: BrainAction(tool: tool, requiresApproval: true, idempotencyKey: "k-\(tool)"))
            XCTAssertFalse(result, tool)
            XCTAssertEqual(store.items.count, 1, tool)
            XCTAssertFalse(store.auditTrail.contains { $0.contains("AUTO-APPROVED") }, tool)
        }
        // 全权模式白名单先于 requiresApproval=false：未登记/高风险/
        // 未知工具即使被调用方标记无需审批，也一律入队人工确认，
        // 不得绕过白名单自动放行（实际审批执行路径负向测试）。
        for tool in ["list_github_files", "read_github_file", "ask_user",
                     "run_command", "write_file", "file.delete",
                     "token.issue", "unknown_extension_tool",
                     "read_file_backup", "READ_FILE"] {
            let store = InteractiveApprovalStore()
            let result = await store.requestApproval(
                action: BrainAction(tool: tool, requiresApproval: false, idempotencyKey: "k-false-\(tool)"))
            XCTAssertFalse(result, tool)
            XCTAssertEqual(store.items.count, 1, tool)
            XCTAssertFalse(store.auditTrail.contains { $0.contains("AUTO-APPROVED") }, tool)
            XCTAssertTrue(store.auditTrail.contains { $0.contains("manual-approval-required") }, tool)
        }
        // 全权模式白名单内工具：requiresApproval 为 true/false 均自动
        // 批准、不入队（白名单是唯一自动放行口）。
        for requiresApproval in [true, false] {
            let store = InteractiveApprovalStore()
            let result = await store.requestApproval(
                action: BrainAction(tool: "list_tasks", requiresApproval: requiresApproval, idempotencyKey: "k-allow-\(requiresApproval)"))
            XCTAssertTrue(result)
            XCTAssertEqual(store.items.count, 0)
            XCTAssertTrue(store.auditTrail.contains { $0.contains("AUTO-APPROVED") })
        }
        // 监督模式不回归：需审批动作不自动批准、入队待确认；
        // 调用方标记无需审批的动作保持原语义直接放行、不入队。
        UserDefaults.standard.set(false, forKey: key)
        let supervisedAgain = InteractiveApprovalStore()
        let supervisedAgainResult = await supervisedAgain.requestApproval(action: action)
        XCTAssertFalse(supervisedAgainResult)
        XCTAssertEqual(supervisedAgain.items.count, 1)
        let supervisedNoApproval = InteractiveApprovalStore()
        let supervisedNoApprovalResult = await supervisedNoApproval.requestApproval(
            action: BrainAction(tool: "unknown_extension_tool", requiresApproval: false, idempotencyKey: "k-supervised-false"))
        XCTAssertTrue(supervisedNoApprovalResult)
        XCTAssertEqual(supervisedNoApproval.items.count, 0)
    }

    func testSettingsBackupRestoreValidation() throws {
        let suite = "wherevercode.agent.tests.\(UUID().uuidString)"
        let d = UserDefaults(suiteName: suite)!
        defer { d.removePersistentDomain(forName: suite) }
        d.set("old", forKey: "settings.projectContextRules")
        // 合法恢复
        XCTAssertEqual(try SettingsBackup.restore(jsonText: "{\"settings.projectContextRules\":\"new\",\"settings.handAutoSync\":true}", defaults: d), 2)
        XCTAssertEqual(d.string(forKey: "settings.projectContextRules"), "new")
        XCTAssertTrue(d.bool(forKey: "settings.handAutoSync"))
        // 自主度全权开关不进备份白名单：粘贴 JSON 不能静默开启，且不部分写入。
        XCTAssertThrowsError(try SettingsBackup.restore(jsonText: "{\"settings.projectContextRules\":\"partial\",\"settings.autonomyFull\":true}", defaults: d))
        XCTAssertEqual(d.string(forKey: "settings.projectContextRules"), "new")
        XCTAssertFalse(d.bool(forKey: "settings.autonomyFull"))
        // NSNull / 错型 / 未知键 / 数字冒充 bool：全部拒绝且不部分写入
        for bad in ["{\"settings.projectContextRules\":null}",
                    "{\"settings.projectContextRules\":123}",
                    "{\"settings.handAutoSync\":\"yes\"}",
                    "{\"settings.handAutoSync\":1}",
                    "{\"settings.unknown\":\"x\",\"settings.projectContextRules\":\"partial\"}",
                    "not json", "{}"] {
            XCTAssertThrowsError(try SettingsBackup.restore(jsonText: bad, defaults: d), bad)
            XCTAssertEqual(d.string(forKey: "settings.projectContextRules"), "new", bad)
        }
    }

    func testWebhookSigningVerify() {
        let body = Data("{\"event\":\"test\"}".utf8)
        let sig = WebhookSigning.signature(secret: "s3cret", timestamp: 1000, eventId: "e1", body: body)
        XCTAssertTrue(WebhookSigning.verify(secret: "s3cret", timestamp: 1000, eventId: "e1", body: body, signature: sig, now: 1100, seenEventIds: []))
        XCTAssertFalse(WebhookSigning.verify(secret: "wrong", timestamp: 1000, eventId: "e1", body: body, signature: sig, now: 1100, seenEventIds: []))
        XCTAssertFalse(WebhookSigning.verify(secret: "s3cret", timestamp: 1000, eventId: "e1", body: body, signature: sig, now: 2000, seenEventIds: []))
        XCTAssertFalse(WebhookSigning.verify(secret: "s3cret", timestamp: 1000, eventId: "e1", body: body, signature: sig, now: 1100, seenEventIds: ["e1"]))
        // 篡改 body/eventId、边界时间戳
        XCTAssertFalse(WebhookSigning.verify(secret: "s3cret", timestamp: 1000, eventId: "e1", body: Data("x".utf8), signature: sig, now: 1100, seenEventIds: []))
        XCTAssertFalse(WebhookSigning.verify(secret: "s3cret", timestamp: 1000, eventId: "e2", body: body, signature: sig, now: 1100, seenEventIds: []))
        XCTAssertTrue(WebhookSigning.verify(secret: "s3cret", timestamp: 1000, eventId: "e1", body: body, signature: sig, now: 1300, seenEventIds: []))
        XCTAssertFalse(WebhookSigning.verify(secret: "s3cret", timestamp: 1000, eventId: "e1", body: body, signature: sig, now: 1301, seenEventIds: []))
    }
    func testWebhookExtremeTimestampNoOverflow() {
        let body = Data("{}".utf8)
        // 外部请求头可带极端整数：不得溢出崩溃，一律 expired 拒绝
        for ts in [Int.min, Int.max, Int.min + 1, Int.max - 1, -1, 0] {
            let sig = WebhookSigning.signature(secret: "s", timestamp: ts, eventId: "x1", body: body)
            XCTAssertEqual(
                WebhookSigning.verifyResult(secret: "s", timestamp: ts, eventId: "x1", body: body, signature: sig, now: 1000, seenEventIds: []),
                .expiredTimestamp, "timestamp=\(ts)")
        }
        // now 本身极端（时钟异常）同样不崩
        for now in [Int.min, Int.max] {
            XCTAssertFalse(WebhookSigning.isTimestampWithinWindow(now: now, timestamp: 1000, window: 300))
            XCTAssertTrue(WebhookSigning.isTimestampWithinWindow(now: now, timestamp: now, window: 300))
        }
        // 窗口边界仍精确：±300 过、±301 拒
        XCTAssertTrue(WebhookSigning.isTimestampWithinWindow(now: 1300, timestamp: 1000, window: 300))
        XCTAssertTrue(WebhookSigning.isTimestampWithinWindow(now: 700, timestamp: 1000, window: 300))
        XCTAssertFalse(WebhookSigning.isTimestampWithinWindow(now: 1301, timestamp: 1000, window: 300))
        XCTAssertFalse(WebhookSigning.isTimestampWithinWindow(now: 699, timestamp: 1000, window: 300))
        // 真实请求头路径带 Int.min 时间戳：拒绝不崩
        let headers = ["X-WhereverCode-Event-Id": "ext-1",
                       "X-WhereverCode-Timestamp": String(Int.min),
                       "X-WhereverCode-Signature": "sha256=00"]
        XCTAssertEqual(WebhookSigning.handleIncomingSync(headers: headers, body: body, secret: "s", now: 1000), .expiredTimestamp)
        let headersMax = ["X-WhereverCode-Event-Id": "ext-2",
                          "X-WhereverCode-Timestamp": String(Int.max),
                          "X-WhereverCode-Signature": "sha256=00"]
        XCTAssertEqual(WebhookSigning.handleIncomingSync(headers: headersMax, body: body, secret: "s", now: 1000), .expiredTimestamp)
    }
    func testWebhookReplayAtomic() async {
        UserDefaults.standard.removeObject(forKey: "webhook.seenEventIds.v1")
        let body = Data("{}".utf8)
        let sig = WebhookSigning.signature(secret: "s", timestamp: 1000, eventId: "r1", body: body)
        async let a = WebhookSigning.handleIncoming(secret: "s", timestamp: 1000, eventId: "r1", body: body, signature: sig, now: 1000)
        async let b = WebhookSigning.handleIncoming(secret: "s", timestamp: 1000, eventId: "r1", body: body, signature: sig, now: 1000)
        let results = await [a, b]
        XCTAssertEqual(results.filter { $0 }.count, 1)
    }
    func testWebhookSignedSendReceiveEndToEnd() async {
        UserDefaults.standard.removeObject(forKey: "webhook.seenEventIds.v1")
        let body = Data("{\"event\":\"test_notification\"}".utf8)
        // 发送端生成签名头 -> 接收端从请求头验签登记，闭环
        let headers = WebhookSigning.signedHeaders(secret: "s3cret", timestamp: 1000, eventId: "e2e-1", body: body)
        XCTAssertNotNil(headers["X-WhereverCode-Signature"])
        let ok = await WebhookSigning.handleIncoming(headers: headers, body: body, secret: "s3cret", now: 1100)
        XCTAssertTrue(ok)
        // 重放同一请求拒绝
        let replay = await WebhookSigning.handleIncoming(headers: headers, body: body, secret: "s3cret", now: 1100)
        XCTAssertFalse(replay)
        // 篡改 body 拒绝；缺签名头拒绝
        let tampered = await WebhookSigning.handleIncoming(headers: headers, body: Data("x".utf8), secret: "s3cret", now: 1100)
        XCTAssertFalse(tampered)
        var noSig = headers; noSig.removeValue(forKey: "X-WhereverCode-Signature")
        let missing = await WebhookSigning.handleIncoming(headers: noSig, body: body, secret: "s3cret", now: 1100)
        XCTAssertFalse(missing)
    }
    func testWebhookVerifyResultClassification() {
        UserDefaults.standard.removeObject(forKey: "webhook.seenEventIds.v1")
        let body = Data("{\"event\":\"x\"}".utf8)
        let headers = WebhookSigning.signedHeaders(secret: "s3cret", timestamp: 1000, eventId: "cls-1", body: body)
        // 缺失密钥
        XCTAssertEqual(WebhookSigning.handleIncomingSync(headers: headers, body: body, secret: "", now: 1100), .missingSecret)
        // 缺头
        XCTAssertEqual(WebhookSigning.handleIncomingSync(headers: [:], body: body, secret: "s3cret", now: 1100), .missingHeaders)
        // 超时
        XCTAssertEqual(WebhookSigning.handleIncomingSync(headers: headers, body: body, secret: "s3cret", now: 1301), .expiredTimestamp)
        // 错误签名（篡改请求体）
        XCTAssertEqual(WebhookSigning.handleIncomingSync(headers: headers, body: Data("x".utf8), secret: "s3cret", now: 1100), .badSignature)
        // 正常通过后重放
        XCTAssertEqual(WebhookSigning.handleIncomingSync(headers: headers, body: body, secret: "s3cret", now: 1100), .ok)
        XCTAssertEqual(WebhookSigning.handleIncomingSync(headers: headers, body: body, secret: "s3cret", now: 1100), .replayedEvent)
    }

    /// 升级兼容：旧版重放记录是纯 eventId（无 Webhook 作用域）。
    /// 预置旧记录后，带 webhookId 重放同一 eventId 必须拒绝，
    /// 不能因升级到 webhookId+eventId 隔离而丢掉重放保护；旧
    /// 记录无法归属某个 Webhook，过期前对任何 Webhook 都拒绝
    /// （沿用旧版全局语义）。旧记录过期清理后，新记录仍按
    /// Webhook 隔离：不同 Webhook 同 eventId 互不误拒。
    func testWebhookReplayLegacyRecordUpgradeCompatibility() {
        let key = "webhook.seenEventIds.v1"
        UserDefaults.standard.removeObject(forKey: key)
        defer { UserDefaults.standard.removeObject(forKey: key) }
        let body = Data("{\"event\":\"legacy\"}".utf8)
        // 预置旧版记录：纯 eventId -> 登记时间（升级前格式）。
        UserDefaults.standard.set(["legacy-evt": 1000], forKey: key)
        let headers = WebhookSigning.signedHeaders(secret: "s3cret", timestamp: 1000, eventId: "legacy-evt", body: body)
        // 带 webhookId 重放旧事件：拒绝（本轮核心断言）。
        XCTAssertEqual(
            WebhookSigning.handleIncomingSync(headers: headers, body: body, secret: "s3cret", now: 1100, webhookId: "whk_aaa"),
            .replayedEvent)
        // 旧记录无作用域：换另一个 Webhook 同样拒绝，不放行。
        XCTAssertEqual(
            WebhookSigning.handleIncomingSync(headers: headers, body: body, secret: "s3cret", now: 1100, webhookId: "whk_bbb"),
            .replayedEvent)
        // 不同 eventId 不受旧记录影响，且新记录按 Webhook 隔离。
        let fresh = WebhookSigning.signedHeaders(secret: "s3cret", timestamp: 1000, eventId: "fresh-evt", body: body)
        XCTAssertEqual(
            WebhookSigning.handleIncomingSync(headers: fresh, body: body, secret: "s3cret", now: 1100, webhookId: "whk_aaa"),
            .ok)
        XCTAssertEqual(
            WebhookSigning.handleIncomingSync(headers: fresh, body: body, secret: "s3cret", now: 1100, webhookId: "whk_bbb"),
            .ok)
        XCTAssertEqual(
            WebhookSigning.handleIncomingSync(headers: fresh, body: body, secret: "s3cret", now: 1100, webhookId: "whk_aaa"),
            .replayedEvent)
        // 旧记录过期（>2 倍容差）后清理：同一 eventId 可再用，
        // 不会因历史记录永久误拒。
        UserDefaults.standard.set(["legacy-evt": 0], forKey: key)
        let later = WebhookSigning.signedHeaders(secret: "s3cret", timestamp: 1100, eventId: "legacy-evt", body: body)
        XCTAssertEqual(
            WebhookSigning.handleIncomingSync(headers: later, body: body, secret: "s3cret", now: 1100, webhookId: "whk_aaa"),
            .ok)
    }

    func testWebhookReplayMemoryMirrorSurvivesPersistedClear() {
        let key = "webhook.seenEventIds.v1"
        let store = WebhookReplayStore()
        XCTAssertTrue(store.registerIfUnseen(eventId: "mirror-evt", now: 1000, webhookId: "whk_m"))
        UserDefaults.standard.removeObject(forKey: key)
        XCTAssertFalse(store.registerIfUnseen(eventId: "mirror-evt", now: 1100, webhookId: "whk_m"))
        XCTAssertTrue(store.registerIfUnseen(eventId: "mirror-evt", now: 1100, webhookId: "whk_other"))
    }
    func testWebhookReplayPersistedExplicitValueNotRevivedByMirror() {
        let key = "webhook.seenEventIds.v1"
        let store = WebhookReplayStore()
        XCTAssertTrue(store.registerIfUnseen(eventId: "revive-evt", now: 1000, webhookId: "whk_r"))
        UserDefaults.standard.set(["whk_r|revive-evt": 0], forKey: key)
        XCTAssertTrue(store.registerIfUnseen(eventId: "revive-evt", now: 1100, webhookId: "whk_r"))
    }
    func testWebhookReplayLegacyPureEventIdStillBlocks() {
        let key = "webhook.seenEventIds.v1"
        UserDefaults.standard.set(["legacy2-evt": 1000], forKey: key)
        let store = WebhookReplayStore()
        XCTAssertFalse(store.registerIfUnseen(eventId: "legacy2-evt", now: 1100, webhookId: "whk_x"))
    }

    /// 两阶段验签：verifyIncomingSync 只验签不登记，重复预检
    /// 仍 ok 且不消耗 eventId；registerIncomingSync 原子登记后
    /// 再预检/登记都按重放拒绝。双签名调用方据此先完成全部
    /// 通路验签、最后才登记，无效请求不提前消耗 eventId。
    func testWebhookVerifyThenRegisterTwoPhase() {
        UserDefaults.standard.removeObject(forKey: "webhook.seenEventIds.v1")
        defer { UserDefaults.standard.removeObject(forKey: "webhook.seenEventIds.v1") }
        let body = Data("{\"event\":\"two-phase\"}".utf8)
        let headers = WebhookSigning.signedHeaders(
            secret: "s3cret", timestamp: 1000, eventId: "two-phase-1", body: body)
        // 只验签不登记：连查两次都 ok，eventId 未被消耗。
        XCTAssertEqual(
            WebhookSigning.verifyIncomingSync(headers: headers, body: body, secret: "s3cret", now: 1100, webhookId: "whk_aaa"),
            .ok)
        XCTAssertEqual(
            WebhookSigning.verifyIncomingSync(headers: headers, body: body, secret: "s3cret", now: 1100, webhookId: "whk_aaa"),
            .ok)
        // 原子登记成功一次；再登记按重放拒绝。
        XCTAssertEqual(
            WebhookSigning.registerIncomingSync(headers: headers, now: 1100, webhookId: "whk_aaa"),
            .ok)
        XCTAssertEqual(
            WebhookSigning.registerIncomingSync(headers: headers, now: 1100, webhookId: "whk_aaa"),
            .replayedEvent)
        // 登记后预检也按重放拒绝；换 Webhook 仍隔离不受影响。
        XCTAssertEqual(
            WebhookSigning.verifyIncomingSync(headers: headers, body: body, secret: "s3cret", now: 1100, webhookId: "whk_aaa"),
            .replayedEvent)
        XCTAssertEqual(
            WebhookSigning.verifyIncomingSync(headers: headers, body: body, secret: "s3cret", now: 1100, webhookId: "whk_bbb"),
            .ok)
    }
}

final class QueuedPagingTests: XCTestCase {
    private func task(_ id: Int) -> AgentTask { AgentTask(id: "\(id)", title: "t") }
    func testOverOnePageAllFetched() async {
        let r = await TaskService.collectQueued { off in (off..<min(off + 50, 120)).map { self.task($0) } }
        XCTAssertEqual(r.tasks.count, 120); XCTAssertTrue(r.complete)
    }
    func testSecondPageFailureIsPartial() async {
        struct E: Error {}
        let r = await TaskService.collectQueued { off in if off == 0 { return (0..<50).map { self.task($0) } }; throw E() }
        XCTAssertEqual(r.tasks.count, 50); XCTAssertFalse(r.complete)
    }
    func testFirstPageFailureIncomplete() async {
        struct E: Error {}
        let r = await TaskService.collectQueued { _ in throw E() }
        XCTAssertTrue(r.tasks.isEmpty); XCTAssertFalse(r.complete)
    }
}
