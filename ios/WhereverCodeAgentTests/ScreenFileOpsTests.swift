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

    func testMkdirAndMoveSemantics() throws {
        let (_, ops) = try makeOps()
        guard case .success = ops.mkdir("a/b") else {
            return XCTFail("mkdir failed")
        }
        guard case .success = ops.mkdir("a/b") else {
            return XCTFail("mkdir existing dir must be idempotent")
        }
        _ = ops.write("a/b/x.txt", bytes: Data("x".utf8),
                      append: false, createDirs: false)
        if case .failure(let error) = ops.mkdir("a/b/x.txt") {
            XCTAssertEqual(error.code, "file_exists")
        } else { XCTFail("mkdir over file must fail") }
        if case .failure(let error) = ops.mkdir("../escape") {
            XCTAssertEqual(error.code, "file_bad_path")
        } else { XCTFail("mkdir escape must fail") }
        _ = ops.write("a/y.txt", bytes: Data("y".utf8),
                      append: false, createDirs: false)
        if case .failure(let error) = ops.move(
            "a/b/x.txt", to: "a/y.txt", overwrite: false) {
            XCTAssertEqual(error.code, "file_exists")
        } else { XCTFail("move without overwrite must fail") }
        guard case .success = ops.move(
            "a/b/x.txt", to: "a/y.txt", overwrite: true) else {
            return XCTFail("move overwrite failed")
        }
        XCTAssertFalse(ops.exists("a/b/x.txt"))
        guard case .success(let read) = ops.read(
            "a/y.txt", offset: 0, limit: 10) else {
            return XCTFail("read moved failed")
        }
        XCTAssertEqual(read.data, Data("x".utf8))
        if case .failure(let error) = ops.move(
            "a", to: "a/inner", overwrite: false) {
            XCTAssertEqual(error.code, "file_bad_path")
        } else { XCTFail("move into own subtree must fail") }
        if case .failure(let error) = ops.move(
            "a/y.txt", to: "nope/z.txt", overwrite: false) {
            XCTAssertEqual(error.code, "file_not_found")
        } else { XCTFail("move to missing parent must fail") }
        if case .failure(let error) = ops.move(
            "missing.txt", to: "a/z.txt", overwrite: false) {
            XCTAssertEqual(error.code, "file_not_found")
        } else { XCTFail("move missing source must fail") }
    }

    func testBoundedReadLargeFileOffsets() throws {
        let (root, ops) = try makeOps()
        let big = root.appendingPathComponent("big.bin")
        let payload = Data(repeating: 0x61, count: 200_000)
        try payload.write(to: big)
        guard case .success(let tail) = ops.read(
            "big.bin", offset: 199_990, limit: 32768) else {
            return XCTFail("tail read failed")
        }
        XCTAssertEqual(tail.data.count, 10)
        XCTAssertEqual(tail.size, 200_000)
        XCTAssertTrue(tail.eof)
        guard case .success(let capped) = ops.read(
            "big.bin", offset: 0, limit: 1_000_000) else {
            return XCTFail("capped read failed")
        }
        XCTAssertEqual(capped.data.count, ScreenFileOps.maxReadBytes)
        XCTAssertFalse(capped.eof)
        guard case .success(let beyond) = ops.read(
            "big.bin", offset: 200_000, limit: 10) else {
            return XCTFail("beyond read failed")
        }
        XCTAssertTrue(beyond.data.isEmpty)
        XCTAssertTrue(beyond.eof)
        if case .failure(let error) = ops.read(
            "big.bin", offset: -1, limit: 10) {
            XCTAssertEqual(error.code, "screen_bad_args")
        } else { XCTFail("negative offset must fail") }
    }

    func testResolveFailsClosedWhenSymlinkCheckThrows() throws {
        let (root, ops) = try makeOps()
        _ = ops.write("real.txt", bytes: Data("x".utf8),
                      append: false, createDirs: false)
        struct CheckFailed: Error {}
        let blind = ScreenFileOps(
            root: root,
            symlinkCheck: { _ in throw CheckFailed() })
        XCTAssertNil(blind.resolve("real.txt"))
        // Nonexistent path cannot be a symlink: still resolvable.
        XCTAssertNotNil(blind.resolve("new/file.txt"))
    }

    func testMoveAndDeleteFailClosedWhenEnumerationThrows() throws {
        let (root, ops) = try makeOps()
        _ = ops.write("src.txt", bytes: Data("s".utf8),
                      append: false, createDirs: false)
        guard case .success = ops.mkdir("dst") else {
            return XCTFail("mkdir dst failed")
        }
        _ = ops.write("dst/keep.txt", bytes: Data("k".utf8),
                      append: false, createDirs: false)
        struct ListFailed: Error {}
        let blind = ScreenFileOps(
            root: root,
            directoryLister: { _ in throw ListFailed() })
        if case .failure(let error) = blind.move(
            "src.txt", to: "dst", overwrite: true) {
            XCTAssertEqual(error.code, "file_permission_denied")
        } else { XCTFail("move must fail when enumeration throws") }
        XCTAssertTrue(ops.exists("src.txt"))
        XCTAssertTrue(ops.exists("dst/keep.txt"))
        if case .failure(let error) = blind.delete(
            "dst", recursive: false) {
            XCTAssertEqual(error.code, "file_permission_denied")
        } else { XCTFail("delete must fail when enumeration throws") }
        XCTAssertTrue(ops.exists("dst/keep.txt"))
    }

    func testReadAndShareFailClosedWhenSizeThrows() throws {
        let (root, ops) = try makeOps()
        _ = ops.write("a.txt", bytes: Data("hi".utf8),
                      append: false, createDirs: false)
        struct SizeFailed: Error {}
        let blind = ScreenFileOps(
            root: root,
            fileSize: { _ in throw SizeFailed() })
        if case .failure(let error) = blind.read(
            "a.txt", offset: 0, limit: 10) {
            XCTAssertEqual(error.code, "file_permission_denied")
        } else { XCTFail("read must fail when size throws") }
        if case .failure(let error) = blind.shareTarget("a.txt") {
            XCTAssertEqual(error.code, "file_permission_denied")
        } else { XCTFail("shareTarget must fail when size throws") }
    }
}
