import Foundation

/// iOS mirror of Android ScreenClipboardFiles / ScreenFileOps
/// (965 file control): same action names, caps, path fence and
/// dangerous-operation confirmation gate, inside the app sandbox.
///
/// iOS limits, stated plainly: there is no screen-command bridge on
/// iOS yet and no shared-storage root -- only the app sandbox
/// (Documents) is reachable, so `root=shared` is unsupported and
/// these operations are not yet dispatchable from the platform.
/// Share on iOS is a validated plan (file + MIME) for a future
/// UIActivityViewController presentation; nothing is sent here.
enum ScreenFileConfirmGate {
    static func required(action: String, targetExists: Bool,
                         destExists: Bool, overwrite: Bool,
                         append: Bool) -> Bool {
        switch action {
        case "screen_file_share", "screen_file_delete":
            return true
        case "screen_file_move":
            return overwrite && destExists
        case "screen_file_write":
            return targetExists && !append
        default:
            return false
        }
    }
}

struct ScreenFileError: Error, Equatable {
    let code: String
    let message: String
}

struct ScreenFileEntry: Equatable {
    let name: String
    let path: String
    let isDir: Bool
    let size: Int64?
}

struct ScreenSharePlan: Equatable {
    let path: String
    let name: String
    let size: Int64
    let mime: String
}

struct ScreenFileOps {
    static let maxReadBytes = 32768
    static let maxWriteBytes = 3800
    static let maxListEntries = 200
    static let maxShareBytes: Int64 = 64 * 1024 * 1024

    let root: URL
    private let fm = FileManager.default
    /// Injectable for tests: throws when symlink state is unknown.
    let symlinkCheck: (URL) throws -> Bool
    /// Injectable for tests: throws when a directory cannot be
    /// enumerated. Callers must fail closed, never treat a failed
    /// enumeration as an empty directory.
    let directoryLister: (URL) throws -> [String]
    /// Injectable for tests: throws when file size cannot be
    /// confirmed. Callers must fail closed, never default to 0.
    let fileSize: (URL) throws -> Int64

    init(root: URL,
         symlinkCheck: @escaping (URL) throws -> Bool = { url in
             try url.resourceValues(
                 forKeys: [.isSymbolicLinkKey]).isSymbolicLink ?? false
         },
         directoryLister: @escaping (URL) throws -> [String] = { url in
             try FileManager.default.contentsOfDirectory(atPath: url.path)
         },
         fileSize: @escaping (URL) throws -> Int64 = { url in
             let attrs = try FileManager.default.attributesOfItem(
                 atPath: url.path)
             guard let size = attrs[.size] as? NSNumber else {
                 throw ScreenFileError(
                     code: "file_permission_denied",
                     message: "无法确认文件大小：\(url.lastPathComponent)")
             }
             return size.int64Value
         }) {
        self.root = root.standardizedFileURL
        self.symlinkCheck = symlinkCheck
        self.directoryLister = directoryLister
        self.fileSize = fileSize
    }

    /// App-sandbox root (Documents). No shared root on iOS.
    static func appRoot() -> URL {
        fmDocuments()
    }

    private static func fmDocuments() -> URL {
        FileManager.default.urls(for: .documentDirectory,
                                 in: .userDomainMask)[0]
    }

    /// Resolve `path` inside root; nil when absolute, escaping via
    /// `..`, or any component is a symlink (inside or outside).
    func resolve(_ path: String) -> URL? {
        let trimmed = path.trimmingCharacters(in: .whitespaces)
        if trimmed.hasPrefix("/") || trimmed.hasPrefix("\\") {
            return nil
        }
        var parts: [String] = []
        for part in trimmed.split(whereSeparator: { $0 == "/" || $0 == "\\" }) {
            if part == "." { continue }
            if part == ".." {
                if parts.isEmpty { return nil }
                parts.removeLast()
            } else {
                parts.append(String(part))
            }
        }
        var url = root
        for part in parts {
            url.appendPathComponent(part)
            do {
                if try symlinkCheck(url) { return nil }
            } catch {
                // Fail closed: an existing component whose symlink
                // state cannot be confirmed is refused, never
                // treated as a plain file/dir. A component that
                // does not exist yet cannot be a symlink.
                if fm.fileExists(atPath: url.path)
                    || (try? fm.destinationOfSymbolicLink(
                        atPath: url.path)) != nil {
                    return nil
                }
            }
        }
        let rootPath = root.path
        let targetPath = url.standardizedFileURL.path
        if targetPath != rootPath
            && !targetPath.hasPrefix(rootPath + "/") {
            return nil
        }
        return url.standardizedFileURL
    }

    private func rel(_ url: URL) -> String {
        let rootPath = root.path
        var path = url.standardizedFileURL.path
        if path.hasPrefix(rootPath) {
            path = String(path.dropFirst(rootPath.count))
        }
        if path.hasPrefix("/") { path = String(path.dropFirst()) }
        return path
    }

    private func badPath() -> ScreenFileError {
        ScreenFileError(
            code: "file_bad_path",
            message: "path 必须是根目录内的相对路径（不许绝对路径或 .. 逃逸）")
    }

    func exists(_ path: String) -> Bool {
        guard !path.isEmpty, let url = resolve(path) else { return false }
        return fm.fileExists(atPath: url.path)
    }

    func list(_ path: String, limit: Int)
        -> Result<(entries: [ScreenFileEntry], total: Int), ScreenFileError> {
        guard let dir = resolve(path) else { return .failure(badPath()) }
        var isDir: ObjCBool = false
        guard fm.fileExists(atPath: dir.path, isDirectory: &isDir) else {
            return .failure(ScreenFileError(
                code: "file_not_found", message: "不存在：\(path)"))
        }
        guard isDir.boolValue else {
            return .failure(ScreenFileError(
                code: "file_not_dir", message: "不是目录：\(path)"))
        }
        guard let children = try? fm.contentsOfDirectory(
            at: dir, includingPropertiesForKeys: [.isDirectoryKey, .fileSizeKey])
        else {
            return .failure(ScreenFileError(
                code: "file_permission_denied",
                message: "无权列目录：\(path)"))
        }
        let cap = min(max(limit, 1), Self.maxListEntries)
        let sorted = children.sorted { a, b in
            let aDir = (try? a.resourceValues(forKeys: [.isDirectoryKey]))?
                .isDirectory ?? false
            let bDir = (try? b.resourceValues(forKeys: [.isDirectoryKey]))?
                .isDirectory ?? false
            if aDir != bDir { return aDir }
            return a.lastPathComponent.lowercased()
                < b.lastPathComponent.lowercased()
        }
        let entries = sorted.prefix(cap).map { url -> ScreenFileEntry in
            let values = try? url.resourceValues(
                forKeys: [.isDirectoryKey, .fileSizeKey])
            let isDirectory = values?.isDirectory ?? false
            return ScreenFileEntry(
                name: url.lastPathComponent,
                path: rel(url),
                isDir: isDirectory,
                size: isDirectory ? nil : values?.fileSize.map(Int64.init))
        }
        return .success((entries: entries, total: sorted.count))
    }

    func read(_ path: String, offset: Int64, limit: Int)
        -> Result<(data: Data, size: Int64, eof: Bool), ScreenFileError> {
        guard let file = resolve(path) else { return .failure(badPath()) }
        var isDir: ObjCBool = false
        guard fm.fileExists(atPath: file.path, isDirectory: &isDir) else {
            return .failure(ScreenFileError(
                code: "file_not_found", message: "不存在：\(path)"))
        }
        if isDir.boolValue {
            return .failure(ScreenFileError(
                code: "file_is_dir",
                message: "是目录，用 screen_file_list：\(path)"))
        }
        if offset < 0 {
            return .failure(ScreenFileError(
                code: "screen_bad_args", message: "offset 不许为负"))
        }
        let size: Int64
        do {
            size = try fileSize(file)
        } catch {
            return .failure(ScreenFileError(
                code: "file_permission_denied",
                message: "无法确认文件大小，拒绝读取：\(path)"))
        }
        if offset >= size {
            return .success((data: Data(), size: size, eof: true))
        }
        let cap = min(max(limit, 1), Self.maxReadBytes)
        // Bounded read only: seek + read at most `cap` bytes, never
        // load the whole file into memory.
        do {
            let handle = try FileHandle(forReadingFrom: file)
            defer { try? handle.close() }
            try handle.seek(toOffset: UInt64(offset))
            let data = try handle.read(upToCount: cap) ?? Data()
            return .success((data: data, size: size,
                             eof: offset + Int64(data.count) >= size))
        } catch {
            return .failure(ScreenFileError(
                code: "file_permission_denied",
                message: "读取失败（权限？）：\(path)"))
        }
    }

    func write(_ path: String, bytes: Data, append: Bool,
               createDirs: Bool) -> Result<Int64, ScreenFileError> {
        if bytes.count > Self.maxWriteBytes {
            return .failure(ScreenFileError(
                code: "file_chunk_too_large",
                message: "单片上限 \(Self.maxWriteBytes) 字节，大文件用 append=true 分片续写"))
        }
        guard let file = resolve(path), file.path != root.path else {
            return .failure(badPath())
        }
        var isDir: ObjCBool = false
        if fm.fileExists(atPath: file.path, isDirectory: &isDir),
           isDir.boolValue {
            return .failure(ScreenFileError(
                code: "file_is_dir", message: "目标是目录：\(path)"))
        }
        let parent = file.deletingLastPathComponent()
        if !fm.fileExists(atPath: parent.path) {
            if !createDirs {
                return .failure(ScreenFileError(
                    code: "file_not_found", message: "父目录不存在：\(path)"))
            }
            do {
                try fm.createDirectory(at: parent,
                                       withIntermediateDirectories: true)
            } catch {
                return .failure(ScreenFileError(
                    code: "file_permission_denied",
                    message: "建父目录失败：\(path)"))
            }
        }
        do {
            if append, fm.fileExists(atPath: file.path) {
                let handle = try FileHandle(forWritingTo: file)
                defer { try? handle.close() }
                _ = try handle.seekToEnd()
                try handle.write(contentsOf: bytes)
            } else {
                try bytes.write(to: file, options: [.atomic])
            }
        } catch {
            return .failure(ScreenFileError(
                code: "file_permission_denied",
                message: "写入失败（权限？）：\(path)"))
        }
        do {
            return .success(try fileSize(file))
        } catch {
            return .failure(ScreenFileError(
                code: "file_permission_denied",
                message: "写入后无法确认文件大小：\(path)"))
        }
    }

    func mkdir(_ path: String) -> Result<String, ScreenFileError> {
        guard let dir = resolve(path), dir.path != root.path else {
            return .failure(badPath())
        }
        var isDir: ObjCBool = false
        if fm.fileExists(atPath: dir.path, isDirectory: &isDir) {
            if isDir.boolValue { return .success(rel(dir)) }
            return .failure(ScreenFileError(
                code: "file_exists", message: "已存在且不是目录：\(path)"))
        }
        do {
            try fm.createDirectory(at: dir,
                                   withIntermediateDirectories: true)
        } catch {
            return .failure(ScreenFileError(
                code: "file_permission_denied",
                message: "建目录失败：\(path)"))
        }
        // Re-fence after creation: intermediates we just made must
        // still resolve inside root (no symlink swapped in).
        guard resolve(path) != nil else { return .failure(badPath()) }
        return .success(rel(dir))
    }

    func move(_ from: String, to: String, overwrite: Bool)
        -> Result<String, ScreenFileError> {
        guard let src = resolve(from), src.path != root.path,
              let dst = resolve(to), dst.path != root.path else {
            return .failure(badPath())
        }
        guard fm.fileExists(atPath: src.path) else {
            return .failure(ScreenFileError(
                code: "file_not_found", message: "不存在：\(from)"))
        }
        if dst.path == src.path || dst.path.hasPrefix(src.path + "/") {
            return .failure(ScreenFileError(
                code: "file_bad_path",
                message: "目标不能是源本身或源的子路径：\(to)"))
        }
        let parent = dst.deletingLastPathComponent()
        var parentIsDir: ObjCBool = false
        guard fm.fileExists(atPath: parent.path,
                            isDirectory: &parentIsDir),
              parentIsDir.boolValue else {
            return .failure(ScreenFileError(
                code: "file_not_found", message: "目标父目录不存在：\(to)"))
        }
        var dstIsDir: ObjCBool = false
        if fm.fileExists(atPath: dst.path, isDirectory: &dstIsDir) {
            guard overwrite else {
                return .failure(ScreenFileError(
                    code: "file_exists",
                    message: "目标已存在，覆盖需 overwrite=true 并 confirm=true：\(to)"))
            }
            if dstIsDir.boolValue {
                let children: [String]
                do {
                    children = try directoryLister(dst)
                } catch {
                    return .failure(ScreenFileError(
                        code: "file_permission_denied",
                        message: "无法确认目标目录是否为空，拒绝覆盖：\(to)"))
                }
                guard children.isEmpty else {
                    return .failure(ScreenFileError(
                        code: "file_not_empty",
                        message: "目标是非空目录，不覆盖：\(to)"))
                }
            }
            do { try fm.removeItem(at: dst) } catch {
                return .failure(ScreenFileError(
                    code: "file_permission_denied",
                    message: "覆盖前删除目标失败：\(to)"))
            }
        }
        do {
            try fm.moveItem(at: src, to: dst)
        } catch {
            return .failure(ScreenFileError(
                code: "file_permission_denied",
                message: "移动失败：\(from) -> \(to)"))
        }
        return .success(rel(dst))
    }

    func delete(_ path: String, recursive: Bool)
        -> Result<Int, ScreenFileError> {
        guard let target = resolve(path) else { return .failure(badPath()) }
        if target.path == root.path {
            return .failure(ScreenFileError(
                code: "file_bad_path", message: "不许删除根目录本身"))
        }
        guard fm.fileExists(atPath: target.path) else {
            return .failure(ScreenFileError(
                code: "file_not_found", message: "不存在：\(path)"))
        }
        var isDir: ObjCBool = false
        _ = fm.fileExists(atPath: target.path, isDirectory: &isDir)
        if isDir.boolValue && !recursive {
            let children: [String]
            do {
                children = try directoryLister(target)
            } catch {
                return .failure(ScreenFileError(
                    code: "file_permission_denied",
                    message: "无法确认目录是否为空，拒绝删除：\(path)"))
            }
            if !children.isEmpty {
                return .failure(ScreenFileError(
                    code: "file_not_empty",
                    message: "目录非空，确认后带 recursive=true：\(path)"))
            }
        }
        do {
            try fm.removeItem(at: target)
        } catch {
            return .failure(ScreenFileError(
                code: "file_permission_denied",
                message: "删除失败：\(path)"))
        }
        return .success(1)
    }

    /// Validate a share request inside the fence; no content read,
    /// nothing sent (presentation is a future UI step on iOS).
    func shareTarget(_ path: String)
        -> Result<ScreenSharePlan, ScreenFileError> {
        guard let file = resolve(path), file.path != root.path else {
            return .failure(badPath())
        }
        var isDir: ObjCBool = false
        guard fm.fileExists(atPath: file.path, isDirectory: &isDir) else {
            return .failure(ScreenFileError(
                code: "file_not_found", message: "不存在：\(path)"))
        }
        if isDir.boolValue {
            return .failure(ScreenFileError(
                code: "file_is_dir",
                message: "分享只许单个文件，不许目录：\(path)"))
        }
        let size: Int64
        do {
            size = try fileSize(file)
        } catch {
            return .failure(ScreenFileError(
                code: "file_permission_denied",
                message: "无法确认文件大小，拒绝分享：\(path)"))
        }
        if size > Self.maxShareBytes {
            return .failure(ScreenFileError(
                code: "file_too_large_for_share",
                message: "文件超过分享上限 \(Self.maxShareBytes) 字节：\(path)"))
        }
        return .success(ScreenSharePlan(
            path: rel(file), name: file.lastPathComponent,
            size: size, mime: Self.mimeFor(file.lastPathComponent)))
    }

    static func mimeFor(_ name: String) -> String {
        let ext = (name as NSString).pathExtension.lowercased()
        switch ext {
        case "txt", "log": return "text/plain"
        case "md": return "text/markdown"
        case "csv": return "text/csv"
        case "html", "htm": return "text/html"
        case "json": return "application/json"
        case "xml": return "application/xml"
        case "pdf": return "application/pdf"
        case "png": return "image/png"
        case "jpg", "jpeg": return "image/jpeg"
        case "gif": return "image/gif"
        case "webp": return "image/webp"
        case "mp4": return "video/mp4"
        case "mov": return "video/quicktime"
        case "mp3": return "audio/mpeg"
        case "wav": return "audio/wav"
        case "zip": return "application/zip"
        case "apk": return "application/vnd.android.package-archive"
        default: return "application/octet-stream"
        }
    }
}
