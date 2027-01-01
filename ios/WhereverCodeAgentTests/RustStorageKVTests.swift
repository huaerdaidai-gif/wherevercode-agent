import XCTest
@testable import WhereverCodeAgent

/// wc-storage KV 双写/回退负例：fake 后端钉新旧并存语义，
/// 原生不可用时旧 SQLite 路径必须完整可用。
final class RustStorageKVTests: XCTestCase {
    private final class FakeRustKV: RustKVBackend {
        var values: [String: String] = [:]
        var failAll = false
        /// Write-only failure: reads keep succeeding (and keep
        /// serving the stale value) — the fail-write-then-recover
        /// shape `failAll` cannot express.
        var failWrites = false
        /// Read-only failure: writes still land — transient I/O
        /// shape where Rust may keep serving a stale value once
        /// reads recover.
        var failReads = false
        var failWriteKeys: Set<String> = []
        var rejectedKeys: Set<String> = []

        func rustGet(namespace: String, key: String) throws -> String? {
            if failAll || failReads || rejectedKeys.contains(key) {
                throw RustStorageError.unavailable
            }
            return values["\(namespace)/\(key)"]
        }

        func rustSet(namespace: String, key: String, value: String?) throws {
            if failAll || failWrites || failWriteKeys.contains(key)
                || rejectedKeys.contains(key) {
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

    private func makeKV(
        db: SQLiteDatabase, rust: RustKVBackend?
    ) -> KeyValueStore {
        KeyValueStore(db: db, rust: rust)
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

    func testFailedUpdateWriteThenRecoverDoesNotServeStaleRust() throws {
        let rust = FakeRustKV()
        let kv = try makeKV(rust: rust)
        try kv.set("k", "old")
        // 双写失败而读恢复成功：Rust 仍含旧值，不得被主读命中。
        rust.failWrites = true
        try kv.set("k", "new")
        rust.failWrites = false
        XCTAssertEqual(rust.values["kv/k"], "old")
        XCTAssertEqual(try kv.get("k"), "new")
        // 降级读已修复写回，Rust 与旧表重新一致。
        XCTAssertEqual(rust.values["kv/k"], "new")
        // 修复后解除降级：后续成功双写恢复 Rust 主读。
        try kv.set("k", "newer")
        XCTAssertEqual(try kv.get("k"), "newer")
    }

    func testFailedDeleteWriteThenRecoverDoesNotResurrect() throws {
        let rust = FakeRustKV()
        let kv = try makeKV(rust: rust)
        try kv.set("k", "old")
        rust.failWrites = true
        try kv.set("k", nil)
        rust.failWrites = false
        XCTAssertEqual(rust.values["kv/k"], "old")
        XCTAssertNil(try kv.get("k"))
        XCTAssertNil(rust.values["kv/k"])
    }

    func testAtomicPartialRustWriteFailureDegradesOnlyFailedKey() throws {
        let rust = FakeRustKV()
        let kv = try makeKV(rust: rust)
        try kv.setAtomically([(key: "x", value: "old-x"), (key: "y", value: "old-y")])
        // 原子批内仅 x 双写失败：x 降级旧表主读，y 保持 Rust 主读。
        rust.failWriteKeys = ["x"]
        try kv.setAtomically([(key: "x", value: "new-x"), (key: "y", value: "new-y")])
        rust.failWriteKeys = []
        XCTAssertEqual(rust.values["kv/x"], "old-x")
        XCTAssertEqual(rust.values["kv/y"], "new-y")
        XCTAssertEqual(try kv.get("x"), "new-x")
        XCTAssertEqual(try kv.get("y"), "new-y")
        XCTAssertEqual(rust.values["kv/x"], "new-x")
    }

    func testFailedBackfillDoesNotServeLaterStaleRust() throws {
        let rust = FakeRustKV()
        let kv = try makeKV(rust: rust)
        try kv.set("k", "legacy")
        rust.values.removeAll()
        // 读穿回填失败：该 key 降级，之后 Rust 出现旧值也不命中。
        rust.failWrites = true
        XCTAssertEqual(try kv.get("k"), "legacy")
        rust.failWrites = false
        rust.values["kv/k"] = "stale"
        XCTAssertEqual(try kv.get("k"), "legacy")
        XCTAssertEqual(rust.values["kv/k"], "legacy")
    }

    func testMakeDefaultRegistryIsolatesRoots() throws {
        let registry = RustStorageKVRegistry<FakeRustKV>()
        var factoryRoots: [String] = []
        let factory: (URL) -> FakeRustKV? = { root in
            factoryRoots.append(root.path)
            return FakeRustKV()
        }
        let rootA = URL(fileURLWithPath: "/tmp/wc-root-a")
        let rootB = URL(fileURLWithPath: "/tmp/wc-root-b")
        let a = registry.backend(for: rootA, factory: factory)
        // 同根的不同写法（`.` 段、尾斜杠）复用同一实例。
        let aAgain = registry.backend(
            for: URL(fileURLWithPath: "/tmp/./wc-root-a/"), factory: factory)
        let b = registry.backend(for: rootB, factory: factory)
        XCTAssertEqual(factoryRoots.count, 2)
        let backendA = try! XCTUnwrap(a)
        let backendB = try! XCTUnwrap(b)
        XCTAssertTrue(backendA === aAgain)
        XCTAssertFalse(backendA === backendB)
        // 双 root 数据互不污染。
        try! backendA.rustSet(namespace: "kv", key: "k", value: "a-value")
        XCTAssertEqual(
            try! backendA.rustGet(namespace: "kv", key: "k"), "a-value")
        XCTAssertNil(try! backendB.rustGet(namespace: "kv", key: "k"))
    }

    func testMakeDefaultRegistryDoesNotCacheFailure() {
        let registry = RustStorageKVRegistry<FakeRustKV>()
        let root = URL(fileURLWithPath: "/tmp/wc-root-retry")
        XCTAssertNil(registry.backend(for: root) { _ in nil })
        XCTAssertNotNil(registry.backend(for: root) { _ in FakeRustKV() })
    }

    func testDegradationSharedAcrossStoresOnSameBackend() throws {
        let rust = FakeRustKV()
        let db = try SQLiteDatabase.inMemory()
        try db.execute(
            "CREATE TABLE IF NOT EXISTS kv (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        let kv1 = makeKV(db: db, rust: rust)
        let kv2 = makeKV(db: db, rust: rust)
        try kv1.set("k", "old")
        rust.failWrites = true
        try kv1.set("k", "new")
        rust.failWrites = false
        // 同 backend 的另一实例也不得命中 Rust 过期值。
        XCTAssertEqual(try kv2.get("k"), "new")
        XCTAssertEqual(rust.values["kv/k"], "new")
    }

    /// Simulates process restart after "legacy committed, Rust
    /// dual-write never landed": file DB closed and reopened,
    /// brand-new backend instance (fresh in-memory degradation)
    /// still holding the stale Rust value. The persisted pending
    /// journal must keep legacy authoritative.
    private func restartScenario(delete: Bool) throws {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("kv-journal-\(UUID().uuidString)")
        try FileManager.default.createDirectory(
            at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let path = dir.appendingPathComponent("kv.db").path

        let rustBefore = FakeRustKV()
        do {
            let db = try SQLiteDatabase(path: path)
            try db.execute(
                "CREATE TABLE IF NOT EXISTS kv (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            let kv = KeyValueStore(db: db, rust: rustBefore)
            try kv.set("k", "old")
            rustBefore.failWrites = true
            try kv.set("k", delete ? nil : "new")
            // Process "dies" here: store, backend and DB released.
        }
        XCTAssertEqual(rustBefore.values["kv/k"], "old")

        let rustAfter = FakeRustKV()
        rustAfter.values = rustBefore.values
        let db = try SQLiteDatabase(path: path)
        let kv = KeyValueStore(db: db, rust: rustAfter)
        if delete {
            XCTAssertNil(try kv.get("k"), "deleted value resurrected after restart")
            XCTAssertNil(rustAfter.values["kv/k"])
        } else {
            XCTAssertEqual(try kv.get("k"), "new", "stale Rust value served after restart")
            XCTAssertEqual(rustAfter.values["kv/k"], "new")
        }
        // Journal cleared by the repair: Rust primary read resumes.
        try kv.set("k", "later")
        XCTAssertEqual(try kv.get("k"), "later")
    }

    func testPendingJournalSurvivesRestartUpdate() throws {
        try restartScenario(delete: false)
    }

    func testPendingJournalSurvivesRestartDelete() throws {
        try restartScenario(delete: true)
    }

    func testRustReadFailureMarksDegradedUntilRepair() throws {
        let rust = FakeRustKV()
        let db = try SQLiteDatabase.inMemory()
        try db.execute(
            "CREATE TABLE IF NOT EXISTS kv (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        let kv = makeKV(db: db, rust: rust)
        try kv.set("k", "old")
        // Legacy moves ahead of Rust (e.g. written while native
        // path was down), then Rust reads start throwing while
        // it still holds the stale value.
        try makeKV(db: db, rust: nil).set("k", "new")
        rust.failReads = true
        rust.failWrites = true
        XCTAssertEqual(try kv.get("k"), "new")
        // Rust recovers: the stale value must not be served; the
        // read-error degradation forces legacy + repair first.
        rust.failReads = false
        rust.failWrites = false
        XCTAssertEqual(rust.values["kv/k"], "old")
        XCTAssertEqual(try kv.get("k"), "new")
        XCTAssertEqual(rust.values["kv/k"], "new")
    }

    /// Regression: Rust read fails AND the legacy kv query
    /// fails in the same get (journal table still available).
    /// The degradation mark (memory + journal) must be recorded
    /// before legacyGet, so after both recover the key still
    /// goes legacy-first and repairs instead of serving the
    /// stale Rust value (or resurrecting a deleted one).
    private func rustReadAndLegacyQueryFailureScenario(delete: Bool) throws {
        let rust = FakeRustKV()
        let db = try SQLiteDatabase.inMemory()
        try db.execute(
            "CREATE TABLE IF NOT EXISTS kv (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        let kv = makeKV(db: db, rust: rust)
        try kv.set("k", "old")
        // Legacy truth moves ahead of Rust (update or delete).
        try makeKV(db: db, rust: nil).set("k", delete ? nil : "new")
        XCTAssertEqual(rust.values["kv/k"], "old")
        // Legacy kv query now fails (table renamed away) while
        // kv_rust_pending stays usable; Rust reads throw too.
        try db.execute("ALTER TABLE kv RENAME TO kv_hidden")
        rust.failReads = true
        rust.failWrites = true
        XCTAssertThrowsError(try kv.get("k"))
        // Both recover: degraded mark must force legacy + repair.
        try db.execute("ALTER TABLE kv_hidden RENAME TO kv")
        rust.failReads = false
        rust.failWrites = false
        if delete {
            XCTAssertNil(
                try kv.get("k"),
                "deleted value resurrected after read+legacy failure")
            XCTAssertNil(rust.values["kv/k"])
        } else {
            XCTAssertEqual(
                try kv.get("k"), "new",
                "stale Rust value served after read+legacy failure")
            XCTAssertEqual(rust.values["kv/k"], "new")
        }
    }

    func testRustReadFailurePlusLegacyQueryFailureUpdate() throws {
        try rustReadAndLegacyQueryFailureScenario(delete: false)
    }

    func testRustReadFailurePlusLegacyQueryFailureDelete() throws {
        try rustReadAndLegacyQueryFailureScenario(delete: true)
    }

    /// Regression: the first write transaction creates the
    /// journal table and then rolls back (trigger abort on the
    /// second entry). SQLite rolls the CREATE TABLE back too;
    /// schema initialization must not remember it as ensured.
    /// The next write has to recreate the table and persist its
    /// pending row, so a restart still treats legacy as
    /// authoritative instead of serving the stale Rust value.
    private func journalRollbackScenario(delete: Bool) throws {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("kv-journal-rollback-\(UUID().uuidString)")
        try FileManager.default.createDirectory(
            at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let path = dir.appendingPathComponent("kv.db").path

        let rustBefore = FakeRustKV()
        rustBefore.values["kv/k"] = "old"
        do {
            let db = try SQLiteDatabase(path: path)
            try db.execute(
                "CREATE TABLE IF NOT EXISTS kv (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            // Abort the second legacy insert, after the first
            // entry already created kv_rust_pending and inserted
            // its pending row inside the same transaction.
            try db.execute(
                """
                CREATE TRIGGER kv_forced_rollback
                BEFORE INSERT ON kv WHEN NEW.key = 'boom'
                BEGIN SELECT RAISE(ABORT, 'forced rollback'); END
                """)
            let kv = KeyValueStore(db: db, rust: rustBefore)
            XCTAssertThrowsError(
                try kv.setAtomically([
                    (key: "k", value: "rolled-back"),
                    (key: "boom", value: "x"),
                ]))
            // Whole transaction rolled back, journal table
            // creation included.
            XCTAssertNil(
                try makeKV(db: db, rust: nil).get("k"))
            try db.execute("DROP TRIGGER kv_forced_rollback")

            // Subsequent write must recreate the journal table.
            // Rust dual-write fails, so the pending row has to
            // survive in the recreated table.
            rustBefore.failWrites = true
            try kv.set("k", delete ? nil : "new")
            XCTAssertEqual(rustBefore.values["kv/k"], "old")
            if !delete {
                XCTAssertEqual(try kv.get("k"), "new")
            }
            // Process "dies" here: store, backend and DB released.
        }

        let rustAfter = FakeRustKV()
        rustAfter.values = rustBefore.values
        let db = try SQLiteDatabase(path: path)
        let kv = KeyValueStore(db: db, rust: rustAfter)
        if delete {
            XCTAssertNil(
                try kv.get("k"),
                "deleted value resurrected after journal rollback + restart")
            XCTAssertNil(rustAfter.values["kv/k"])
        } else {
            XCTAssertEqual(
                try kv.get("k"), "new",
                "stale Rust value served after journal rollback + restart")
            XCTAssertEqual(rustAfter.values["kv/k"], "new")
        }
        // Journal cleared by the repair: writes keep working.
        try kv.set("k", "later")
        XCTAssertEqual(try kv.get("k"), "later")
    }

    func testJournalTableCreationRollbackThenUpdateAndRestart() throws {
        try journalRollbackScenario(delete: false)
    }

    func testJournalTableCreationRollbackThenDeleteAndRestart() throws {
        try journalRollbackScenario(delete: true)
    }
}
