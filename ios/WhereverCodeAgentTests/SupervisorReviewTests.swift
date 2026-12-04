// WhereverCode Agent — iOS tests
//
// 监督页审查动作（代审入口：list_tasks(kind=review) -> claim_task -> submit_result(verdict)）双端对等单测：
// - 参数严格白名单与空白意见/缺凭证拒绝
// - 审查子单挑选状态机（优先 queued，其次 claimed，忽略 done/cancelled，无活跃子单报错）
// - pendingReviews 合并去重与非 reviewing 过滤
// - PlatformSupervisorProvider 端到端 mock（approve & changes_requested、缺 nonce 中断不发 submit_result、平台真实错误透传）
// - SupervisorDashboardViewModel 代审成功后自动刷新看板

import Foundation
import XCTest
@testable import WhereverCodeAgent

final class SupervisorReviewTests: XCTestCase {

    func testBuildSubmitVerdictArgumentsEnforcesWhitelistAndRejectsInvalidInputs() throws {
        let args = try SupervisorReviewInput.buildSubmitVerdictArguments(
            reviewTaskID: "rev-101",
            verdict: .approve,
            rawFeedback: "  代码与测试核验通过  ",
            executionGeneration: 2,
            executionNonce: "nonce-abc123",
            expectedVersion: 4
        )
        XCTAssertEqual(args["task_id"] as? String, "rev-101")
        XCTAssertEqual(args["verdict"] as? String, "approve")
        XCTAssertEqual(args["summary"] as? String, "代码与测试核验通过")
        XCTAssertEqual(args["execution_generation"] as? Int, 2)
        XCTAssertEqual(args["execution_nonce"] as? String, "nonce-abc123")
        XCTAssertEqual(args["expected_version"] as? Int, 4)
        XCTAssertEqual(args.count, 6)

        let changesArgs = try SupervisorReviewInput.buildSubmitVerdictArguments(
            reviewTaskID: "rev-102",
            verdict: .changesRequested,
            rawFeedback: "缺少边界测试",
            executionGeneration: 1,
            executionNonce: "nonce-xyz",
            expectedVersion: nil
        )
        XCTAssertEqual(changesArgs["verdict"] as? String, "changes_requested")
        XCTAssertNil(changesArgs["expected_version"])
        XCTAssertEqual(changesArgs.count, 5)

        XCTAssertThrowsError(try SupervisorReviewInput.buildSubmitVerdictArguments(
            reviewTaskID: "rev-101",
            verdict: .approve,
            rawFeedback: "   ",
            executionGeneration: 1,
            executionNonce: "nonce"
        )) { error in
            XCTAssertTrue(error.localizedDescription.contains("审查意见"))
        }

        XCTAssertThrowsError(try SupervisorReviewInput.buildSubmitVerdictArguments(
            reviewTaskID: "rev-101",
            verdict: .approve,
            rawFeedback: "ok",
            executionGeneration: 0,
            executionNonce: "nonce"
        )) { error in
            XCTAssertTrue(error.localizedDescription.contains("execution_generation"))
        }

        XCTAssertThrowsError(try SupervisorReviewInput.buildSubmitVerdictArguments(
            reviewTaskID: "rev-101",
            verdict: .approve,
            rawFeedback: "ok",
            executionGeneration: 1,
            executionNonce: "  "
        )) { error in
            XCTAssertTrue(error.localizedDescription.contains("execution_nonce"))
        }
    }

    func testPickActiveReviewSubtaskPrefersQueuedThenClaimedAndRejectsTerminalOnly() throws {
        let subtasks = [
            SupervisorReviewSubtask(id: "rev-old-done", kind: "review", state: "done", round: 1),
            SupervisorReviewSubtask(id: "rev-cancelled", kind: "review", state: "cancelled", round: 2),
            SupervisorReviewSubtask(id: "rev-claimed-r2", kind: "review", state: "claimed", round: 2),
            SupervisorReviewSubtask(id: "rev-queued-r3", kind: "review", state: "queued", round: 3),
        ]
        XCTAssertEqual(try SupervisorReviewInput.pickActiveReviewSubtask(from: subtasks).id, "rev-queued-r3")

        let onlyClaimed = [
            SupervisorReviewSubtask(id: "rev-old-done", kind: "review", state: "done", round: 1),
            SupervisorReviewSubtask(id: "rev-claimed-r2", kind: "review", state: "claimed", round: 2),
        ]
        XCTAssertEqual(try SupervisorReviewInput.pickActiveReviewSubtask(from: onlyClaimed).id, "rev-claimed-r2")

        XCTAssertThrowsError(try SupervisorReviewInput.pickActiveReviewSubtask(from: [
            SupervisorReviewSubtask(id: "rev-done", kind: "review", state: "done", round: 1),
            SupervisorReviewSubtask(id: "rev-cancelled", kind: "review", state: "cancelled", round: 2),
        ])) { error in
            XCTAssertTrue(error.localizedDescription.contains("未找到"))
        }
    }

    func testMergePendingReviewsDeduplicatesAndFiltersNonReviewing() {
        let listed = SupervisorDecisionTask.list(from: [
            "tasks": [
                ["task_id": "w-rev-1", "title": "云端待审单", "state": "reviewing", "assignee_name": "AGY", "reviewer_name": "Muse", "version": 4] as [String: Any],
                ["task_id": "w-done", "title": "已完成单", "state": "done", "version": 5] as [String: Any],
            ]
        ])
        let seats = [
            SupervisorSeat(
                id: "agy",
                name: "AGY",
                presenceState: "online",
                lastActionAt: Date(),
                currentTask: SupervisorCurrentTask(
                    id: "w-rev-1",
                    title: "云端待审单",
                    status: "reviewing",
                    claimedAt: nil,
                    leaseExpiresAt: nil,
                    lastProgressAt: nil,
                    version: 4
                ),
                queuedCount: 0
            ),
            SupervisorSeat(
                id: "codex",
                name: "Codex",
                presenceState: "online",
                lastActionAt: Date(),
                currentTask: SupervisorCurrentTask(
                    id: "w-rev-2",
                    title: "席位待审单",
                    status: "reviewing",
                    claimedAt: nil,
                    leaseExpiresAt: nil,
                    lastProgressAt: nil,
                    version: 3
                ),
                queuedCount: 0
            ),
        ]
        let merged = SupervisorDecisionTask.mergePendingReviews(listed: listed, seats: seats)
        XCTAssertEqual(merged.map(\.id), ["w-rev-1", "w-rev-2"])
        XCTAssertTrue(merged.allSatisfy { $0.isReviewing && $0.isActionable })
    }

    @MainActor
    func testProviderAndViewModelSubmitReviewVerdictEndToEndAndErrorPropagation() async throws {
        var recordedCalls: [(String, [String: Any])] = []
        var workState = "reviewing"
        var claimOmitNonce = false
        var submitStaleError = false

        let client = McpClient(
            endpoint: URL(string: "https://example.invalid/api/open/v1/mcp")!,
            tokenProvider: { "owner-test-token" },
            localHandler: { body, _ in
                let req = try JSONSerialization.jsonObject(with: body) as! [String: Any]
                let params = req["params"] as! [String: Any]
                let name = params["name"] as! String
                let args = (params["arguments"] as? [String: Any]) ?? [:]
                recordedCalls.append((name, args))

                switch name {
                case "supervision_card":
                    return Self.envelope(json: [
                        "cards": [["agent_id": "agy", "name": "AGY", "queued_count": 0]]
                    ])
                case "list_tasks":
                    if args["kind"] as? String == "review" {
                        return Self.envelope(json: [
                            "tasks": [
                                ["task_id": "rev-old", "parent_id": "work-05a1", "kind": "review", "state": "done", "round": 1, "version": 3] as [String: Any],
                                ["task_id": "rev-active", "parent_id": "work-05a1", "kind": "review", "state": "queued", "round": 2, "version": 2] as [String: Any],
                            ]
                        ])
                    }
                    if args["state"] as? String == "reviewing" {
                        let tasks: [[String: Any]] = workState == "reviewing" ? [[
                            "task_id": "work-05a1",
                            "title": "待审任务",
                            "state": "reviewing",
                            "assignee_name": "AGY",
                            "reviewer_name": "Muse",
                            "version": 5,
                        ]] : []
                        return Self.envelope(json: ["tasks": tasks])
                    }
                    return Self.envelope(json: ["tasks": []])
                case "claim_task":
                    if claimOmitNonce {
                        return Self.envelope(json: [
                            "task": ["task_id": "rev-active", "version": 3] as [String: Any],
                            "lease_seconds": 7200,
                            "execution_generation": 1,
                        ])
                    }
                    return Self.envelope(json: [
                        "task": ["task_id": "rev-active", "version": 3] as [String: Any],
                        "lease_seconds": 7200,
                        "execution_generation": 2,
                        "execution_nonce": "nonce-998877",
                    ])
                case "submit_result":
                    if submitStaleError {
                        return Self.errorEnvelope(message: "本审查单绑定的提交已变更：旧审查结论已失效，拒绝迟到结论")
                    }
                    let verdict = args["verdict"] as? String ?? ""
                    workState = verdict == "approve" ? "approved" : "queued"
                    let note = verdict == "approve" ? "结论已记录，团队流程会据此继续。" : "结论已转给实现方，任务已打回返工。"
                    return Self.envelope(json: ["ok": true, "state": "done", "note": note])
                default:
                    return Self.envelope(json: [:])
                }
            }
        )

        let provider = PlatformSupervisorProvider(client: client, channelID: "ch-v5")
        let viewModel = SupervisorDashboardViewModel(provider: provider)

        await viewModel.refresh()
        XCTAssertEqual(viewModel.pendingReviews.count, 1)
        XCTAssertEqual(viewModel.summary.reviewingTasks, 1)
        XCTAssertEqual(viewModel.actionableTasks.map(\.id), ["work-05a1"])

        // 1) approve 经 ViewModel 触发，自动刷新看板
        recordedCalls.removeAll()
        let approveResult = try await viewModel.submitReviewVerdict(
            workTaskID: "work-05a1",
            verdict: .approve,
            feedback: "核验通过，可以收口"
        )
        XCTAssertEqual(approveResult.reviewTaskId, "rev-active")
        XCTAssertEqual(approveResult.verdict, .approve)
        XCTAssertEqual(approveResult.executionGeneration, 2)
        XCTAssertEqual(viewModel.pendingReviews.count, 0)
        XCTAssertEqual(viewModel.summary.reviewingTasks, 0)

        let submitCall = recordedCalls.first { $0.0 == "submit_result" }
        XCTAssertEqual(submitCall?.1["task_id"] as? String, "rev-active")
        XCTAssertEqual(submitCall?.1["verdict"] as? String, "approve")
        XCTAssertEqual(submitCall?.1["summary"] as? String, "核验通过，可以收口")
        XCTAssertEqual(submitCall?.1["execution_generation"] as? Int, 2)
        XCTAssertEqual(submitCall?.1["execution_nonce"] as? String, "nonce-998877")
        XCTAssertEqual(submitCall?.1["expected_version"] as? Int, 3)

        // 2) changes_requested
        recordedCalls.removeAll()
        let changesResult = try await provider.submitReviewVerdict(
            workTaskID: "work-05a1",
            verdict: .changesRequested,
            feedback: "请补齐错误透传测试"
        )
        XCTAssertEqual(changesResult.verdict, .changesRequested)
        XCTAssertEqual(recordedCalls.map(\.0), ["list_tasks", "claim_task", "submit_result"])
        XCTAssertEqual(recordedCalls[2].1["verdict"] as? String, "changes_requested")

        // 3) 缺 execution_nonce 必须中止，不得发送 submit_result
        recordedCalls.removeAll()
        claimOmitNonce = true
        do {
            _ = try await provider.submitReviewVerdict(
                workTaskID: "work-05a1",
                verdict: .approve,
                feedback: "重试"
            )
            XCTFail("missing execution_nonce must abort before submit_result")
        } catch {
            XCTAssertTrue(error.localizedDescription.contains("execution_nonce"))
        }
        XCTAssertEqual(recordedCalls.map(\.0), ["list_tasks", "claim_task"])

        // 4) 平台 stale_review 报错必须原样透传
        recordedCalls.removeAll()
        claimOmitNonce = false
        submitStaleError = true
        do {
            _ = try await provider.submitReviewVerdict(
                workTaskID: "work-05a1",
                verdict: .approve,
                feedback: "迟到结论"
            )
            XCTFail("stale_review error must propagate")
        } catch {
            XCTAssertTrue(error.localizedDescription.contains("旧审查结论已失效"))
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
