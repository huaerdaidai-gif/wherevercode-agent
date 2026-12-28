import XCTest
@testable import WhereverCodeAgent

/// iOS mirror of Android ScreenClipboardFilesTest (965): path fence,
/// chunked write/read, share target and confirmation gate.
final class ScreenFileOpsTests: XCTestCase {

    private func makeOps() throws -> (URL, ScreenFileOps) {
        let root = FileManager.default.temporaryDirectory
            .appendingPathComponent("screen-files-\(UUID().uuidString)")
        try FileManager.default.createDirectory(
            at: root, withIntermediateDirectories: true)
        return (root, ScreenFileOps(root: root))
    }

    func testPathFenceRefusesAbsoluteAndEscape() throws {
        let (_, ops) = try makeOps()
        XCTAssertNil(ops.resolve("/etc/passwd"))
        XCTAssertNil(ops.resolve("../outside"))
        XCTAssertNil(ops.resolve("a/../../outside"))
        XCTAssertNotNil(ops.resolve("a/b.txt"))
        XCTAssertNotNil(ops.resolve(""))
    }

    func testWriteAppendReadRoundtripAndShareTarget() throws {
        let (_, ops) = try makeOps()
        guard case .success = ops.write(
            "docs/a.txt", bytes: Data("hi".utf8),
            append: false, createDirs: true) else {
            return XCTFail("write failed")
        }
        guard case .success(let size) = ops.write(
            "docs/a.txt", bytes: Data("!".utf8),
            append: true, createDirs: true) else {
            return XCTFail("append failed")
        }
        XCTAssertEqual(size, 3)
        guard case .success(let read) = ops.read("docs/a.txt", offset: 0, limit: 2)
        else { return XCTFail("read failed") }
        XCTAssertEqual(read.data, Data("hi".utf8))
        XCTAssertFalse(read.eof)
        guard case .success(let plan) = ops.shareTarget("docs/a.txt")
        else { return XCTFail("shareTarget failed") }
        XCTAssertEqual(plan.name, "a.txt")
        XCTAssertEqual(plan.size, 3)
        XCTAssertEqual(plan.mime, "text/plain")
        if case .failure(let error) = ops.shareTarget("docs") {
            XCTAssertEqual(error.code, "file_is_dir")
        } else { XCTFail("directory share must fail") }
        if case .failure(let error) = ops.shareTarget("../x.txt") {
            XCTAssertEqual(error.code, "file_bad_path")
        } else { XCTFail("escape share must fail") }
    }

    func testConfirmationGateDangerousOnly() {
        func req(_ action: String, target: Bool = false,
                 dest: Bool = false, overwrite: Bool = false,
                 append: Bool = false) -> Bool {
            ScreenFileConfirmGate.required(
                action: action, targetExists: target,
                destExists: dest, overwrite: overwrite, append: append)
        }
        XCTAssertTrue(req("screen_file_share"))
        XCTAssertTrue(req("screen_file_delete"))
        XCTAssertTrue(req("screen_file_move", dest: true, overwrite: true))
        XCTAssertFalse(req("screen_file_move", dest: true))
        XCTAssertTrue(req("screen_file_write", target: true))
        XCTAssertFalse(req("screen_file_write", target: true, append: true))
        XCTAssertFalse(req("screen_file_write"))
        XCTAssertFalse(req("screen_file_list"))
        XCTAssertFalse(req("screen_file_read", target: true))
    }

    func testDeleteGuards() throws {
        let (_, ops) = try makeOps()
        _ = ops.write("d/x.txt", bytes: Data("x".utf8),
                      append: false, createDirs: true)
        if case .failure(let error) = ops.delete("d", recursive: false) {
            XCTAssertEqual(error.code, "file_not_empty")
        } else { XCTFail("non-empty delete must fail") }
        if case .failure(let error) = ops.delete("", recursive: true) {
            XCTAssertEqual(error.code, "file_bad_path")
        } else { XCTFail("root delete must fail") }
        guard case .success = ops.delete("d", recursive: true) else {
            return XCTFail("recursive delete failed")
        }
    }
}
