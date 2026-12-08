// WhereverCode Agent — iOS tests
//
// 监督页待决云端任务裁定（decide_task）双端对等单测：
// - 参数严格白名单与空白理由拒绝
// - list_tasks + seat.currentTask 待决合并去重与非待决过滤
// - decide_task 响应校验（ok=false / 缺 state 不假成功）
// - PlatformSupervisorProvider 端到端 mock（loadSnapshot / decideTask done & cancel / 平台真实错误透传）
// - SupervisorDashboardViewModel 裁定成功后自动刷新看板

import Foundation
import XCTest
@testable import WhereverCodeAgent

final class SupervisorDecisionTests: XCTestCase {

    func testBuildArgumentsEnforcesWhitelistAndRejectsBlankReason() throws {
        let args = try SupervisorDecisionInput.buildArguments(
            taskID: "task-123",
            action: .done,
            rawReason: "  核验通过，确认完成  ",
            expectedVersion: 7
        )
        XCTAssertEqual(args["task_id"] as? String, "task-123")
        XCTAssertEqual(args["action"] as? String, "done")
        XCTAssertEqual(args["reason"] as? String, "核验通过，确认完成")
        XCTAssertEqual(args["expected_version"] as? Int, 7)
        XCTAssertEqual(args.count, 4)

        let cancelArgs = try SupervisorDecisionInput.buildArguments(
            taskID: "task-456",
            action: .cancel,
            rawReason: "需求变更取消",
            expectedVersion: nil
        )
        XCTAssertEqual(cancelArgs["action"] as? String, "cancel")
        XCTAssertNil(cancelArgs["expected_version"])
        XCTAssertEqual(cancelArgs.count, 3)

        XCTAssertThrowsError(try SupervisorDecisionInput.buildArguments(
            taskID: "task-123",
            action: .done,
            rawReason: "   "
        )) { error in
            XCTAssertTrue(error.localizedDescription.contains("裁定理由"))
        }

        XCTAssertThrowsError(try SupervisorDecisionInput.buildArguments(
            taskID: "",
            action: .cancel,
            rawReason: "valid"
        )) { error in
            XCTAssertTrue(error.localizedDescription.contains("任务编号"))
        }
    }

    func testParseListAndMergePendingDecisionsDeduplicateAndFilterNonPending() {
        let listRoot: [String: Any] = [
            "tasks": [
                [
                    "task_id": "t-pending-1",
                    "title": "云端待决单",
                    "state": "needs_decision",
                    "assignee_id": "agy",
                    "assignee_name": "AGY",
                    "round": 2,
                    "max_rounds": 3,
                    "decision_reason": "released",
                    "version": 5,
                    "updated_at": 1796220000,
                ] as [String: Any],
                [
                    "task_id": "t-done",
                    "title": "已完成单",
                    "state": "done",
                    "version": 6,
                ] as [String: Any],
            ]
        ]

        let listed = SupervisorDecisionTask.list(from: listRoot)
        XCTAssertEqual(listed.count, 2)
        XCTAssertTrue(listed[0].isNeedsDecision)
        XCTAssertFalse(listed[1].isNeedsDecision)
        XCTAssertEqual(listed[0].displayDecisionReason, "执行者已释放任务，等待机主决定")

        let seats = [
            SupervisorSeat(
                id: "agy",
                name: "AGY",
                presenceState: "online",
                lastActionAt: nil,
                currentTask: SupervisorCurrentTask(
                    id: "t-pending-1",
                    title: "重复的待决单",
                    status: "needs_decision",
                    claimedAt: nil,
                    leaseExpiresAt: nil,
                    lastProgressAt: nil
                ),
                queuedCount: 0
            ),
            SupervisorSeat(
                id: "codex",
                name: "Codex",
                presenceState: "online",
                lastActionAt: nil,
                currentTask: SupervisorCurrentTask(
                    id: "t-pending-2",
                    title: "席位里的待决单",
                    status: "needs_decision",
                    claimedAt: nil,
                    leaseExpiresAt: nil,
                    lastProgressAt: nil,
                    version: 3,
                    decisionReason: "no_reviewer"
                ),
                queuedCount: 0
            ),
        ]

        let merged = SupervisorDecisionTask.mergePendingDecisions(listed: listed, seats: seats)
        XCTAssertEqual(merged.count, 2)
        XCTAssertEqual(merged[0].id, "t-pending-1")
        XCTAssertEqual(merged[0].title, "云端待决单")
        XCTAssertEqual(merged[0].version, 5)
        XCTAssertEqual(merged[1].id, "t-pending-2")
        XCTAssertEqual(merged[1].displayDecisionReason, "未指定审查者，等待机主决定")
    }

    func testParseDecisionResultRejectsFailureAndMissingState() throws {
        let okDict: [String: Any] = [
            "ok": true,
            "state": "done",
            "task": [
                "task_id": "t1",
                "title": "单1",
                "state": "done",
                "version": 8,
            ] as [String: Any],
        ]
        let result = try SupervisorDecisionInput.parseDecisionResult(fallbackTaskID: "t1", dict: okDict)
        XCTAssertEqual(result.taskId, "t1")
        XCTAssertEqual(result.state, "done")
        XCTAssertEqual(result.task?.displayStateLabel, "已完成")
        XCTAssertEqual(result.task?.isNeedsDecision, false)

        XCTAssertThrowsError(try SupervisorDecisionInput.parseDecisionResult(
            fallbackTaskID: "t1",
            dict: ["ok": false, "error": "权限不足"]
        )) { error in
            XCTAssertEqual(error.localizedDescription, "权限不足")
        }

        XCTAssertThrowsError(try SupervisorDecisionInput.parseDecisionResult(
            fallbackTaskID: "t1",
            dict: ["ok": true]
        )) { error in
            XCTAssertTrue(error.localizedDescription.contains("状态"))
        }
    }

    func testMcpErrorLocalizedDescriptionExposesRealPlatformError() {
        let error: Error = McpError.serverError("任务当前状态是已完成，不需要决定")
        XCTAssertEqual(error.localizedDescription, "任务当前状态是已完成，不需要决定")
    }

    @MainActor
    func testProviderLoadsPendingDecisionsAndCallsDecideTask() async throws {
        var recordedCalls: [(String, [String: Any])] = []
        var decideShouldFail = false
        var currentState = "needs_decision"

        let client = McpClient(
            endpoint: URL(string: "https://example.invalid/api/open/v1/mcp")!,
            tokenProvider: { "owner-test-token" },
            localHandler: { bodyData, _ in
                let req = try JSONSerialization.jsonObject(with: bodyData) as! [String: Any]
                let params = req["params"] as! [String: Any]
                let name = params["name"] as! String
                let args = (params["arguments"] as? [String: Any]) ?? [:]
                recordedCalls.append((name, args))

                switch name {
                case "supervision_card":
                    return Self.envelope(json: [
                        "cards": [["agent_id": "agy", "name": "AGY", "queued_count": 1]]
                    ])
                case "list_tasks":
                    let tasks: [[String: Any]] = currentState == "needs_decision" ? [[
                        "task_id": "e298",
                        "title": "待裁定云端任务",
                        "state": "needs_decision",
                        "assignee_name": "AGY",
                        "round": 1,
                        "max_rounds": 3,
                        "decision_reason": "released",
                        "version": 6,
                    ]] : []
                    return Self.envelope(json: ["tasks": tasks])
                case "decide_task":
                    if decideShouldFail {
                        return Self.errorEnvelope(message: "任务当前状态是已完成，不需要决定")
                    }
                    let action = args["action"] as? String ?? ""
                    currentState = action == "done" ? "done" : "cancelled"
                    return Self.envelope(json: [
                        "ok": true,
                        "state": currentState,
                        "task": [
                            "task_id": args["task_id"] as? String ?? "e298",
                            "title": "待裁定云端任务",
                            "state": currentState,
                            "version": 7,
                        ] as [String: Any],
                    ])
                default:
                    return Self.envelope(json: [:])
                }
            }
        )

        let provider = PlatformSupervisorProvider(client: client, channelID: "ch-v5")
        let viewModel = SupervisorDashboardViewModel(provider: provider)

        await viewModel.refresh()
        XCTAssertEqual(viewModel.pendingDecisions.count, 1)
        XCTAssertEqual(viewModel.summary.needsDecisionTasks, 1)

        // 执行 done 裁定后，ViewModel 应即时刷新看板，待决项归零。
        let doneResult = try await viewModel.decideTask(
            taskID: "e298",
            action: .done,
            reason: "双端验证通过",
            expectedVersion: 6
        )
        XCTAssertEqual(doneResult.state, "done")
        XCTAssertEqual(viewModel.pendingDecisions.count, 0)
        XCTAssertEqual(viewModel.summary.needsDecisionTasks, 0)

        let decideCall = recordedCalls.last { $0.0 == "decide_task" }
        XCTAssertEqual(decideCall?.1["task_id"] as? String, "e298")
        XCTAssertEqual(decideCall?.1["action"] as? String, "done")
        XCTAssertEqual(decideCall?.1["reason"] as? String, "双端验证通过")
        XCTAssertEqual(decideCall?.1["expected_version"] as? Int, 6)

        // 失败时必须透传平台真实错误，不得假成功。
        decideShouldFail = true
        do {
            _ = try await provider.decideTask(
                taskID: "e298",
                action: .cancel,
                reason: "重复裁定",
                expectedVersion: 7
            )
            XCTFail("platform error must propagate")
        } catch {
            XCTAssertTrue(error.localizedDescription.contains("任务当前状态是已完成，不需要决定"))
        }
    }

    func testTaskDiffParsingTruncationFallbackAndLineKinds() throws {
        let dict: [String: Any] = [
            "ok": true,
            "task_id": "t-diff",
            "review_task_id": "r-diff",
            "review_state": "queued",
            "task_state": "reviewing",
            "task_version": 4,
            "repo": "huaerdaidai-gif/wherevercode-agent",
            "base": "main",
            "head": "abcdef123456",
            "source": "platform_patch",
            "source_label": "平台本地 Patch 兜底",
            "fallback_reason": "未配置 V5_GITHUB_TOKEN",
            "can_submit_verdict": true,
            "can_decide": false,
            "total_files": 2,
            "returned_files": 1,
            "files_truncated": true,
            "total_additions": 3,
            "total_deletions": 1,
            "truncated": true,
            "truncation_reason": "patch 超过截断阈值",
            "files": [[
                "filename": "ios/App.swift",
                "status": "modified",
                "additions": 3,
                "deletions": 1,
                "patch": "@@ -1,2 +1,3 @@\n-let old = 1\n+let new = 2\n context",
                "patch_truncated": true,
                "patch_total_chars": 2000,
                "patch_returned_chars": 1000,
                "binary_or_omitted": false,
            ]],
        ]
        let parsed = try SupervisorTaskDiff.parse(fallbackTaskID: "t-diff", dict: dict)
        XCTAssertEqual(parsed.source, .platformPatch)
        XCTAssertEqual(parsed.sourceLabel, "平台本地 Patch 兜底")
        XCTAssertTrue(parsed.truncated)
        XCTAssertTrue(parsed.canSubmitVerdict)
        XCTAssertEqual(parsed.files.count, 1)
        let lines = parsed.files[0].parsedLines
        XCTAssertEqual(lines.map(\.kind), [.hunk, .removed, .added, .context])
    }

    @MainActor
    func testProviderLoadsDiffAndSubmitsReviewVerdict() async throws {
        var recordedCalls: [(String, [String: Any])] = []
        let client = McpClient(
            endpoint: URL(string: "https://example.invalid/api/open/v1/mcp")!,
            tokenProvider: { "rev-test-token" },
            localHandler: { bodyData, _ in
                let req = try JSONSerialization.jsonObject(with: bodyData) as! [String: Any]
                let params = req["params"] as! [String: Any]
                let name = params["name"] as! String
                let args = (params["arguments"] as? [String: Any]) ?? [:]
                recordedCalls.append((name, args))

                switch name {
                case "get_task_diff":
                    return Self.envelope(json: [
                        "ok": true,
                        "task_id": "t-1",
                        "review_task_id": "r-1",
                        "review_state": "queued",
                        "task_state": "reviewing",
                        "source": "github_compare",
                        "can_submit_verdict": true,
                        "files": [[
                            "filename": "a.swift",
                            "status": "added",
                            "additions": 1,
                            "deletions": 0,
                            "patch": "@@ -0,0 +1,1 @@\n+hello",
                        ]],
                    ])
                case "claim_task":
                    return Self.envelope(json: [
                        "execution_generation": 2,
                        "execution_nonce": "nonce-xyz",
                    ])
                case "submit_result":
                    return Self.envelope(json: [
                        "ok": true,
                        "state": "done",
                        "note": "结论已转给实现方，任务已打回返工。",
                    ])
                default:
                    return Self.envelope(json: ["cards": []])
                }
            }
        )
        let provider = PlatformSupervisorProvider(client: client, channelID: "ch-v5")
        let diff = try await provider.loadTaskDiff(taskID: "t-1", filename: nil)
        XCTAssertEqual(diff.source, .githubCompare)
        XCTAssertEqual(diff.files.first?.filename, "a.swift")

        let verdictResult = try await provider.submitReviewVerdict(
            reviewTaskID: "r-1",
            reviewState: "queued",
            verdict: .changesRequested,
            summary: "请补充边界单测"
        )
        XCTAssertEqual(verdictResult.verdict, .changesRequested)
        let submitCall = recordedCalls.last { $0.0 == "submit_result" }
        XCTAssertEqual(submitCall?.1["task_id"] as? String, "r-1")
        XCTAssertEqual(submitCall?.1["verdict"] as? String, "changes_requested")
        XCTAssertEqual(submitCall?.1["summary"] as? String, "请补充边界单测")
        XCTAssertEqual(submitCall?.1["execution_generation"] as? Int, 2)
        XCTAssertEqual(submitCall?.1["execution_nonce"] as? String, "nonce-xyz")
    }

    func testReviewVerdictInputValidationAndUnavailableDiff() throws {
        XCTAssertThrowsError(try SupervisorReviewVerdictInput.validateSummary("   \n  "))
        let approveArgs = try SupervisorReviewVerdictInput.buildSubmitVerdictArgs(
            reviewTaskID: "r-ok",
            verdict: .approve,
            rawSummary: "  LGTM，双端对齐  "
        )
        XCTAssertEqual(approveArgs["task_id"] as? String, "r-ok")
        XCTAssertEqual(approveArgs["verdict"] as? String, "approve")
        XCTAssertEqual(approveArgs["summary"] as? String, "LGTM，双端对齐")

        let reworkArgs = try SupervisorReviewVerdictInput.buildRequestReworkArgs(
            taskID: "t-rework",
            rawReason: "请补全空态提示",
            expectedVersion: 5
        )
        XCTAssertEqual(reworkArgs["task_id"] as? String, "t-rework")
        XCTAssertEqual(reworkArgs["reason"] as? String, "请补全空态提示")
        XCTAssertEqual(reworkArgs["expected_version"] as? Int, 5)

        let emptyDiff = try SupervisorTaskDiff.parse(fallbackTaskID: "t-empty", dict: [
            "ok": true,
            "task_id": "t-empty",
            "source": "unavailable",
            "fallback_reason": "平台未存本地 Patch",
            "files": [],
        ])
        XCTAssertEqual(emptyDiff.source, .unavailable)
        XCTAssertEqual(emptyDiff.files.count, 0)
        XCTAssertFalse(emptyDiff.truncated)
        XCTAssertEqual(emptyDiff.fallbackReason, "平台未存本地 Patch")

        let binaryDiff = try SupervisorTaskDiff.parse(fallbackTaskID: "t-bin", dict: [
            "ok": true,
            "task_id": "t-bin",
            "source": "github_compare",
            "files": [[
                "filename": "assets/icon.png",
                "status": "added",
                "additions": 0,
                "deletions": 0,
                "patch": "",
                "binary_or_omitted": true,
            ]],
        ])
        XCTAssertEqual(binaryDiff.files.count, 1)
        XCTAssertTrue(binaryDiff.files[0].binaryOrOmitted)
        XCTAssertTrue(binaryDiff.files[0].parsedLines.isEmpty)

        XCTAssertThrowsError(try SupervisorTaskDiff.parse(fallbackTaskID: "t-denied", dict: [
            "ok": false,
            "error": "权限不足：仅审查方或协调者可查看 diff",
        ])) { error in
            XCTAssertEqual(error.localizedDescription, "权限不足：仅审查方或协调者可查看 diff")
        }
    }

    private static func envelope(json: [String: Any]) -> Data {
        let textData = try! JSONSerialization.data(withJSONObject: json)
        let text = String(data: textData, encoding: .utf8)!
        let outer: [String: Any] = [
            "jsonrpc": "2.0",
            "id": "1",
            "result": [
                "isError": false,
                "content": [["type": "text", "text": text]],
            ] as [String: Any],
        ]
        return try! JSONSerialization.data(withJSONObject: outer)
    }

    private static func errorEnvelope(message: String) -> Data {
        let outer: [String: Any] = [
            "jsonrpc": "2.0",
            "id": "1",
            "result": [
                "isError": true,
                "content": [["type": "text", "text": message]],
            ] as [String: Any],
        ]
        return try! JSONSerialization.data(withJSONObject: outer)
    }
}
