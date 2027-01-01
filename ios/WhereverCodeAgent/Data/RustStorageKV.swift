import Foundation

/// wc-storage (Rust) key-value backend behind `KeyValueStore`.
///
/// New/old coexistence contract: the Rust file store is the new
/// primary for KV reads/writes, the legacy SQLite `kv` table stays
/// as fallback and对照 (dual-write, read-through backfill) and is
/// never deleted by this layer. Any native failure — bindings not
/// linked (SPM pure-logic build), storage not open, I/O error, or a
/// key wc-storage rejects (empty, path separator, over 125 bytes) —
/// throws here and `KeyValueStore` falls back to the legacy path
/// for that operation instead of failing the caller.
public protocol RustKVBackend: AnyObject {
    func rustGet(namespace: String, key: String) throws -> String?
    func rustSet(namespace: String, key: String, value: String?) throws
}

public enum RustStorageError: Error, Equatable {
    /// Native bindings unavailable or wc-storage I/O failed.
    case unavailable
    /// Stored bytes were not valid UTF-8 for the String KV surface.
    case invalidUTF8
}

/// Per-root backend registry behind `RustStorageKV.makeDefault`.
///
/// Instances are keyed by the standardized root URL: the same root
/// (including `.`/`..` segments, trailing slash and symlinks)
/// reuses one backend, while different roots never share one — a
/// second `LocalData` directory must not silently read/write the
/// first directory's FileStore. A failed factory result is not
/// cached, so a later call may retry once native storage recovers.
/// Generic over the backend so the isolation contract is testable
/// in the SPM pure-logic build where native bindings are absent.
final class RustStorageKVRegistry<Backend: AnyObject> {
    private let lock = NSLock()
    private var backendsByRoot: [String: Backend] = [:]

    static func normalizedRootKey(_ rootURL: URL) -> String {
        rootURL.absoluteURL.standardizedFileURL
            .resolvingSymlinksInPath().path
    }

    func backend(
        for rootURL: URL, factory: (URL) -> Backend?
    ) -> Backend? {
        let key = Self.normalizedRootKey(rootURL)
        lock.lock()
        defer { lock.unlock() }
        if let existing = backendsByRoot[key] { return existing }
        // Factory runs under the lock so concurrent callers for one
        // root cannot open two handles on the same FileStore.
        guard let created = factory(URL(fileURLWithPath: key)) else {
            return nil
        }
        backendsByRoot[key] = created
        return created
    }
}

#if canImport(WhereverCodeBindingsFFI)
/// Real wc-storage backend over the generated UniFFI bindings.
/// `WhereverCodeBindings.swift` is compiled into the app target
/// (see project.pbxproj Frameworks registration), so `CoreHandle`
/// is in this module; the FFI modulemap import gate keeps the SPM
/// pure-logic build (no generated bindings) on the fallback stub.
public final class RustStorageKV: RustKVBackend {
    private let handle: CoreHandle

    public init(rootURL: URL) throws {
        let handle = try CoreHandle()
        try handle.storageOpen(rootPath: rootURL.path)
        self.handle = handle
    }

    public func rustGet(namespace: String, key: String) throws -> String? {
        guard let data = try handle.storageGet(namespace: namespace, key: key) else {
            return nil
        }
        guard let value = String(data: data, encoding: .utf8) else {
            throw RustStorageError.invalidUTF8
        }
        return value
    }

    public func rustSet(namespace: String, key: String, value: String?) throws {
        if let value {
            try handle.storagePut(
                namespace: namespace, key: key, value: Data(value.utf8))
        } else {
            try handle.storageDelete(namespace: namespace, key: key)
        }
    }

    /// Default backend for one root next to the legacy database.
    /// Opened at most once per standardized root URL per process:
    /// a duplicate `storageOpen` on one handle conflicts in Rust,
    /// and a different root must get its own backend instead of
    /// silently reusing (and polluting) the first root's store.
    /// Returns nil when native storage is unavailable so callers
    /// stay on the legacy path.
    public static func makeDefault(rootURL: URL) -> RustKVBackend? {
        registry.backend(for: rootURL) { try? RustStorageKV(rootURL: $0) }
    }

    private static let registry = RustStorageKVRegistry<RustStorageKV>()
}
#else
/// SPM pure-logic build: generated bindings are not linked, so the
/// native backend is unavailable and KV stays on the legacy path.
public final class RustStorageKV: RustKVBackend {
    public init(rootURL: URL) throws {
        throw RustStorageError.unavailable
    }

    public func rustGet(namespace: String, key: String) throws -> String? {
        throw RustStorageError.unavailable
    }

    public func rustSet(namespace: String, key: String, value: String?) throws {
        throw RustStorageError.unavailable
    }

    public static func makeDefault(rootURL: URL) -> RustKVBackend? {
        nil
    }
}
#endif
