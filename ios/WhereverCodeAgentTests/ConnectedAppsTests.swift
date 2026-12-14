// WhereverCode Agent — iOS
//
// 公开 MCP「已连接应用」测试：owner API 请求构造、响应解析、
// 范围与状态映射。字段与服务端 handle_owner_api 一一对照。

import XCTest
@testable import WhereverCodeAgent

final class ConnectedAppsTests: XCTestCase {

    private func makeClient() -> PublicMcpOwnerClient {
        PublicMcpOwnerClient(
            baseURL: URL(string: "https://example.com")!,
            tokenProvider: { "owner-credential" })
    }

    func testPairingWindowRequestShape() throws {
        let request = try makeClient().makeRequest(
            method: "POST",
            path: "api/open/v1/public-mcp/pairing-window",
            jsonBody: ["seconds": 300])
        XCTAssertEqual(request.httpMethod, "POST")
        XCTAssertEqual(
            request.url?.absoluteString,
            "https://example.com/api/open/v1/public-mcp/pairing-window")
        XCTAssertEqual(
            request.value(forHTTPHeaderField: "Authorization"),
            "Bearer owner-credential")
        let body = try JSONSerialization.jsonObject(
            with: XCTUnwrap(request.httpBody)) as? [String: Any]
        XCTAssertEqual(body?["seconds"] as? Int, 300)
    }

    func testApproveBodyDefaultsToReadOnly() {
        let body = PublicMcpOwnerClient.approveBody(
            matchingCode: " 123456 ",
            requestedScopes: [
                PublicMcpScope.read, PublicMcpScope.messagesRead],
            grantMessagesRead: false)
        XCTAssertEqual(body["matching_code"] as? String, "123456")
        XCTAssertEqual(
            body["scopes"] as? [String], [PublicMcpScope.read])
    }

    func testApproveBodyGrantsMessagesOnlyWhenRequestedAndChecked() {
        let granted = PublicMcpOwnerClient.approveBody(
            matchingCode: "123456",
            requestedScopes: [
                PublicMcpScope.read, PublicMcpScope.messagesRead],
            grantMessagesRead: true)
        XCTAssertEqual(
            granted["scopes"] as? [String],
            [PublicMcpScope.read, PublicMcpScope.messagesRead])

        // 客户端没申请 messages.read 时，勾选也不能越权给。
        let notRequested = PublicMcpOwnerClient.approveBody(
            matchingCode: "123456",
            requestedScopes: [PublicMcpScope.read],
            grantMessagesRead: true)
        XCTAssertEqual(
            notRequested["scopes"] as? [String], [PublicMcpScope.read])
    }

    func testParsePendingRequests() throws {
        let json = """
        {"ok":true,"requests":[{"id":"a1","client_id":"cid",
        "client_name":"ChatGPT","client_verified":false,
        "callback_host":"chatgpt.com",
        "requested_scopes":["wherevercode.read",
        "wherevercode.messages.read"],
        "created_at":1000.0,"expires_at":1600.0,
        "available_channels":[{"id":"c1","name":"WhereverCode"}]}]}
        """
        let requests = try PublicMcpOwnerClient.parsePendingRequests(
            data: Data(json.utf8), statusCode: 200)
        XCTAssertEqual(requests.count, 1)
        XCTAssertEqual(requests[0].displayName, "ChatGPT")
        XCTAssertFalse(requests[0].clientVerified)
        XCTAssertEqual(requests[0].callbackHost, "chatgpt.com")
        XCTAssertTrue(requests[0].requestsMessagesRead)
    }

    func testParseAuthorizationsAndStatusMapping() throws {
        let json = """
        {"ok":true,"authorizations":[
        {"id":"a1","client_id":"cid","client_name":"",
        "client_verified":true,"callback_host":"claude.ai",
        "granted_scopes":["wherevercode.read"],
        "channel_ids":["c1","c2"],"status":"active",
        "created_at":1000.0,"decided_at":1100.0,
        "last_used_at":null,"revoked_at":null},
        {"id":"a2","client_id":"cid2","client_name":"Old",
        "client_verified":false,"callback_host":"chatgpt.com",
        "granted_scopes":[],"channel_ids":[],"status":"revoked",
        "created_at":900.0,"decided_at":950.0,
        "last_used_at":1200.0,"revoked_at":1300.0}]}
        """
        let authorizations = try PublicMcpOwnerClient.parseAuthorizations(
            data: Data(json.utf8), statusCode: 200)
        XCTAssertEqual(authorizations.count, 2)
        // 名字为空退回 client_id，不编名字。
        XCTAssertEqual(authorizations[0].displayName, "cid")
        XCTAssertEqual(authorizations[0].statusLabel, "已连接")
        XCTAssertEqual(authorizations[0].channelIDs.count, 2)
        XCTAssertNil(authorizations[0].lastUsedAt)
        XCTAssertEqual(authorizations[1].statusLabel, "已撤销")
        XCTAssertTrue(authorizations[1].isRevoked)
    }

    func testServerErrorSurfacedVerbatim() {
        let json = """
        {"ok":false,"error":"matching_mismatch",
        "message":"matching code mismatch"}
        """
        XCTAssertThrowsError(
            try PublicMcpOwnerClient.checkOK(
                data: Data(json.utf8), statusCode: 403)
        ) { error in
            let message = (error as? PublicMcpOwnerError)?.message ?? ""
            XCTAssertTrue(message.contains("403"))
            XCTAssertTrue(message.contains("matching_mismatch"))
            XCTAssertTrue(message.contains("matching code mismatch"))
        }
    }

    func testOwnerRequiredErrorSurfaced() {
        let json = #"{"ok":false,"error":"owner_required"}"#
        XCTAssertThrowsError(
            try PublicMcpOwnerClient.parsePendingRequests(
                data: Data(json.utf8), statusCode: 403)
        ) { error in
            XCTAssertTrue(
                ((error as? PublicMcpOwnerError)?.message ?? "")
                    .contains("owner_required"))
        }
    }

    func testPairingWindowExpiryParse() throws {
        let json = #"{"ok":true,"expires_at":1234567.0}"#
        let expiry = try PublicMcpOwnerClient.parsePairingWindowExpiry(
            data: Data(json.utf8), statusCode: 200)
        XCTAssertEqual(expiry, 1234567.0)
    }

    func testScopeLabels() {
        XCTAssertTrue(
            PublicMcpScope.label(for: PublicMcpScope.read).contains("只读"))
        XCTAssertEqual(
            PublicMcpScope.label(for: PublicMcpScope.messagesRead),
            "读取频道消息")
        // 未知范围原样显示，不猜。
        XCTAssertEqual(
            PublicMcpScope.label(for: "wherevercode.future"),
            "wherevercode.future")
    }
}
