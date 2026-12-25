// WhereverCode Agent — iOS
//
// 网关形态一出站内核（shoes xcframework）接线层，任务 79db48d3。
//
// 现状如实标注（不假装通）：CI 的 shoes-kernel job 按钉版
// v0.3.8（与安卓 android/tools/provision-shoes.sh 同版）编译
// aarch64-apple-ios 真机 + aarch64/x86_64 apple-ios-sim
// （lipo 合并）static lib 并打包
// Shoes.xcframework，gate-run / package-ipa 下载到
// ios/Frameworks 后，App target 首个 Run Script build phase
// （ios/tools/verify-shoes-kernel-manifest.sh）在编译/链接前
// 按 shoes-kernel-manifest.txt 逐文件校验 xcframework 哈希
// （含双 slice 静态库、无未清单文件），不符即构建失败；
// 同一份 manifest 随包进 App 资源，运行时默认构造读取它，
// 缺失/不符 fail-closed。本文件与 project.pbxproj 把该
// xcframework 链进 App target。
//
// v0.3.8 的 C FFI 头（include/shoes.h）已核实：shoes_init /
// shoes_start(config_yaml, protect_callback) / shoes_stop /
// shoes_is_running / shoes_get_version。上游 FFI 原生强制 TUN
// device_fd，App 内网关无 Network Extension，故 CI 构建时对
// 钉版源码应用 ios/tools/shoes-ffi-server-only.patch 使 TUN
// 可选（server-only：本地 SOCKS5 入站 -> 节点出站）。
// isAvailable = xcframework 链入且 shoes_get_version 与钉版
// 0.3.8 一致；任一不符 fail-closed，绝不直连兜底。
//
// 本文件只依赖 Foundation，可进 SPM 纯逻辑 target（macOS
// swift test 无 xcframework 也能编）与 Xcode App target 双端
// 编译；Shoes 模块仅在能 import 时引入（Xcode + xcframework
// 在场），SPM 纯逻辑构建不依赖它。节点密钥只进配置渲染结果，
// 不进 description / 错误信息 / 日志。
//
// 2026-12-25 本行仅为 CI 重触发（主席位裁定：macOS job
// 两次排队 15 分钟 cancelled 后只重触发一次），无行为变更。

import Foundation
import Network

#if canImport(Shoes)
import Shoes
#endif

// MARK: - 内核配置渲染（与安卓 GatewayB2CoreConfig 同形）

/// shoes 配置渲染：本地 SOCKS5 入站 -> 节点出站，YAML 形状与
/// 安卓 `GatewayB2CoreConfig.render` 逐行同形（同一钉版内核、
/// 同一配置方言）。VLESS+REALITY：reality(public_key/short_id/
/// sni_hostname/vision) 套 vless(user_id)；AnyTLS：tls
/// (sni_hostname/verify) 套 anytls(password/udp_enabled)。
public enum GatewayShoesCoreConfig {

    public enum RenderError: Error, Equatable, Sendable {
        case invalidSocksPort(Int)
        case invalidNode(reason: String)
    }

    private static func quoted(_ value: String) -> String {
        var escaped = ""
        escaped.reserveCapacity(value.count + 2)
        for scalar in value.unicodeScalars {
            switch scalar {
            case "\\": escaped += "\\\\"
            case "\"": escaped += "\\\""
            case "\n": escaped += "\\n"
            case "\r": escaped += "\\r"
            case "\t": escaped += "\\t"
            default: escaped.unicodeScalars.append(scalar)
            }
        }
        return "\"" + escaped + "\""
    }

    /// 渲染 shoes YAML 配置。socksPort 须为 1...65535 的本地
    /// SOCKS 入站端口；节点参数先过 validate()，无效即抛错
    /// fail-closed，不渲染半成品配置。返回文本含节点密钥，
    /// 调用方只能落私有目录 0600 文件，不得进日志。
    public static func render(
        node: GatewayB2NodeConfig, socksPort: Int
    ) throws -> String {
        guard (1...65535).contains(socksPort) else {
            throw RenderError.invalidSocksPort(socksPort)
        }
        if let reason = node.validate() {
            throw RenderError.invalidNode(reason: reason)
        }
        var lines = [
            "- address: " + quoted("127.0.0.1:\(socksPort)"),
            "  protocol:",
            "    type: socks",
            "  rules:",
            "    - masks: " + quoted("0.0.0.0/0"),
            "      action: allow",
            "      client_chain:",
            "        address: " + quoted("\(node.server):\(node.port)"),
            "        protocol:",
        ]
        switch node.type {
        case .vlessReality:
            lines += [
                "          type: reality",
                "          public_key: " + quoted(node.realityPublicKey),
                "          short_id: " + quoted(node.shortId),
                "          sni_hostname: " + quoted(node.sni),
                "          vision: \(node.flow == "xtls-rprx-vision")",
                "          protocol:",
                "            type: vless",
                "            user_id: " + quoted(node.uuid),
            ]
        case .anyTLS:
            lines += [
                "          type: tls",
                "          verify: \(node.tlsVerify)",
                "          sni_hostname: " + quoted(node.sni),
                "          protocol:",
                "            type: anytls",
                "            password: " + quoted(node.password),
                "            udp_enabled: true",
            ]
        }
        lines.append("")
        return lines.joined(separator: "\n")
    }
}

// MARK: - 内核清单校验（CI manifest，哈希不符拒绝）

/// CI shoes-kernel job 产出的 shoes-kernel-manifest.txt 解析与
/// 校验：钉版 version/tag/源码包 archive sha256 必须与期望
/// 一致，清单须含真机+模拟器双 slice 静态库哈希条目
/// （真机 ios-arm64/libshoes.a、模拟器 *-simulator/libshoes-sim.a）
/// 且每个 sha256 条目为合法 64 位 hex。任一不符即不可用
/// （fail-closed），不加载、不报可用。下载后逐文件哈希校验
/// 由构建期 verify-shoes-kernel-manifest.sh 在链接前执行，
/// 校验的正是随包的同一份 manifest，运行时可用性与受校验
/// 产物由此绑定。
public struct GatewayShoesKernelManifest: Equatable, Sendable {
    public var version: String?
    public var tag: String?
    /// 钉版源码包（tag tarball）的 sha256，清单字段
    /// shoes_archive_sha256。旧清单写
    /// shoes_commit=src-tarball-sha256:<hex>，解析时归一到
    /// 本字段；它不是上游 commit，不再冒充 commit 语义。
    public var archiveSHA256: String?
    public var deploymentTarget: String?
    /// 文件路径 -> sha256（清单中 `shasum -a 256` 输出行）。
    public var fileHashes: [String: String]

    public init(
        version: String? = nil, tag: String? = nil,
        archiveSHA256: String? = nil,
        deploymentTarget: String? = nil,
        fileHashes: [String: String] = [:]
    ) {
        self.version = version
        self.tag = tag
        self.archiveSHA256 = archiveSHA256
        self.deploymentTarget = deploymentTarget
        self.fileHashes = fileHashes
    }

    /// 与安卓 provision-shoes.sh / CI workflow 同一钉版。
    public static let pinnedVersion = "0.3.8"
    public static let pinnedTag = "v0.3.8"
    /// cfal/shoes v0.3.8 源码包 sha256，与 CI workflow
    /// SHOES_SRC_SHA256 及 verify 脚本钉版三处一致。
    public static let pinnedArchiveSHA256 =
        "253a428457731bbabfce80261a97d6f53b7d5ed7f959d62d831288e475461e19"

    /// 随包 manifest（App 资源 shoes-kernel-manifest.txt，与
    /// 构建期哈希校验同一份）。缺失/不可读返回 nil，调用方
    /// 必须 fail-closed，不得当作无清单放行。
    public static func bundled(
        bundle: Bundle = .main
    ) -> GatewayShoesKernelManifest? {
        guard let url = bundle.url(
            forResource: "shoes-kernel-manifest",
            withExtension: "txt"),
            let text = try? String(contentsOf: url, encoding: .utf8)
        else { return nil }
        return parse(text)
    }

    public static func parse(_ text: String) -> GatewayShoesKernelManifest {
        var manifest = GatewayShoesKernelManifest()
        for rawLine in text.split(separator: "\n") {
            let line = rawLine.trimmingCharacters(in: .whitespaces)
            if line.isEmpty { continue }
            if let eq = line.firstIndex(of: "="),
               !line[..<eq].contains(" ") {
                let key = String(line[..<eq])
                let value = String(line[line.index(after: eq)...])
                switch key {
                case "shoes_version": manifest.version = value
                case "shoes_tag": manifest.tag = value
                case "shoes_archive_sha256":
                    manifest.archiveSHA256 = value.lowercased()
                case "shoes_commit":
                    // 旧格式：src-tarball-sha256:<hex> 是源码包
                    // 哈希而非 commit，归一到 archiveSHA256；
                    // 其他 shoes_commit 值不采信。
                    let prefix = "src-tarball-sha256:"
                    if value.hasPrefix(prefix) {
                        manifest.archiveSHA256 = String(
                            value.dropFirst(prefix.count)).lowercased()
                    }
                case "deployment_target":
                    manifest.deploymentTarget = value
                default: break
                }
                continue
            }
            // shasum 输出行：<64 hex><两个空格或空格+*><路径>
            let parts = line.split(
                separator: " ", maxSplits: 1,
                omittingEmptySubsequences: true)
            if parts.count == 2 {
                let hash = String(parts[0]).lowercased()
                var path = String(parts[1])
                    .trimmingCharacters(in: .whitespaces)
                if path.hasPrefix("*") { path.removeFirst() }
                if isSHA256Hex(hash), !path.isEmpty {
                    manifest.fileHashes[path] = hash
                }
            }
        }
        return manifest
    }

    public static func isSHA256Hex(_ value: String) -> Bool {
        value.count == 64 && value.allSatisfy { $0.isHexDigit }
    }

    /// 校验结果：nil = 通过；非 nil = 拒绝原因（不含密钥）。
    /// 期望哈希表（路径 -> sha256）由调用方在核对 CI 产物后
    /// 钉入；清单缺条目或哈希不符一律拒绝。
    public func rejectionReason(
        expectedHashes: [String: String] = [:]
    ) -> String? {
        guard version == Self.pinnedVersion else {
            return "shoes 内核版本不符（期望 \(Self.pinnedVersion)，"
                + "清单 \(version ?? "缺失")），拒绝加载（fail-closed）"
        }
        guard tag == Self.pinnedTag else {
            return "shoes 内核 tag 不符（期望 \(Self.pinnedTag)，"
                + "清单 \(tag ?? "缺失")），拒绝加载（fail-closed）"
        }
        guard archiveSHA256 == Self.pinnedArchiveSHA256 else {
            return "shoes 内核源码包 sha256 不符（期望钉版 "
                + "\(Self.pinnedArchiveSHA256)，清单 "
                + "\(archiveSHA256 ?? "缺失")），拒绝加载（fail-closed）"
        }
        guard !fileHashes.isEmpty else {
            return "shoes 内核清单无 sha256 条目，拒绝加载（fail-closed）"
        }
        // 真实产物：真机 ios-arm64/libshoes.a、模拟器
        // ios-arm64_x86_64-simulator/libshoes-sim.a（lipo 合并库
        // 名带 -sim）。只数 /libshoes.a 会漏模拟器 slice、误杀
        // 真产物；按 slice 目录各要求一条静态库哈希条目。
        func sliceLibCount(dirSuffix: String?) -> Int {
            fileHashes.keys.filter { key in
                guard let range = key.range(of: "Shoes.xcframework/")
                else { return false }
                let rest = key[range.upperBound...]
                let parts = rest.split(separator: "/")
                guard parts.count == 2, parts[1].hasSuffix(".a")
                else { return false }
                if let dirSuffix {
                    return parts[0].hasSuffix(dirSuffix)
                }
                return true
            }.count
        }
        let deviceSlices = sliceLibCount(dirSuffix: "ios-arm64")
        let simSlices = sliceLibCount(dirSuffix: "-simulator")
        guard deviceSlices >= 1, simSlices >= 1 else {
            return "shoes 内核清单缺真机/模拟器双 slice "
                + "静态库哈希条目（真机 \(deviceSlices)、"
                + "模拟器 \(simSlices)），拒绝加载（fail-closed）"
        }
        for (path, hash) in fileHashes where !Self.isSHA256Hex(hash) {
            return "shoes 内核清单哈希无效（\(path)），拒绝加载（fail-closed）"
        }
        for (path, expected) in expectedHashes {
            guard let actual = fileHashes[path] else {
                return "shoes 内核清单缺 \(path) 哈希条目，"
                    + "拒绝加载（fail-closed）"
            }
            guard actual == expected.lowercased() else {
                return "shoes 内核哈希不符（\(path)），拒绝加载（fail-closed）"
            }
        }
        return nil
    }
}

// MARK: - 内核可用性判定

/// 内核可用性判定（纯逻辑，可测）：xcframework 已链入且清单
/// 校验通过且 FFI 已接通，三者齐才可用。任一缺失给出明确
/// 原因，节点路由 fail-closed，绝不直连兜底。
public enum GatewayShoesKernelAvailability {
    public enum Decision: Equatable, Sendable {
        case available
        case unavailable(reason: String)
    }

    /// frameworkLinked = Shoes 模块可 import；ffiVersion =
    /// shoes_get_version() 实测值（未链入为 nil）；manifest
    /// 为随包 CI 清单（构建期已按它逐文件校验下载的
    /// xcframework 哈希后才链接）。manifest 缺失即不可用，
    /// 不得仅凭 FFI version 放行。
    public static func decide(
        frameworkLinked: Bool,
        ffiVersion: String?,
        manifest: GatewayShoesKernelManifest? = nil,
        expectedHashes: [String: String] = [:]
    ) -> Decision {
        guard frameworkLinked else {
            return .unavailable(
                reason: "iOS 出站内核 xcframework 未链入"
                    + "（Shoes.xcframework 缺失），节点路由 fail-closed")
        }
        guard ffiVersion == GatewayShoesKernelManifest.pinnedVersion
        else {
            return .unavailable(
                reason: "shoes 内核版本不符（期望 "
                    + "\(GatewayShoesKernelManifest.pinnedVersion)，实测 "
                    + "\(ffiVersion ?? "无")），拒绝加载（fail-closed）")
        }
        guard let manifest else {
            return .unavailable(
                reason: "shoes 内核清单 shoes-kernel-manifest.txt "
                    + "未随包或不可读，拒绝加载（fail-closed）")
        }
        if let reason = manifest.rejectionReason(
            expectedHashes: expectedHashes) {
            return .unavailable(reason: reason)
        }
        return .available
    }
}

// MARK: - 内核实现（shoes FFI）

/// shoes xcframework 内核实现：start 渲染 server-only 配置
/// （本地 SOCKS5 入站 -> 节点出站）调 shoes_start，SOCKS
/// 握手探针就绪才返回端口；探针超时/FFI 失败即 stop 并抛
/// startFailed，节点路由 fail-closed。stop 幂等。
public final class GatewayShoesKernel: GatewayB2OutboundKernel,
    @unchecked Sendable {
    /// 本构建是否链入了 Shoes 模块（Xcode + xcframework 在场
    /// 时为 true；SPM 纯逻辑构建为 false）。
    public static var frameworkLinked: Bool {
        #if canImport(Shoes)
        return true
        #else
        return false
        #endif
    }

    /// shoes_get_version() 实测版本；未链入为 nil。
    public static var ffiVersion: String? {
        #if canImport(Shoes)
        guard let ptr = shoes_get_version() else { return nil }
        return String(cString: ptr)
        #else
        return nil
        #endif
    }

    private let manifest: GatewayShoesKernelManifest?
    private let lock = NSLock()
    private var runningPort: UInt16?
    private var runningNode: GatewayB2NodeConfig?
    private var handle: Int = 0
    /// 启动代次：stop/新 start 取代在途启动时，旧启动探针
    /// 成功也不得发布端口（防旧节点 SOCKS 复活）。
    private var startGeneration = 0

    /// start 判定：同节点才复用已运行端口；异节点必须先停
    /// 旧内核再以新节点启动，绝不复用旧节点出站（GPT 阻断）。
    public enum StartDecision: Equatable, Sendable {
        case reuse
        case restart
        case start
    }

    public static func startDecision(
        runningNode: GatewayB2NodeConfig?,
        newNode: GatewayB2NodeConfig
    ) -> StartDecision {
        guard let runningNode else { return .start }
        return runningNode == newNode ? .reuse : .restart
    }

    /// 默认读随包 manifest（生产接线：GatewayB2Runtime /
    /// GatewayB2Model 的默认构造即走此路）；随包缺失时
    /// manifest 为 nil，可用性判定 fail-closed。测试可注入。
    public init(
        manifest: GatewayShoesKernelManifest? =
            GatewayShoesKernelManifest.bundled()
    ) {
        self.manifest = manifest
    }

    public var availability: GatewayShoesKernelAvailability.Decision {
        GatewayShoesKernelAvailability.decide(
            frameworkLinked: Self.frameworkLinked,
            ffiVersion: Self.ffiVersion,
            manifest: manifest)
    }

    public var isAvailable: Bool {
        if case .available = availability { return true }
        return false
    }

    public var unavailableReason: String {
        if case .unavailable(let reason) = availability {
            return reason
        }
        return ""
    }

    public func start(node: GatewayB2NodeConfig) async throws -> UInt16 {
        if let reason = node.validate() {
            throw GatewayB2KernelError.startFailed(
                reason: "节点参数无效，内核未启动（fail-closed）：\(reason)")
        }
        guard isAvailable else {
            throw GatewayB2KernelError.kernelMissing(
                reason: unavailableReason)
        }
        lock.lock()
        switch Self.startDecision(
            runningNode: runningNode, newNode: node) {
        case .reuse:
            if let runningPort {
                lock.unlock()
                return runningPort
            }
            // runningNode 在场但端口缺失属不一致状态：按重启
            // 处理，不猜端口。
            fallthrough
        case .restart:
            let oldHandle = handle
            handle = 0
            runningPort = nil
            runningNode = nil
            startGeneration += 1
            let generation = startGeneration
            lock.unlock()
            #if canImport(Shoes)
            if oldHandle != 0 {
                shoes_stop(Int(oldHandle))
            }
            #endif
            return try await startFresh(
                node: node, generation: generation)
        case .start:
            startGeneration += 1
            let generation = startGeneration
            lock.unlock()
            return try await startFresh(
                node: node, generation: generation)
        }
    }

    private func startFresh(
        node: GatewayB2NodeConfig, generation: Int
    ) async throws -> UInt16 {
        #if canImport(Shoes)
        // 候选 SOCKS 端口：节点手填优先，其后固定段逐个试，
        // 探针握手成功才算就绪（端口被占/配置被拒都换下一个，
        // 全失败抛错 fail-closed）。
        var candidates: [Int] = []
        if node.coreSocksPort > 0 { candidates.append(node.coreSocksPort) }
        candidates += [18089, 18090, 18091, 18092, 18093]
        var lastReason = "未知"
        for port in candidates {
            let yaml: String
            do {
                yaml = try GatewayShoesCoreConfig.render(
                    node: node, socksPort: port)
            } catch {
                throw GatewayB2KernelError.startFailed(
                    reason: "shoes 配置渲染失败（fail-closed）：\(error)")
            }
            _ = shoes_init("warn")
            let started = yaml.withCString { configPtr in
                shoes_start(configPtr) { _ in true }
            }
            guard started > 0 else {
                lastReason = "shoes_start 返回 \(started)"
                continue
            }
            if await Self.probeSocks(port: UInt16(port)) {
                lock.lock()
                guard generation == startGeneration else {
                    lock.unlock()
                    shoes_stop(started)
                    throw GatewayB2KernelError.startFailed(
                        reason: "shoes 内核启动已被新节点切换取代"
                            + "（fail-closed，不发布旧节点端口）")
                }
                handle = Int(started)
                runningPort = UInt16(port)
                runningNode = node
                lock.unlock()
                return UInt16(port)
            }
            lastReason = "SOCKS 入站 127.0.0.1:\(port) 握手探针超时"
            shoes_stop(started)
            lock.lock()
            let superseded = generation != startGeneration
            lock.unlock()
            if superseded {
                throw GatewayB2KernelError.startFailed(
                    reason: "shoes 内核启动已被新节点切换取代"
                        + "（fail-closed，不发布旧节点端口）")
            }
        }
        throw GatewayB2KernelError.startFailed(
            reason: "shoes 内核启动失败（fail-closed）：\(lastReason)")
        #else
        throw GatewayB2KernelError.kernelMissing(
            reason: unavailableReason)
        #endif
    }

    /// SOCKS5 握手探针：连 127.0.0.1:port 发 greeting，
    /// 5 秒内收到 [0x05, 0x00] 才算入站就绪。
    static func probeSocks(port: UInt16) async -> Bool {
        guard let nwPort = NWEndpoint.Port(rawValue: port) else {
            return false
        }
        let connection = NWConnection(
            host: NWEndpoint.Host("127.0.0.1"), port: nwPort, using: .tcp)
        let queue = DispatchQueue(label: "wherevercode.shoes-probe")
        return await withCheckedContinuation { continuation in
            let lock = NSLock()
            var settled = false
            func finish(_ ok: Bool) {
                lock.lock()
                if settled { lock.unlock(); return }
                settled = true
                lock.unlock()
                connection.cancel()
                continuation.resume(returning: ok)
            }
            queue.asyncAfter(deadline: .now() + 5) { finish(false) }
            connection.stateUpdateHandler = { state in
                switch state {
                case .ready:
                    connection.send(
                        content: GatewaySocks5Client.greeting,
                        completion: .contentProcessed { error in
                            if error != nil { finish(false); return }
                            connection.receive(
                                minimumIncompleteLength: 2,
                                maximumLength: 16
                            ) { data, _, _, _ in
                                finish(data.map(
                                    GatewaySocks5Client.isGreetingReply)
                                    ?? false)
                            }
                        })
                case .failed, .cancelled:
                    finish(false)
                default:
                    break
                }
            }
            connection.start(queue: queue)
        }
    }

    public func stop() {
        lock.lock()
        let currentHandle = handle
        handle = 0
        runningPort = nil
        runningNode = nil
        startGeneration += 1
        lock.unlock()
        #if canImport(Shoes)
        if currentHandle != 0 {
            shoes_stop(Int(currentHandle))
        }
        #endif
    }
}
