// WhereverCode Agent — iOS tests
//
// shoes 内核接线层纯逻辑（任务 79db48d3）：配置渲染与安卓
// GatewayB2CoreConfig 同形、清单解析/哈希校验负例、可用性
// 判定 fail-closed、FFI 未接通前内核恒不可用。不起真内核、
// 不发真请求；真机/真实节点 NOT_RUN。

import Foundation
import XCTest
@testable import WhereverCodeAgent

final class GatewayShoesKernelTests: XCTestCase {

    private let uuid = "11111111-2222-3333-4444-555555555555"
    private let hashA = String(repeating: "a", count: 64)
    private let hashB = String(repeating: "0123456789abcdef", count: 4)

    private func anyTLSNode() -> GatewayB2NodeConfig {
        GatewayB2NodeConfig(
            server: "jp.example.com", port: 8443,
            sni: "jp.example.com", type: .anyTLS,
            password: "secret-pass")
    }

    private func vlessNode() -> GatewayB2NodeConfig {
        GatewayB2NodeConfig(
            server: "hk.example.com", port: 443, uuid: uuid,
            realityPublicKey: "PUBKEY", shortId: "abcd",
            sni: "www.microsoft.com", type: .vlessReality)
    }

    private func goodManifest() -> GatewayShoesKernelManifest {
        GatewayShoesKernelManifest(
            version: "0.3.8", tag: "v0.3.8",
            commit: "0123456789abcdef0123456789abcdef01234567",
            deploymentTarget: "17.0",
            fileHashes: [
                "Cargo.lock": hashA,
                "include/shoes.h": hashB,
            ])
    }

    // MARK: 配置渲染

    func testRenderAnyTLSMatchesAndroidShape() throws {
        let yaml = try GatewayShoesCoreConfig.render(
            node: anyTLSNode(), socksPort: 11082)
        XCTAssertTrue(yaml.contains("- address: \"127.0.0.1:11082\""))
        XCTAssertTrue(yaml.contains("    type: socks"))
        XCTAssertTrue(yaml.contains(
            "        address: \"jp.example.com:8443\""))
        XCTAssertTrue(yaml.contains("          type: tls"))
        XCTAssertTrue(yaml.contains("          verify: true"))
        XCTAssertTrue(yaml.contains(
            "          sni_hostname: \"jp.example.com\""))
        XCTAssertTrue(yaml.contains("            type: anytls"))
        XCTAssertTrue(yaml.contains(
            "            password: \"secret-pass\""))
        XCTAssertTrue(yaml.contains("            udp_enabled: true"))
        XCTAssertTrue(yaml.hasSuffix("\n"))
    }

    func testRenderVlessRealityMatchesAndroidShape() throws {
        let yaml = try GatewayShoesCoreConfig.render(
            node: vlessNode(), socksPort: 11080)
        XCTAssertTrue(yaml.contains("          type: reality"))
        XCTAssertTrue(yaml.contains("          public_key: \"PUBKEY\""))
        XCTAssertTrue(yaml.contains("          short_id: \"abcd\""))
        XCTAssertTrue(yaml.contains(
            "          sni_hostname: \"www.microsoft.com\""))
        XCTAssertTrue(yaml.contains("          vision: true"))
        XCTAssertTrue(yaml.contains("            type: vless"))
        XCTAssertTrue(yaml.contains("            user_id: \"\(uuid)\""))
    }

    func testRenderEscapesQuotesAndBackslashes() throws {
        var node = anyTLSNode()
        node.password = "a\"b\\c"
        let yaml = try GatewayShoesCoreConfig.render(
            node: node, socksPort: 11082)
        XCTAssertTrue(yaml.contains(
            "            password: \"a\\\"b\\\\c\""))
    }

    func testRenderRejectsInvalidPortAndNode() {
        XCTAssertThrowsError(
            try GatewayShoesCoreConfig.render(
                node: anyTLSNode(), socksPort: 0))
        XCTAssertThrowsError(
            try GatewayShoesCoreConfig.render(
                node: anyTLSNode(), socksPort: 65536))
        var bad = anyTLSNode()
        bad.password = ""
        XCTAssertThrowsError(
            try GatewayShoesCoreConfig.render(
                node: bad, socksPort: 11082))
    }

    // MARK: 清单解析与校验

    func testParseManifest() {
        let text = """
        shoes_version=0.3.8
        shoes_tag=v0.3.8
        shoes_commit=0123456789abcdef0123456789abcdef01234567
        deployment_target=17.0
        \(hashA)  Cargo.lock
        \(hashB)  include/shoes.h
        """
        let manifest = GatewayShoesKernelManifest.parse(text)
        XCTAssertEqual(manifest.version, "0.3.8")
        XCTAssertEqual(manifest.tag, "v0.3.8")
        XCTAssertEqual(
            manifest.commit,
            "0123456789abcdef0123456789abcdef01234567")
        XCTAssertEqual(manifest.fileHashes["Cargo.lock"], hashA)
        XCTAssertEqual(manifest.fileHashes["include/shoes.h"], hashB)
        XCTAssertNil(manifest.rejectionReason())
        XCTAssertNil(manifest.rejectionReason(
            expectedHashes: ["include/shoes.h": hashB]))
    }

    func testManifestRejectsWrongVersionTagCommit() {
        var manifest = goodManifest()
        manifest.version = "0.3.7"
        XCTAssertNotNil(manifest.rejectionReason())
        manifest = goodManifest()
        manifest.tag = "v0.3.7"
        XCTAssertNotNil(manifest.rejectionReason())
        manifest = goodManifest()
        manifest.commit = nil
        XCTAssertNotNil(manifest.rejectionReason())
        manifest = goodManifest()
        manifest.fileHashes = [:]
        XCTAssertNotNil(manifest.rejectionReason())
    }

    func testManifestRejectsHashMismatchAndMissingEntry() {
        let manifest = goodManifest()
        XCTAssertNotNil(manifest.rejectionReason(
            expectedHashes: [
                "include/shoes.h": String(repeating: "f", count: 64),
            ]))
        XCTAssertNotNil(manifest.rejectionReason(
            expectedHashes: ["libshoes.a": hashA]))
    }

    // MARK: 可用性判定 fail-closed

    func testAvailabilityFailClosedMatrix() {
        let manifest = goodManifest()
        // xcframework 未链入。
        if case .available = GatewayShoesKernelAvailability.decide(
            frameworkLinked: false, manifest: manifest,
            ffiWired: true) {
            XCTFail("unlinked framework must be unavailable")
        }
        // 清单缺失。
        if case .available = GatewayShoesKernelAvailability.decide(
            frameworkLinked: true, manifest: nil, ffiWired: true) {
            XCTFail("missing manifest must be unavailable")
        }
        // FFI 未接通（当前阶段）：打包齐也不报可用。
        if case .available = GatewayShoesKernelAvailability.decide(
            frameworkLinked: true, manifest: manifest,
            ffiWired: false) {
            XCTFail("unwired FFI must be unavailable")
        }
        // 三者齐才可用。
        XCTAssertEqual(
            GatewayShoesKernelAvailability.decide(
                frameworkLinked: true, manifest: manifest,
                ffiWired: true),
            .available)
    }

    func testKernelUnavailableUntilFFIWired() async {
        XCTAssertFalse(GatewayShoesKernel.ffiWired)
        let kernel = GatewayShoesKernel(manifest: goodManifest())
        XCTAssertFalse(kernel.isAvailable)
        XCTAssertFalse(kernel.unavailableReason.isEmpty)
        do {
            _ = try await kernel.start(node: anyTLSNode())
            XCTFail("kernel must throw before FFI is wired")
        } catch let error as GatewayB2KernelError {
            if case .kernelMissing = error {
                // expected: fail-closed, never direct fallback
            } else {
                XCTFail("expected kernelMissing, got \(error)")
            }
        } catch {
            XCTFail("unexpected error \(error)")
        }
        kernel.stop()
        kernel.stop()
    }

    func testKernelRejectsInvalidNodeBeforeAvailability() async {
        let kernel = GatewayShoesKernel(manifest: goodManifest())
        var bad = anyTLSNode()
        bad.password = ""
        do {
            _ = try await kernel.start(node: bad)
            XCTFail("invalid node must throw")
        } catch let error as GatewayB2KernelError {
            if case .startFailed = error {
                // expected
            } else {
                XCTFail("expected startFailed, got \(error)")
            }
        } catch {
            XCTFail("unexpected error \(error)")
        }
    }
}
