import XCTest
@testable import WhereverCodeAgent

final class TaskStateMachineTests: XCTestCase {
    func testTenCanonicalStatesAndPauseAsBoolean() {
        let expected = [
            "queued", "assigned", "working", "blocked", "review",
            "rework", "requeued", "completed", "failed", "cancelled"
        ]
        XCTAssertEqual(TaskStates.canonicalStates, expected)
        XCTAssertFalse(TaskStates.canonicalStates.contains("paused"), "pause 必须作为独立布尔标志位，不得成为第 11 个主状态")
    }

    func testValidAndInvalidTransitions() throws {
        XCTAssertNoThrow(try TaskStates.validateTransition(from: "queued", to: "assigned"))
        XCTAssertNoThrow(try TaskStates.validateTransition(from: "working", to: "review"))
        XCTAssertNoThrow(try TaskStates.validateTransition(from: "review", to: "rework"))
        XCTAssertNoThrow(try TaskStates.validateTransition(from: "review", to: "completed"))
        XCTAssertThrowsError(try TaskStates.validateTransition(from: "completed", to: "working"))
    }

    func testPausedRawStateMapsToWorkingWithIsPausedTrue() throws {
        let mapped = try TaskStates.mapToCanonical(system: "v5", rawState: "paused")
        XCTAssertEqual(mapped.state, "working")
        XCTAssertTrue(mapped.isPaused)
        XCTAssertTrue(mapped.needsAttention)
    }

    func testTaskWorktreeFieldsAreOptionalAndIsolationIsParsedTolerantly() {
        let missing = AgentTask.from(dict: ["task_id": "v5-1", "title": "Build", "goal": "Goal"])
        XCTAssertEqual(missing?.id, "v5-1")
        XCTAssertEqual(missing?.worktreePath, nil)
        XCTAssertEqual(missing?.isolationStatus, nil)
        XCTAssertEqual(missing?.detail, "Goal")

        let present = AgentTask.from(dict: [
            "task_id": "v5-2", "worktree_path": "/tmp/isolated", "isolated": true
        ])
        XCTAssertEqual(present?.worktreePath, "/tmp/isolated")
        XCTAssertEqual(present?.isolationStatus, "已隔离")
    }

    func testTaskDiffParsingPreservesCountsSourceAndTruncation() {
        let payload: [String: Any] = [
            "task_id": "v5-2",
            "source": "github_compare",
            "source_label": "GitHub compare",
            "total_files": 13,
            "returned_files": 12,
            "files_truncated": true,
            "total_additions": 25,
            "total_deletions": 4,
            "truncated": true,
            "truncation_reason": "file_limit",
            "files": [[
                "filename": "src/Main.swift",
                "status": "modified",
                "additions": 5,
                "deletions": 1,
                "patch": "@@ -1 +1 @@",
                "patch_truncated": true,
                "patch_total_chars": 2200,
                "patch_returned_chars": 1000
            ]]
        ]
        let diff = AgentTaskDiff.from(dict: payload)
        XCTAssertEqual(diff?.source, "github_compare")
        XCTAssertEqual(diff?.sourceLabel, "GitHub compare")
        XCTAssertEqual(diff?.totalFiles, 13)
        XCTAssertEqual(diff?.returnedFiles, 12)
        XCTAssertTrue(diff?.filesTruncated ?? false)
        XCTAssertTrue(diff?.truncated ?? false)
        XCTAssertEqual(diff?.totalAdditions, 25)
        XCTAssertEqual(diff?.totalDeletions, 4)
        XCTAssertTrue(diff?.files.first?.patchTruncated ?? false)
        XCTAssertEqual(diff?.files.first?.patchReturnedChars, 1000)
    }
}
