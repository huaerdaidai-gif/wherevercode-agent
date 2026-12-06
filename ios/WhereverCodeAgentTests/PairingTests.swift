import XCTest
@testable import WhereverCodeAgent

final class PairingTests: XCTestCase {
    private func base64URL(_ s: String) -> String {
        Data(s.utf8).base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    func testParseURLForm() {
        let u = base64URL("https://example.com")
        let payload = PairingPayload.parse("wherevercode://pair?u=\(u)&c=v5pair_abc123")
        XCTAssertEqual(payload?.baseURLString, "https://example.com")
        XCTAssertEqual(payload?.code, "v5pair_abc123")
    }

    func testParseJSONForm() {
        let payload = PairingPayload.parse("{\"base_url\":\"https://example.com\",\"code\":\"v5pair_xyz\"}")
        XCTAssertEqual(payload?.baseURLString, "https://example.com")
        XCTAssertEqual(payload?.code, "v5pair_xyz")
    }

    func testParseRejectsInvalid() {
        XCTAssertNil(PairingPayload.parse(""))
        XCTAssertNil(PairingPayload.parse("not a link"))
        XCTAssertNil(PairingPayload.parse("{\"base_url\":\"https://example.com\",\"code\":\"badcode\"}"))
        XCTAssertNil(PairingPayload.parse("{\"base_url\":\"ftp://example.com\",\"code\":\"v5pair_x\"}"))
        let u = base64URL("https://example.com")
        XCTAssertNil(PairingPayload.parse("wherevercode://pair?u=\(u)&c=wrong_abc"))
        XCTAssertNil(PairingPayload.parse("wherevercode://channel?u=\(u)&c=v5pair_abc"))
    }

    func testSummaryEmptyAddress() {
        let s = PlatformConnectionSummary(address: "", hasToken: false, status: .unknown)
        XCTAssertEqual(s.whereLine, "未连接平台")
        XCTAssertEqual(s.reachLine, "尚未检查连接")
        XCTAssertEqual(s.credentialLine, "凭证：未保存")
    }

    func testSummaryConnected() {
        let s = PlatformConnectionSummary(address: "https://example.com/some/path", hasToken: true, status: .connected("ignored"))
        XCTAssertEqual(s.whereLine, "平台：example.com")
        XCTAssertEqual(s.reachLine, "已连接，平台可用")
        XCTAssertEqual(s.credentialLine, "凭证：已保存在本机")
    }

    func testSummaryStatuses() {
        XCTAssertEqual(PlatformConnectionSummary(address: "https://a.com", hasToken: false, status: .notConfigured("还没有填写平台地址。")).reachLine, "还没有填写平台地址。")
        XCTAssertEqual(PlatformConnectionSummary(address: "https://a.com", hasToken: false, status: .checking).reachLine, "正在检查连接…")
        XCTAssertEqual(PlatformConnectionSummary(address: "https://a.com", hasToken: false, status: .failed("超时")).reachLine, "连接失败：超时")
    }
}
