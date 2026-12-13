import XCTest
@testable import WhereverCodeAgent

final class DmMiddlePresentationTests: XCTestCase {

    func testFoldLabelIsOneLineWithElapsedSeconds() {
        XCTAssertEqual(
            DmMiddlePresentation.foldLabel(elapsedSeconds: 12, stepCount: 3),
            "已处理 12s ›"
        )
        XCTAssertEqual(
            DmMiddlePresentation.foldLabel(elapsedSeconds: 65, stepCount: 3),
            "已处理 1m 5s ›"
        )
    }

    func testFoldLabelHidesWithoutStepsAndNeverInventsDuration() {
        XCTAssertNil(DmMiddlePresentation.foldLabel(elapsedSeconds: 12, stepCount: 0))
        XCTAssertEqual(
            DmMiddlePresentation.foldLabel(elapsedSeconds: 0, stepCount: 2),
            "已处理 2 步 ›"
        )
    }

    func testStatusTagLocalizesAndNeverExposesInternalFields() {
        XCTAssertEqual(DmMiddlePresentation.statusTag(rawState: "working"), "进行中")
        XCTAssertEqual(DmMiddlePresentation.statusTag(rawState: "completed"), "已完成")
        XCTAssertEqual(DmMiddlePresentation.statusTag(rawState: "paused"), "已暂停")
        // 未知内部状态宁可不显示，也不原样外露。
        XCTAssertNil(DmMiddlePresentation.statusTag(rawState: "P0"))
        XCTAssertNil(DmMiddlePresentation.statusTag(rawState: "some_internal_state"))
        XCTAssertNil(DmMiddlePresentation.statusTag(rawState: nil))
    }

    func testArtifactChipsDedupeKeepOrderAndLabelKind() {
        let chips = DmMiddlePresentation.artifactChips(
            fileNames: ["out/report.md", "report.md", "  ", "shot.PNG", "data.csv"]
        )
        XCTAssertEqual(chips.map(\.fileName), ["report.md", "shot.PNG", "data.csv"])
        XCTAssertEqual(chips.map(\.kindLabel), ["文档", "图片", "表格"])
    }

    func testBottomActionsKeepFixedOrderAndDropUnsupported() {
        let actions = DmMiddlePresentation.bottomActions(supported: [.share, .copy])
        XCTAssertEqual(actions, [.copy, .share])
    }

    func testOneUserMessageMapsToOneReplyCard() {
        struct Card { let turn: String; let task: String? }
        let cards = [
            Card(turn: "t1", task: "task-a"),
            Card(turn: "t1", task: "task-a"),
            Card(turn: "t2", task: "task-a"),
            Card(turn: "t3", task: nil),
            Card(turn: "t4", task: "task-b"),
        ]
        let deduped = DmMiddlePresentation.dedupeTurnCards(
            cards, turnId: { $0.turn }, taskId: { $0.task }
        )
        XCTAssertEqual(deduped.map(\.turn), ["t1", "t3", "t4"])
    }

    func testArtifactFileNamesExtractedFromResultTextDeduped() {
        let names = DmMiddlePresentation.artifactFileNames(
            in: "已交付 out/report.md 与 shot.png，report.md 重复，普通词不算"
        )
        XCTAssertEqual(names, ["report.md", "shot.png"])
        XCTAssertEqual(DmMiddlePresentation.artifactFileNames(in: nil), [])
        XCTAssertEqual(DmMiddlePresentation.statusTag(rawState: "done"), "已完成")
    }

    func testPlanNeverShowsWorkingCardOrResidentButtons() {
        let plan = DmMiddlePresentation.plan(
            elapsedSeconds: 8,
            stepCount: 2,
            rawState: "working",
            artifactFileNames: ["a.md"],
            supportedActions: [.copy]
        )
        XCTAssertFalse(plan.showWorkingTaskCard)
        XCTAssertFalse(plan.showResidentTaskButtons)
        XCTAssertEqual(plan.statusTag, "进行中")
        XCTAssertTrue(plan.foldLabel?.hasPrefix("已处理 8s") == true)
    }
}
