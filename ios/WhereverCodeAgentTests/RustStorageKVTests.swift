import XCTest
@testable import WhereverCodeAgent

/// wc-storage KV 双写/回退负例：fake 后端钉新旧并存语义，
/// 原生不可用时旧 SQLite 路径必须完整可用。
final class RustStorageKVTests: XCTestCase {
    private final class FakeRustKV: RustKVBackend {
        var values: [String: String] = [:]
        var failAll = false
        var rejectedKeys: Set<String> = []

        func rustGet(namespace: String, key: String) throws -> String? {
            if failAll || rejectedKeys.contains(key) {
                throw RustStorageError.unavailable
            }
            return values["\(namespace)/\(key)"]
        }

        func rustSet(namespace: String, key: String, value: String?) throws {
            if failAll || rejectedKeys.contains(key) {
                throw RustStorageError.unavailable
            }
            values["\(namespace)/\(key)"] = value
        }
    }

    private func makeKV(rust: RustKVBackend?) throws -> KeyValueStore {
        let db = try SQLiteDatabase.inMemory()
        try db.execute(
            "CREATE TABLE IF NOT EXISTS kv (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        return KeyValueStore(db: db, rust: rust)
    }

    func testDualWriteAndRustPrimaryRead() throws {
        let rust = FakeRustKV()
        let kv = try makeKV(rust: rust)
        XCTAssertTrue(kv.rustStorageActive)
        try kv.set("profile.nickname", "wesly")
        XCTAssertEqual(rust.values["kv/profile.nickname"], "wesly")
        // 新路径命中优先于旧表对照值。
        rust.values["kv/profile.nickname"] = "rust"
        XCTAssertEqual(try kv.get("profile.nickname"), "rust")
        // 重复写覆盖、删除双删。
        try kv.set("profile.nickname", "again")
        XCTAssertEqual(try kv.get("profile.nickname"), "again")
        try kv.set("profile.nickname", nil)
        XCTAssertNil(rust.values["kv/profile.nickname"])
        XCTAssertNil(try kv.get("profile.nickname"))
    }

    func testLegacyReadThroughBackfillsRust() throws {
        let rust = FakeRustKV()
        let kv = try makeKV(rust: rust)
        // 旧数据只在 SQLite：读穿并回填新路径。
        let legacyOnly = try makeKV(rust: nil)
        try legacyOnly.set("chat.currentSessionId", "s1")
        // 同库对照用 fake 预置缺失 + kv 旧表写入模拟迁移前数据。
        try kv.set("k", "v")
        rust.values.removeAll()
        XCTAssertEqual(try kv.get("k"), "v")
        XCTAssertEqual(rust.values["kv/k"], "v")
    }

    func testNativeUnavailableFallsBackToLegacy() throws {
        let rust = FakeRustKV()
        rust.failAll = true
        let kv = try makeKV(rust: rust)
        try kv.set("a", "1")
        XCTAssertEqual(try kv.get("a"), "1")
        try kv.setAtomically([(key: "x", value: "1"), (key: "y", value: "2")])
        XCTAssertEqual(try kv.get("x"), "1")
        XCTAssertEqual(try kv.get("y"), "2")
    }

    func testRejectedKeyFallsBackPerKey() throws {
        let rust = FakeRustKV()
        rust.rejectedKeys = ["bad/key"]
        let kv = try makeKV(rust: rust)
        try kv.set("bad/key", "legacy")
        try kv.set("good", "rust")
        XCTAssertEqual(try kv.get("bad/key"), "legacy")
        XCTAssertEqual(rust.values["kv/good"], "rust")
    }

    func testNoRustBackendIsPureLegacy() throws {
        let kv = try makeKV(rust: nil)
        XCTAssertFalse(kv.rustStorageActive)
        try kv.set("a", "1")
        XCTAssertEqual(try kv.get("a"), "1")
        XCTAssertNil(try kv.get("missing"))
    }
}
