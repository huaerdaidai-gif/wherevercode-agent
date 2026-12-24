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
            frameworkLinked: false, ffiVersion: "0.3.8",
            manifest: manifest) {
            XCTFail("unlinked framework must be unavailable")
        }
        // FFI 版本不符 / 缺失：拒绝加载。
        if case .available = GatewayShoesKernelAvailability.decide(
            frameworkLinked: true, ffiVersion: "0.3.7",
            manifest: manifest) {
            XCTFail("wrong ffi version must be unavailable")
        }
        if case .available = GatewayShoesKernelAvailability.decide(
            frameworkLinked: true, ffiVersion: nil,
            manifest: manifest) {
            XCTFail("missing ffi version must be unavailable")
        }
        // 清单随包但哈希/版本不符：拒绝。
        var bad = goodManifest()
        bad.version = "9.9.9"
        if case .available = GatewayShoesKernelAvailability.decide(
            frameworkLinked: true, ffiVersion: "0.3.8",
            manifest: bad) {
            XCTFail("bad manifest must be unavailable")
        }
        // 链入 + 版本钉版一致（清单不随包亦可，运行时以
        // FFI version 为准）。
        XCTAssertEqual(
            GatewayShoesKernelAvailability.decide(
                frameworkLinked: true, ffiVersion: "0.3.8",
                manifest: manifest),
            .available)
        XCTAssertEqual(
            GatewayShoesKernelAvailability.decide(
                frameworkLinked: true, ffiVersion: "0.3.8"),
            .available)
    }

    func testKernelAvailabilityMatchesLinkState() async {
        // SPM 纯逻辑构建无 xcframework：恒不可用、start 抛
        // kernelMissing；Xcode 构建链入且版本一致才可用。
        let kernel = GatewayShoesKernel(manifest: goodManifest())
        XCTAssertEqual(
            kernel.isAvailable,
            GatewayShoesKernel.frameworkLinked
                && GatewayShoesKernel.ffiVersion == "0.3.8")
        if !kernel.isAvailable {
            XCTAssertFalse(kernel.unavailableReason.isEmpty)
            do {
                _ = try await kernel.start(node: anyTLSNode())
                XCTFail("unavailable kernel must throw")
            } catch let error as GatewayB2KernelError {
                if case .kernelMissing = error {
                    // expected: fail-closed, never direct fallback
                } else {
                    XCTFail("expected kernelMissing, got \(error)")
                }
            } catch {
                XCTFail("unexpected error \(error)")
            }
        }
        kernel.stop()
        kernel.stop()
    }

    // MARK: SOCKS5 上游编解码

    func testSocks5ConnectRequestDomainAndIPv4() {
        let domain = GatewaySocks5Client.connectRequest(
            host: "chatgpt.com", port: 443)
        XCTAssertEqual(
            domain.map { [UInt8]($0) },
            [0x05, 0x01, 0x00, 0x03, 11]
                + Array("chatgpt.com".utf8) + [0x01, 0xBB])
        let v4 = GatewaySocks5Client.connectRequest(
            host: "1.2.3.4", port: 80)
        XCTAssertEqual(
            v4.map { [UInt8]($0) },
            [0x05, 0x01, 0x00, 0x01, 1, 2, 3, 4, 0x00, 0x50])
        XCTAssertNil(GatewaySocks5Client.connectRequest(
            host: "", port: 443))
        XCTAssertTrue(GatewaySocks5Client.isGreetingReply(
            Data([0x05, 0x00])))
        XCTAssertFalse(GatewaySocks5Client.isGreetingReply(
            Data([0x05, 0xFF])))
    }

    func testSocks5ParseReply() {
        // 成功应答（IPv4 bound）+ 隧道数据同包：consumed 精确。
        let ok = Data([0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1,
                       0x46, 0xA0, 0x16, 0x03])
        let parsed = GatewaySocks5Client.parseReply(ok)
        XCTAssertEqual(parsed?.ok, true)
        XCTAssertEqual(parsed?.consumed, 10)
        // 域名 bound。
        let dom = Data([0x05, 0x00, 0x00, 0x03, 3]
            + Array("a.b".utf8) + [0x00, 0x50])
        XCTAssertEqual(
            GatewaySocks5Client.parseReply(dom)?.consumed, 10)
        // IPv6 bound（ATYP=0x04）：consumed = 4+16+2。
        let v6 = Data([0x05, 0x00, 0x00, 0x04]
            + [UInt8](repeating: 0, count: 15) + [1, 0x01, 0xBB])
        XCTAssertEqual(GatewaySocks5Client.parseReply(v6)?.ok, true)
        XCTAssertEqual(GatewaySocks5Client.parseReply(v6)?.consumed, 22)
        // REP 拒绝 / 数据不足 / 版本错。
        XCTAssertEqual(GatewaySocks5Client.parseReply(
            Data([0x05, 0x05, 0x00, 0x01]))?.ok, false)
        XCTAssertNil(GatewaySocks5Client.parseReply(
            Data([0x05, 0x00, 0x00])))
        XCTAssertEqual(GatewaySocks5Client.parseReply(
            Data([0x04, 0x00, 0x00, 0x01]))?.ok, false)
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
