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
}
