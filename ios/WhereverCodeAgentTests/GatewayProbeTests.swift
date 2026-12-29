// WhereverCode Agent — iOS tests
//
// 网关阶段 A 探针纯逻辑：默认关、fail-closed 决策、
// CONNECT 解析、绝对 URI 改写、URLSession 代理配置、allowlist/私网/非法端口不 trap 负例。
// 不起真代理、不发真请求；真机覆盖结论待 Funk 验（NOT_RUN）。
// 返工轮新增 allowlist/私网解析/非法端口不 trap 负例。

import Foundation
import XCTest
@testable import WhereverCodeAgent

final class GatewayProbeTests: XCTestCase {

    func testDefaultOffAndFailClosedDecision() {
        XCTAssertFalse(GatewayProbePolicy.defaultEnabled)
        XCTAssertEqual(
            GatewayProbePolicy.decision(enabled: false, proxyPort: 8080),
            .disabled)
        XCTAssertEqual(
            GatewayProbePolicy.decision(enabled: true, proxyPort: 8080),
            .viaProxy(port: 8080))
        // 开关开但代理没起来：拒绝加载，绝不退回直连。
        if case .failClosed = GatewayProbePolicy.decision(
            enabled: true, proxyPort: nil) {
            // expected
        } else {
            XCTFail("enabled without proxy port must fail closed")
        }
        if case .failClosed = GatewayProbePolicy.decision(
            enabled: true, proxyPort: 0) {
            // expected
        } else {
            XCTFail("port 0 must fail closed")
        }
    }

    func testConnectParse() {
        let parsed = GatewayConnectRequest.parse(
            headerText: "CONNECT httpbin.org:443 HTTP/1.1\r\nHost: httpbin.org:443")
        XCTAssertEqual(parsed, GatewayConnectRequest(host: "httpbin.org", port: 443))
        XCTAssertEqual(
            GatewayConnectRequest.parseAuthority("[::1]:8443"),
            GatewayConnectRequest(host: "::1", port: 8443))
        XCTAssertNil(GatewayConnectRequest.parse(
            headerText: "GET https://httpbin.org/ HTTP/1.1"))
        XCTAssertNil(GatewayConnectRequest.parseAuthority("httpbin.org"))
        XCTAssertNil(GatewayConnectRequest.parseAuthority("httpbin.org:0"))
        XCTAssertNil(GatewayConnectRequest.parseAuthority(":443"))
    }

    func testAbsoluteHTTPRewriteStripsProxyHeaders() {
        let rewritten = GatewayProxyConnection.rewriteAbsoluteHTTP(
            headerText: "GET http://example.com/a?b=1 HTTP/1.1\r\n"
                + "Host: example.com\r\nProxy-Connection: keep-alive")
        XCTAssertEqual(rewritten?.host, "example.com")
        XCTAssertEqual(rewritten?.port, 80)
        XCTAssertEqual(rewritten?.path, "/a?b=1")
        XCTAssertTrue(rewritten?.head.hasPrefix("GET /a?b=1 HTTP/1.1\r\n") ?? false)
        XCTAssertFalse(rewritten?.head.contains("Proxy-Connection") ?? true)
        XCTAssertNil(GatewayProxyConnection.rewriteAbsoluteHTTP(
            headerText: "GET https://example.com/ HTTP/1.1\r\nHost: example.com"))
    }


    func testRuntimeSnapshotLocalProxyDefaultsNil() {
        let snap = GatewayB2Runtime.Snapshot()
        XCTAssertNil(snap.localHttpPort)
        XCTAssertNil(snap.localSocksPort)
        XCTAssertNil(snap.localProxyError)
    }

    func testLocalProxyPortsAlignAndroid() {
        XCTAssertEqual(GatewayLocalProxy.httpPort, 18080)
        XCTAssertEqual(GatewayLocalProxy.socksPort, 18081)
        XCTAssertTrue(GatewayLocalProxy.failureReason(
            httpPort: 18080, socksPort: 18081,
            error: GatewayProbeError.noPort).contains("未换随机端口"))
    }

    func testSocks5ServerParse() {
        XCTAssertEqual(
            GatewaySocks5Server.parseGreeting(Data([0x05, 0x01, 0x00]))?.accepted,
            true)
        XCTAssertEqual(
            GatewaySocks5Server.parseGreeting(Data([0x05, 0x01, 0x02]))?.accepted,
            false)
        XCTAssertNil(GatewaySocks5Server.parseGreeting(Data([0x05])))
        // 域名 CONNECT
        var req = Data([0x05, 0x01, 0x00, 0x03, 11])
        req.append(Data("example.com".utf8))
        req.append(contentsOf: [0x01, 0xBB])
        XCTAssertEqual(
            GatewaySocks5Server.parseRequest(req),
            .request(host: "example.com", port: 443, consumed: req.count))
        // IPv4 / IPv6
        XCTAssertEqual(
            GatewaySocks5Server.parseRequest(Data(
                [0x05, 0x01, 0x00, 0x01, 93, 184, 216, 34, 0, 80])),
            .request(host: "93.184.216.34", port: 80, consumed: 10))
        var v6 = Data([0x05, 0x01, 0x00, 0x04])
        v6.append(Data(repeating: 0, count: 15)); v6.append(1)
        v6.append(contentsOf: [0x1F, 0x90])
        XCTAssertEqual(
            GatewaySocks5Server.parseRequest(v6),
            .request(host: "0:0:0:0:0:0:0:1", port: 8080, consumed: 22))
        // 负例：非 CONNECT、截断、零端口
        XCTAssertEqual(
            GatewaySocks5Server.parseRequest(Data(
                [0x05, 0x02, 0x00, 0x01, 1, 2, 3, 4, 0, 80])), .invalid)
        XCTAssertEqual(
            GatewaySocks5Server.parseRequest(Data([0x05, 0x01])), .needMore)
        XCTAssertEqual(
            GatewaySocks5Server.parseRequest(Data(
                [0x05, 0x01, 0x00, 0x01, 1, 2, 3, 4, 0, 0])), .invalid)
    }

    func testStartLocalOccupiedFailsClosedNoHalfOpen() async throws {
        let first = GatewayLoopbackProxy()
        _ = try await first.start()
        let local = try await first.startLocal(httpPort: 0, socksPort: 0)
        XCTAssertGreaterThan(local.httpPort, 0)
        XCTAssertGreaterThan(local.socksPort, 0)
        defer { first.stop() }
        // 第二个代理抢同一固定端口：必须抛错、全关、不换随机。
        let second = GatewayLoopbackProxy()
        _ = try await second.start()
        defer { second.stop() }
        do {
            _ = try await second.startLocal(
                httpPort: local.httpPort, socksPort: 0)
            XCTFail("occupied local port must fail closed")
        } catch {
            XCTAssertNil(second.localHttpPort)
            XCTAssertNil(second.localSocksPort)
            XCTAssertTrue(
                second.localError?.contains("未换随机端口") ?? false)
        }
        // 未启动主代理直接开本地：拒绝。
        let idle = GatewayLoopbackProxy()
        do {
            _ = try await idle.startLocal(httpPort: 0, socksPort: 0)
            XCTFail("local proxy requires main proxy")
        } catch {
            XCTAssertNil(idle.localHttpPort)
        }
    }

    func testTokenEchoURL() {
        let token = GatewayProbeToken.make()
        XCTAssertEqual(token.count, 16)
        XCTAssertEqual(token, token.lowercased())
        let url = GatewayProbeToken.echoURL(token: token)
        XCTAssertEqual(url.scheme, "https")
        XCTAssertEqual(url.host, "httpbin.org")
        XCTAssertTrue(url.absoluteString.contains("gwprobe=\(token)"))
    }

    @available(macOS 14.0, iOS 17.0, *)
    func testURLSessionConfigurationCarriesLoopbackProxyNoFailover() {
        let configuration = GatewayProbeConfiguration.urlSessionConfiguration(
            port: 18080,
            credential: GatewayCallerCredential(username: "gwprobe", password: "test-only"))
        XCTAssertEqual(configuration.proxyConfigurations.count, 1)
        XCTAssertEqual(configuration.proxyConfigurations.first?.allowFailover, false)
    }

    func testDestinationAllowlistRejectsEverythingElse() {
        XCTAssertTrue(GatewayDestinationPolicy.isAllowed(
            host: "httpbin.org", port: 443, plainHTTP: false))
        XCTAssertTrue(GatewayDestinationPolicy.isAllowed(
            host: "ws.postman-echo.com", port: 443, plainHTTP: false))
        XCTAssertTrue(GatewayDestinationPolicy.isAllowed(
            host: "HTTPBIN.ORG.", port: 443, plainHTTP: false))
        XCTAssertTrue(GatewayDestinationPolicy.isAllowed(
            host: "httpbin.org", port: 80, plainHTTP: true))
        for (host, port, plain) in [
            ("example.com", UInt16(443), false), ("8.8.8.8", 443, false),
            ("127.0.0.1", 443, false), ("192.168.1.1", 443, false),
            ("10.0.0.1", 80, true), ("::1", 443, false),
            ("fe80::1", 443, false), ("httpbin.org", 8443, false),
            ("httpbin.org", 80, false), ("ws.postman-echo.com", 80, true),
            ("example.com", 80, true), ("httpbin.org.evil.com", 443, false),
        ] {
            XCTAssertFalse(GatewayDestinationPolicy.isAllowed(
                host: host, port: port, plainHTTP: plain), "\(host):\(port)")
        }
    }

    func testResolvedPrivateAddressRejectsWholeDestination() {
        XCTAssertTrue(GatewayDestinationPolicy.isPublicAddress("93.184.216.34"))
        for ip in ["127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.0.1",
                   "169.254.1.1", "100.64.0.1", "0.0.0.0", "224.0.0.1",
                   "::1", "fe80::1", "fd00::1", "ff02::1",
                   "::ffff:127.0.0.1", "not-an-ip"] {
            XCTAssertFalse(GatewayDestinationPolicy.isPublicAddress(ip), ip)
            // 私网条目永不选中；只有私网时拒绝
            XCTAssertEqual(GatewayDestinationPolicy.validatedAddress(
                [ip, "93.184.216.34"]), "93.184.216.34", ip)
            XCTAssertNil(GatewayDestinationPolicy.validatedAddress([ip]), ip)
        }
        XCTAssertEqual(GatewayDestinationPolicy.validatedAddress(
            ["93.184.216.34"]), "93.184.216.34")
        XCTAssertNil(GatewayDestinationPolicy.validatedAddress([]))
    }

    func testVpnFakeIPAcceptedButRealPrivateStillRejects() {
        // Clash/sing-box fake-ip：allowlist 主机解析到此段不误判 403
        for ip in ["198.18.0.1", "198.19.255.254", "fc00::1", "fc3f::1",
                   "fdfe:dcba:9876::1", "fdfe:dcba:9876:1234::5"] {
            XCTAssertTrue(GatewayDestinationPolicy.isVpnFakeIP(ip), ip)
            XCTAssertEqual(
                GatewayDestinationPolicy.validatedAddress([ip]), ip)
        }
        // A/AAAA fake-ip 并存优先 IPv4 fake-ip；私网混入永不选中
        XCTAssertEqual(GatewayDestinationPolicy.validatedAddress(
            ["fdfe:dcba:9876::7", "198.18.0.7"]), "198.18.0.7")
        XCTAssertEqual(GatewayDestinationPolicy.validatedAddress(
            ["192.168.1.1", "198.18.0.1"]), "198.18.0.1")
        XCTAssertNil(GatewayDestinationPolicy.validatedAddress(
            ["192.168.1.1", "fd00::1"]))
        XCTAssertFalse(GatewayDestinationPolicy.isVpnFakeIP("fd00::1"))
        XCTAssertFalse(GatewayDestinationPolicy.isVpnFakeIP("fdfe:dcba:9877::1"))
        XCTAssertFalse(GatewayDestinationPolicy.isVpnFakeIP("198.20.0.1"))
        XCTAssertFalse(GatewayDestinationPolicy.isVpnFakeIP("not-an-ip"))
    }

    func testIllegalPortsRejectedWithoutTrap() {
        // 超范围/负值/非法端口与 malformed authority：拒绝而非崩溃
        XCTAssertNil(GatewayProxyConnection.rewriteAbsoluteHTTP(
            headerText: "GET http://httpbin.org:70000/ HTTP/1.1\r\nHost: httpbin.org"))
        XCTAssertNil(GatewayProxyConnection.rewriteAbsoluteHTTP(
            headerText: "GET http://httpbin.org:-1/ HTTP/1.1\r\nHost: httpbin.org"))
        XCTAssertNil(GatewayProxyConnection.rewriteAbsoluteHTTP(
            headerText: "GET http://httpbin.org:0/ HTTP/1.1\r\nHost: httpbin.org"))
        XCTAssertNil(GatewayProxyConnection.rewriteAbsoluteHTTP(
            headerText: "GET http://user@httpbin.org/ HTTP/1.1\r\nHost: httpbin.org"))
        XCTAssertNil(GatewayConnectRequest.parseAuthority("httpbin.org:70000"))
        XCTAssertNil(GatewayConnectRequest.parseAuthority("httpbin.org:-1"))
        XCTAssertNil(GatewayConnectRequest.parseAuthority("httpbin.org:abc"))
        XCTAssertNil(GatewayConnectRequest.parseAuthority("[::1]443"))
        XCTAssertNil(GatewayConnectRequest.parseAuthority(":443"))
    }

    func testCallerCredentialRequiredBeforeForwarding() {
        let credential = GatewayCallerCredential(
            username: "gwprobe", password: "correct-test-password")
        let base = "CONNECT httpbin.org:443 HTTP/1.1\r\nHost: httpbin.org:443"
        // 无凭证 / 错误凭证 / 重复头 / 格式错：全部拒绝（407 路径）
        XCTAssertFalse(credential.isAuthorized(headerText: base))
        let wrong = GatewayCallerCredential(
            username: "gwprobe", password: "wrong-test-password")
        XCTAssertFalse(credential.isAuthorized(
            headerText: base + "\r\nProxy-Authorization: \(wrong.headerValue)"))
        XCTAssertFalse(credential.isAuthorized(
            headerText: base + "\r\nProxy-Authorization: Basic not-base64!!"))
        XCTAssertFalse(credential.isAuthorized(
            headerText: base + "\r\nProxy-Authorization: Bearer abc"))
        XCTAssertFalse(credential.isAuthorized(
            headerText: base
                + "\r\nProxy-Authorization: \(credential.headerValue)"
                + "\r\nProxy-Authorization: \(credential.headerValue)"))
        // 正确凭证（大小写不敏感的 scheme/头名）才放行
        XCTAssertTrue(credential.isAuthorized(
            headerText: base + "\r\nProxy-Authorization: \(credential.headerValue)"))
        XCTAssertTrue(credential.isAuthorized(
            headerText: "GET http://httpbin.org/get HTTP/1.1\r\nHost: httpbin.org"
                + "\r\nproxy-authorization: \(credential.headerValue)"))
    }

    func testCallerCredentialGeneratedUnpredictablePerStart() {
        let first = GatewayCallerCredential.make()
        let second = GatewayCallerCredential.make()
        XCTAssertEqual(first.password.count, 64) // 32 字节 hex
        XCTAssertNotEqual(first.password, second.password)
        XCTAssertFalse(first.isAuthorized(
            headerText: "CONNECT httpbin.org:443 HTTP/1.1\r\n"
                + "Proxy-Authorization: \(second.headerValue)"))
    }
}
