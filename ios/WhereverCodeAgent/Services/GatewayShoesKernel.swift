// WhereverCode Agent — iOS
//
// 网关形态一出站内核（shoes xcframework）接线层，任务 79db48d3。
//
// 现状如实标注（不假装通）：CI 的 shoes-kernel job 已按钉版
// v0.3.8（与安卓 android/tools/provision-shoes.sh 同版）编译
// aarch64-apple-ios / aarch64-apple-ios-sim static lib 并打包
// Shoes.xcframework，gate-run / package-ipa 下载到
// ios/Frameworks 后校验存在、缺失 fail-closed；本文件与
// project.pbxproj 把该 xcframework 链进 App target。
//
// 但 v0.3.8 的 C FFI 头（include/shoes.h）本地尚未核实：
// github.com 下载 cfal/shoes 的审批卡仍待 wesly 批（2026-12-24
// 17:25 申请），未批不冒充已下载、不猜 FFI 符号与签名。因此
// GatewayShoesKernel.isAvailable 在 FFI 接通前恒为 false、
// start 恒抛 kernelMissing，节点路由继续 fail-closed，绝不
// 直连兜底、绝不报可用。审批通过并核对 shoes.h 后，只需在本
// 文件内把 start/stop 接到真实 FFI（配置渲染与清单校验已就绪），
// 纯逻辑与 UI 不动。
//
// 本文件只依赖 Foundation，可进 SPM 纯逻辑 target（macOS
// swift test 无 xcframework 也能编）与 Xcode App target 双端
// 编译；Shoes 模块仅在能 import 时引入（Xcode + xcframework
// 在场），SPM 纯逻辑构建不依赖它。节点密钥只进配置渲染结果，
// 不进 description / 错误信息 / 日志。

import Foundation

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
/// 校验：钉版 version/tag/commit 必须与期望一致，清单里每个
/// sha256 条目必须是合法 64 位 hex。任一不符即不可用
/// （fail-closed），不链接、不加载、不报可用。
public struct GatewayShoesKernelManifest: Equatable, Sendable {
    public var version: String?
    public var tag: String?
    public var commit: String?
    public var deploymentTarget: String?
    /// sha256 -> 文件路径（清单中 `shasum -a 256` 输出行）。
    public var fileHashes: [String: String]

    public init(
        version: String? = nil, tag: String? = nil,
        commit: String? = nil, deploymentTarget: String? = nil,
        fileHashes: [String: String] = [:]
    ) {
        self.version = version
        self.tag = tag
        self.commit = commit
        self.deploymentTarget = deploymentTarget
        self.fileHashes = fileHashes
    }

    /// 与安卓 provision-shoes.sh / CI workflow 同一钉版。
    public static let pinnedVersion = "0.3.8"
    public static let pinnedTag = "v0.3.8"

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
                case "shoes_commit": manifest.commit = value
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
        guard let commit, commit.count >= 7,
              commit.allSatisfy({ $0.isHexDigit }) else {
            return "shoes 内核 commit 缺失或无效，拒绝加载（fail-closed）"
        }
        guard !fileHashes.isEmpty else {
            return "shoes 内核清单无 sha256 条目，拒绝加载（fail-closed）"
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

    public static func decide(
        frameworkLinked: Bool,
        manifest: GatewayShoesKernelManifest?,
        ffiWired: Bool,
        expectedHashes: [String: String] = [:]
    ) -> Decision {
        guard frameworkLinked else {
            return .unavailable(
                reason: "iOS 出站内核 xcframework 未链入"
                    + "（Shoes.xcframework 缺失），节点路由 fail-closed")
        }
        guard let manifest else {
            return .unavailable(
                reason: "iOS 出站内核清单缺失"
                    + "（shoes-kernel-manifest.txt 未随包），"
                    + "节点路由 fail-closed")
        }
        if let reason = manifest.rejectionReason(
            expectedHashes: expectedHashes) {
            return .unavailable(reason: reason)
        }
        guard ffiWired else {
            return .unavailable(
                reason: "shoes 内核已打包但 Swift FFI 尚未接通"
                    + "（v0.3.8 shoes.h 待核实），节点路由 fail-closed，"
                    + "不冒充可用")
        }
        return .available
    }
}

// MARK: - 内核实现（FFI 未接通前恒 fail-closed）

/// shoes xcframework 内核实现。当前阶段：xcframework 已由 CI
/// 构建并链入 App target（project.pbxproj Frameworks 阶段），
/// 配置渲染与清单校验已就绪；但 v0.3.8 C FFI 头本地未核实
/// （下载审批待 wesly 批），start/stop 尚未接真实 FFI，故
/// isAvailable 恒 false、start 恒抛 kernelMissing。核对
/// shoes.h 后在此接 FFI 并把 ffiWired 置真，判定逻辑不变。
public final class GatewayShoesKernel: GatewayB2OutboundKernel,
    @unchecked Sendable {
    /// FFI 是否已接通真实 shoes.h 符号。未核实前恒 false。
    public static let ffiWired = false

    /// 本构建是否链入了 Shoes 模块（Xcode + xcframework 在场
    /// 时为 true；SPM 纯逻辑构建为 false）。
    public static var frameworkLinked: Bool {
        #if canImport(Shoes)
        return true
        #else
        return false
        #endif
    }

    private let manifest: GatewayShoesKernelManifest?
    private let lock = NSLock()
    private var runningPort: UInt16?

    public init(manifest: GatewayShoesKernelManifest? = nil) {
        self.manifest = manifest
    }

    public var availability: GatewayShoesKernelAvailability.Decision {
        GatewayShoesKernelAvailability.decide(
            frameworkLinked: Self.frameworkLinked,
            manifest: manifest,
            ffiWired: Self.ffiWired)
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
        // 先校验节点与配置渲染，参数无效即 fail-closed 明说，
        // 不把半成品配置交给内核。端口 0 仅作渲染校验占位，
        // 真实 SOCKS 端口在 FFI 接通后由内核回填。
        if let reason = node.validate() {
            throw GatewayB2KernelError.startFailed(
                reason: "节点参数无效，内核未启动（fail-closed）：\(reason)")
        }
        guard isAvailable else {
            throw GatewayB2KernelError.kernelMissing(
                reason: unavailableReason)
        }
        // FFI 接通后在此：渲染配置落私有目录 0600、调 shoes
        // FFI 起本地 SOCKS5 入站、探针就绪后回填端口。当前
        // isAvailable 恒 false，此分支不可达，保留 fail-closed。
        throw GatewayB2KernelError.kernelMissing(
            reason: unavailableReason)
    }

    public func stop() {
        lock.lock()
        runningPort = nil
        lock.unlock()
        // FFI 接通后在此调 shoes FFI 停止并删配置；当前无
        // 运行中内核，幂等无操作。
    }
}
