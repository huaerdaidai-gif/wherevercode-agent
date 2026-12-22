// WhereverCode Agent — iOS tests
//
// 网关阶段 A 探针纯逻辑：默认关、fail-closed 决策、
// CONNECT 解析、绝对 URI 改写、URLSession 代理配置。
// 不起真代理、不发真请求；真机覆盖结论待 Funk 验（NOT_RUN）。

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

    func testTokenEchoURL() {
        let token = GatewayProbeToken.make()
        XCTAssertEqual(token.count, 16)
        XCTAssertEqual(token, token.lowercased())
        let url = GatewayProbeToken.echoURL(token: token)
        XCTAssertEqual(url.scheme, "https")
        XCTAssertEqual(url.host, "httpbin.org")
        XCTAssertTrue(url.absoluteString.contains("gwprobe=\(token)"))
    }

    func testURLSessionConfigurationCarriesLoopbackProxyNoFailover() {
        let configuration = GatewayProbeConfiguration.urlSessionConfiguration(port: 18080)
        XCTAssertEqual(configuration.proxyConfigurations.count, 1)
        XCTAssertEqual(configuration.proxyConfigurations.first?.allowFailover, false)
    }
}
