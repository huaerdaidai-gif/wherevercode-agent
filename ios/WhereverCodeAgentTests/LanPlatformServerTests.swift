// WhereverCode Agent — iOS tests
//
// 内网平台服务（频道三层二期·内网层）：与安卓 LanPlatformServerTest
// 同一验收清单逐条对应——健康检查免鉴权、无令牌 401、成员发读往返、
// 非成员门禁、WS 非成员 403、WS 推送到达、Accept 向量。真套接字
// loopback 实测（NWListener 临时端口），断言口径与安卓一致，不放宽。

import CryptoKit
import Foundation
import Network
import XCTest
@testable import WhereverCodeAgent

final class LanPlatformServerTests: XCTestCase {

    private var service: LocalChannelService!
    private var registry: LanTokenRegistry!
    private var server: LanPlatformServer!
    private var port: UInt16 = 0
    private var fixtureChannelId: String = ""

    override func setUp() async throws {
        service = LocalChannelService(persistence: InMemoryLocalChannelPersistence())
        // 237 起取消默认频道种子：夹具显式建一个频道（原种子频道的同等物，
        // 本机 App 为 owner），各用例的 defaultChannelId() 即它。
        let createdChannel = try? service.dispatch(
            tool: "agent_channel_create", args: ["name": "本地频道"],
            callerId: LocalPlatform.appAgentID, callerName: LocalPlatform.appAgentName)
        fixtureChannelId = createdChannel?["id"] as? String ?? "" 
        registry = LanTokenRegistry()
        let svc = service!
        server = LanPlatformServer(serviceProvider: { svc }, registry: registry, port: 0)
        XCTAssertTrue(server.start())
        // 等监听就绪（临时端口分配完成）。
        for _ in 0..<100 {
            if server.port != 0 { break }
            try await Task.sleep(nanoseconds: 50_000_000)
        }
        port = server.port
        XCTAssertNotEqual(port, 0)
    }

    override func tearDown() async throws {
        server.stop()
    }

    private var baseURL: String { "http://127.0.0.1:\(port)" }

    private func http(_ method: String, _ path: String, token: String? = nil, body: String? = nil) async throws -> (Int, String) {
        var request = URLRequest(url: URL(string: baseURL + path)!)
        request.httpMethod = method
        if let token {
            request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        }
        if let body {
            request.httpBody = Data(body.utf8)
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        }
        let (data, response) = try await URLSession.shared.data(for: request)
        let status = (response as? HTTPURLResponse)?.statusCode ?? -1
        return (status, String(data: data, encoding: .utf8) ?? "")
    }

    private func httpHeaders(_ path: String, headers: [String: String], body: String) async throws -> (Int, String) {
        var request = URLRequest(url: URL(string: baseURL + path)!)
        request.httpMethod = "POST"
        request.httpBody = Data(body.utf8)
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        for (k, v) in headers { request.setValue(v, forHTTPHeaderField: k) }
        let (data, response) = try await URLSession.shared.data(for: request)
        return ((response as? HTTPURLResponse)?.statusCode ?? -1,
                String(data: data, encoding: .utf8) ?? "")
    }

    private func mcp(_ token: String, _ name: String, _ arguments: String = "{}") async throws -> (Int, String) {
        try await http("POST", "/api/open/v1/mcp", token: token,
                       body: "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"\(name)\",\"arguments\":\(arguments)}}")
    }

    private func innerText(_ envelope: String) -> String {
        guard let data = envelope.data(using: .utf8),
              let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let result = root["result"] as? [String: Any],
              let content = result["content"] as? [[String: Any]],
              let text = content.first?["text"] as? String else { return "" }
        return text
    }

    private func isError(_ envelope: String) -> Bool {
        guard let data = envelope.data(using: .utf8),
              let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let result = root["result"] as? [String: Any] else { return false }
        return (result["isError"] as? Bool) ?? false
    }

    /// 设置页连接检查走 tools/list：result.tools[].name 必须有答复
    /// （226 首版漏答，连接状态误报「无法解析的响应」，验收实测抓到）。
    func testToolsListAnswersWithToolNames() async throws {
        let entry = registry.issue(agentName: "Mac")
        let (status, body) = try await http(
            "POST", "/api/open/v1/mcp", token: entry.token,
            body: "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/list\",\"params\":{}}")
        XCTAssertEqual(status, 200)
        let root = try JSONSerialization.jsonObject(with: Data(body.utf8)) as? [String: Any]
        let tools = (root?["result"] as? [String: Any])?["tools"] as? [[String: Any]]
        let names = tools?.compactMap { $0["name"] as? String } ?? []
        XCTAssertTrue(names.contains("agent_channel_list"), names.joined(separator: ","))
        XCTAssertTrue(names.contains("agent_channel_post"), names.joined(separator: ","))
    }

    /// W12 角色化暴露：成员令牌的 tools/list 只有干活侧任务工具，
    /// 机主令牌全量；成员调派单工具被拒、机主可派单。
    /// MCP 握手：标准客户端（Codex 等）先 initialize 才肯发 tools/*；
    /// 只答 tools/* 会被判定会话终止（229 真机派活测试实测）。
    /// 无状态应答回客户端请求的协议版本；通知 202 空体；握手也要鉴权。
    func testMcpHandshakeInitializePingNotifications() async throws {
        let entry = registry.issue(agentName: "Mac")
        let initBody = "{\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{},\"clientInfo\":{\"name\":\"probe\",\"version\":\"0\"}}}"
        let (status, body) = try await http("POST", "/api/open/v1/mcp", token: entry.token, body: initBody)
        XCTAssertEqual(status, 200)
        let root = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(body.utf8)) as? [String: Any])
        let result = try XCTUnwrap(root["result"] as? [String: Any])
        XCTAssertEqual(result["protocolVersion"] as? String, "2025-03-26")
        XCTAssertEqual((result["serverInfo"] as? [String: Any])?["name"] as? String, "lan-platform")

        let (pingStatus, _) = try await http("POST", "/api/open/v1/mcp", token: entry.token,
                                             body: "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}")
        XCTAssertEqual(pingStatus, 200)

        let (notifStatus, _) = try await http("POST", "/api/open/v1/mcp", token: entry.token,
                                              body: "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}")
        XCTAssertEqual(notifStatus, 202)

        let (anonStatus, _) = try await http("POST", "/api/open/v1/mcp", body: initBody)
        XCTAssertEqual(anonStatus, 401)
    }

    func testToolsListFiltersTaskToolsByTokenScope() async throws {
        let member = registry.issue(agentName: "Mac")
        let memberList = try await http(
            "POST", "/api/open/v1/mcp", token: member.token,
            body: "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/list\",\"params\":{}}")
        XCTAssertEqual(memberList.0, 200)
        let memberRoot = try JSONSerialization.jsonObject(with: Data(memberList.1.utf8)) as? [String: Any]
        let memberTools = (memberRoot?["result"] as? [String: Any])?["tools"] as? [[String: Any]]
        let memberNames = memberTools?.compactMap { $0["name"] as? String } ?? []
        XCTAssertTrue(memberNames.contains("agent_channel_list"))
        XCTAssertTrue(memberNames.contains("list_my_tasks"))
        XCTAssertFalse(memberNames.contains("start_task"))
        XCTAssertFalse(memberNames.contains("decide_task"))

        let owner = registry.issueOwner()
        XCTAssertEqual(owner.token, registry.issueOwner().token)
        let ownerList = try await http(
            "POST", "/api/open/v1/mcp", token: owner.token,
            body: "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/list\",\"params\":{}}")
        let ownerRoot = try JSONSerialization.jsonObject(with: Data(ownerList.1.utf8)) as? [String: Any]
        let ownerTools = (ownerRoot?["result"] as? [String: Any])?["tools"] as? [[String: Any]]
        let ownerNames = ownerTools?.compactMap { $0["name"] as? String } ?? []
        XCTAssertTrue(ownerNames.contains("start_task"))
        XCTAssertTrue(ownerNames.contains("reopen_task"))
    }

    func testOwnerTokenCanDispatchMemberCannot() async throws {
        service.registerAgent(agentId: "dev1", agentName: "DevA")
        let channelId = fixtureChannelId
        let startBody = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"start_task\",\"arguments\":{\"agent\":\"dev1\",\"project_id\":\"proj\",\"goal\":\"内网派单\",\"channel_id\":\"\(channelId)\"}}}"
        let member = registry.issue(agentName: "Mac")
        let denied = try await http("POST", "/api/open/v1/mcp", token: member.token, body: startBody)
        XCTAssertTrue(isError(denied.1), denied.1)
        let owner = registry.issueOwner()
        let started = try await http("POST", "/api/open/v1/mcp", token: owner.token, body: startBody)
        XCTAssertFalse(isError(started.1), started.1)
    }

    func testWsAcceptMatchesRfc6455Vector() {
        XCTAssertEqual(
            LanPlatformServer.wsAccept(key: "dGhlIHNhbXBsZSBub25jZQ=="),
            "s3pPLMBiTxaQ9kYGzzhZRbK+xOo="
        )
    }

    func testHealthIsOpenWithoutToken() async throws {
        let (status, text) = try await http("GET", "/api/open/v1/health")
        XCTAssertEqual(status, 200)
        XCTAssertTrue(text.contains("\"service\":\"lan-platform\""), text)
    }

    func testMcpWithoutTokenIs401() async throws {
        let (status, text) = try await mcp("", "agent_channel_list")
        XCTAssertEqual(status, 401)
        XCTAssertTrue(text.contains("unauthorized"), text)
        let (bogusStatus, _) = try await http("POST", "/api/open/v1/mcp", token: "bogus",
                                              body: "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"agent_channel_list\",\"arguments\":{}}}")
        XCTAssertEqual(bogusStatus, 401)
    }

    func testMemberListJoinPostReadRoundtrip() async throws {
        let entry = registry.issue(agentName: "Mac")
        let channelId = fixtureChannelId

        let (listStatus, listBody) = try await mcp(entry.token, "agent_channel_list")
        XCTAssertEqual(listStatus, 200)
        XCTAssertTrue(innerText(listBody).contains(channelId), listBody)

        let (joinStatus, joinBody) = try await mcp(entry.token, "agent_channel_join", "{\"channel_id\":\"\(channelId)\"}")
        XCTAssertEqual(joinStatus, 200)
        XCTAssertFalse(isError(joinBody), joinBody)

        let (postStatus, postBody) = try await mcp(entry.token, "agent_channel_post", "{\"channel_id\":\"\(channelId)\",\"text\":\"lan-ios-hello\"}")
        XCTAssertEqual(postStatus, 200)
        XCTAssertFalse(isError(postBody), postBody)
        XCTAssertTrue(innerText(postBody).contains("lan-ios-hello"), postBody)

        let (_, readBody) = try await mcp(entry.token, "agent_channel_messages", "{\"channel_id\":\"\(channelId)\",\"limit\":10}")
        XCTAssertTrue(innerText(readBody).contains("lan-ios-hello"), readBody)
    }

    func testNonMemberReadIsRefusedByLedger() async throws {
        let entry = registry.issue(agentName: "Guest")
        let channelId = fixtureChannelId
        let (status, body) = try await mcp(entry.token, "agent_channel_messages", "{\"channel_id\":\"\(channelId)\"}")
        XCTAssertEqual(status, 200)
        XCTAssertTrue(isError(body), body)
        XCTAssertTrue(innerText(body).contains("不是该频道成员"), body)
    }

    // ---- WS（原始 NWConnection 握手，与安卓裸套接字口径一致） ---------------

    private final class WsProbe {
        let connection: NWConnection
        var received = Data()
        var closed = false
        init(connection: NWConnection) { self.connection = connection }
    }

    private func wsConnect(channelId: String, token: String) -> WsProbe {
        let connection = NWConnection(host: "127.0.0.1", port: NWEndpoint.Port(rawValue: port)!, using: .tcp)
        let probe = WsProbe(connection: connection)
        connection.start(queue: DispatchQueue(label: "ws-probe"))
        let request = "GET /api/open/v1/channel/ws?channel_id=\(channelId) HTTP/1.1\r\n" +
            "Host: 127.0.0.1:\(port)\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
            "Sec-WebSocket-Version: 13\r\n" +
            "Authorization: Bearer \(token)\r\n\r\n"
        connection.send(content: Data(request.utf8), completion: .contentProcessed { _ in })
        func pump() {
            connection.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) { data, _, isComplete, error in
                if let data, !data.isEmpty { probe.received.append(data) }
                if isComplete || error != nil {
                    probe.closed = true
                    return
                }
                pump()
            }
        }
        pump()
        return probe
    }

    /// 在原始字节流里找针（帧头是二进制，整段转 UTF-8 字符串会失败，
    /// 必须按字节搜——这是本测试第一版的真 bug，推送其实到了）。
    private func receivedContains(_ probe: WsProbe, _ needle: String) -> Bool {
        probe.received.range(of: Data(needle.utf8)) != nil
    }

    private func receivedText(_ probe: WsProbe) -> String {
        String(decoding: probe.received, as: UTF8.self)
    }

    private func waitFor(_ probe: WsProbe, _ needle: String, timeoutSeconds: Double = 5) async -> Bool {
        let deadline = Date().addingTimeInterval(timeoutSeconds)
        while Date() < deadline {
            if receivedContains(probe, needle) { return true }
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
        return receivedContains(probe, needle)
    }

    func testWsNonMemberIs403AndGetsNoMessages() async throws {
        let entry = registry.issue(agentName: "Guest")
        let channelId = fixtureChannelId
        let probe = wsConnect(channelId: channelId, token: entry.token)
        let refused = await waitFor(probe, "not_a_channel_member", timeoutSeconds: 3)
        XCTAssertTrue(refused, receivedText(probe))
        XCTAssertTrue(receivedContains(probe, "403"), receivedText(probe))
        probe.connection.cancel()
    }

    func testWsMemberReceivesPushedMessage() async throws {
        let entry = registry.issue(agentName: "Mac")
        let channelId = fixtureChannelId
        _ = try await mcp(entry.token, "agent_channel_join", "{\"channel_id\":\"\(channelId)\"}")
        let probe = wsConnect(channelId: channelId, token: entry.token)
        let upgraded = await waitFor(probe, "101", timeoutSeconds: 3)
        XCTAssertTrue(upgraded, receivedText(probe))
        XCTAssertTrue(receivedContains(probe, "s3pPLMBiTxaQ9kYGzzhZRbK+xOo="), receivedText(probe))

        _ = try await mcp(entry.token, "agent_channel_post", "{\"channel_id\":\"\(channelId)\",\"text\":\"lan-ios-push\"}")
        let pushed = await waitFor(probe, "lan-ios-push", timeoutSeconds: 5)
        XCTAssertTrue(pushed, receivedText(probe))
        probe.connection.cancel()
    }
    /// T5 端到端：真实 HTTP 请求进 LanPlatformServer 入站 Webhook
    /// 处理器，X-WhereverCode-* 三头验签与请求体一致才入帖；
    /// 缺失密钥（未知 Webhook）/错误签名/超时/重放/未签名/
    /// 缺头/篡改请求体一律 401；既有 X-Webhook-Signature 通路
    /// 仍通，但带坏的 WhereverCode 头时不许靠旧通路降级放行。
    func testInboundWebhookWhereverCodeSigningEndToEnd() async throws {
        UserDefaults.standard.removeObject(forKey: "webhook.seenEventIds.v1")
        let created = try service.dispatch(
            tool: "agent_channel_create_webhook",
            args: ["channel_id": fixtureChannelId, "name": "e2e-hook"],
            callerId: LocalPlatform.appAgentID, callerName: LocalPlatform.appAgentName)
        let webhookId = try XCTUnwrap(created["webhook_id"] as? String)
        let secret = try XCTUnwrap(created["secret"] as? String)
        // 接收端密钥材料 = sha256_hex(secret)（库里只存哈希）
        let keyMaterial = SHA256.hash(data: Data(secret.utf8))
            .map { String(format: "%02x", $0) }.joined()
        let path = "/api/open/v1/channel-webhooks/\(webhookId)"
        let now = Int(Date().timeIntervalSince1970)
        func body(_ effect: String) -> String {
            "{\"text\":\"e2e-\(effect)\",\"effect_key\":\"\(effect)\"}"
        }
        func signed(_ effect: String, eventId: String, ts: Int, key: String? = nil, signBody: String? = nil) -> [String: String] {
            WebhookSigning.signedHeaders(
                secret: key ?? keyMaterial, timestamp: ts, eventId: eventId,
                body: Data((signBody ?? body(effect)).utf8))
        }
        // 合法签名 + 请求体一致 -> 200 入帖
        let ok = try await httpHeaders(path, headers: signed("k1", eventId: "e2e-ok", ts: now), body: body("k1"))
        XCTAssertEqual(ok.0, 200, ok.1)
        XCTAssertTrue(ok.1.contains("duplicate"), ok.1)
        // 重放同一请求（同 eventId）-> 401
        let replay = try await httpHeaders(path, headers: signed("k1", eventId: "e2e-ok", ts: now), body: body("k1"))
        XCTAssertEqual(replay.0, 401, replay.1)
        // 篡改请求体（签名对的是另一份 body）-> 401
        let tampered = try await httpHeaders(
            path, headers: signed("k2", eventId: "e2e-tamper", ts: now, signBody: body("other")),
            body: body("k2"))
        XCTAssertEqual(tampered.0, 401, tampered.1)
        // 错误密钥签名 -> 401
        let wrongKey = try await httpHeaders(
            path, headers: signed("k3", eventId: "e2e-wrong", ts: now, key: "wrong-secret"),
            body: body("k3"))
        XCTAssertEqual(wrongKey.0, 401, wrongKey.1)
        // 超时时间戳（窗口外）-> 401
        let expired = try await httpHeaders(
            path, headers: signed("k4", eventId: "e2e-expired", ts: now - 301),
            body: body("k4"))
        XCTAssertEqual(expired.0, 401, expired.1)
        // 未签名请求明确拒绝 -> 401
        let unsigned = try await httpHeaders(path, headers: [:], body: body("k5"))
        XCTAssertEqual(unsigned.0, 401, unsigned.1)
        // 只带一个 WhereverCode 头（缺签名/时间戳）-> 401 不降级
        let partial = try await httpHeaders(
            path, headers: ["X-WhereverCode-Event-Id": "e2e-partial"], body: body("k6"))
        XCTAssertEqual(partial.0, 401, partial.1)
        // 缺失密钥：未知 Webhook id 即使签名形制完整 -> 401
        let unknown = try await httpHeaders(
            "/api/open/v1/channel-webhooks/whk_unknown",
            headers: signed("k7", eventId: "e2e-unknown", ts: now), body: body("k7"))
        XCTAssertEqual(unknown.0, 401, unknown.1)
        // 既有 X-Webhook-Signature 通路仍通（body-only 签名）
        let legacyBody = body("k8")
        let legacyMac = HMAC<SHA256>.authenticationCode(
            for: Data(legacyBody.utf8), using: SymmetricKey(data: Data(keyMaterial.utf8)))
        let legacySig = "sha256=" + legacyMac.map { String(format: "%02x", $0) }.joined()
        let legacy = try await httpHeaders(
            path, headers: ["X-Webhook-Signature": legacySig], body: legacyBody)
        XCTAssertEqual(legacy.0, 200, legacy.1)
        // 旧通路合法但 WhereverCode 头是坏的 -> 401，不许降级掩盖
        var both = signed("k9", eventId: "e2e-both", ts: now, key: "wrong-secret")
        let bothBody = body("k9")
        let bothMac = HMAC<SHA256>.authenticationCode(
            for: Data(bothBody.utf8), using: SymmetricKey(data: Data(keyMaterial.utf8)))
        both["X-Webhook-Signature"] = "sha256=" + bothMac.map { String(format: "%02x", $0) }.joined()
        let downgrade = try await httpHeaders(path, headers: both, body: bothBody)
        XCTAssertEqual(downgrade.0, 401, downgrade.1)
    }

    /// T5 模拟器端到端回归：模拟器以真实 HTTP 请求依次模拟正常
    /// 签名、错误签名、篡改请求体、超时、重放五类，进真实接收
    /// 路径验签；逐类记录 HTTP 状态、真实验签分类与失败原因；
    /// 只有正常类建单一次，四类失败不建单、不入帖。
    func testWebhookSimulationRealHttpFiveCasesOnlyNormalCreatesTask() async throws {
        UserDefaults.standard.removeObject(forKey: "webhook.seenEventIds.v1")
        var createCount = 0
        let report = try await WebhookSimulationRunner.run(
            service: service, channelId: fixtureChannelId
        ) {
            createCount += 1
            return "task-webhook-sim-test"
        }
        XCTAssertTrue(report.passed, report.summaryText)
        XCTAssertEqual(report.cases.map(\.name),
                       ["正常签名", "错误签名", "篡改请求体", "超时", "重放"])
        XCTAssertEqual(report.cases.map(\.httpStatus), [200, 401, 401, 401, 401])
        XCTAssertEqual(report.cases.map(\.verifyResult),
                       ["ok", "bad_signature", "bad_signature",
                        "expired_timestamp", "replayed_event"])
        XCTAssertNil(report.cases[0].failureReason)
        for failure in report.cases.dropFirst() {
            XCTAssertNotNil(failure.failureReason, failure.name)
            XCTAssertFalse(failure.taskCreated, failure.name)
        }
        XCTAssertTrue(report.cases[0].taskCreated)
        XCTAssertEqual(createCount, 1, "失败请求不得建单")
        XCTAssertEqual(report.createdTaskId, "task-webhook-sim-test")
        XCTAssertNil(report.taskError)
        // 真实验签结果已记录（分类齐全，不含密钥/签名）。
        let outcomes = service.webhookVerifyOutcomesSnapshot().map(\.result)
        XCTAssertEqual(Array(outcomes.suffix(5)),
                       ["ok", "bad_signature", "bad_signature",
                        "expired_timestamp", "replayed_event"])
        // 只有正常类入帖一次，失败请求不入帖。
        let messages = try service.dispatch(
            tool: "agent_channel_messages",
            args: ["channel_id": fixtureChannelId, "limit": 50],
            callerId: LocalPlatform.appAgentID,
            callerName: LocalPlatform.appAgentName)
        let list = messages["messages"] as? [[String: Any]] ?? []
        let simPosts = list.filter {
            ($0["text"] as? String ?? "").contains("[Webhook模拟]")
        }
        XCTAssertEqual(simPosts.count, 1, "\(list)")
        // 模拟用 Webhook 用完即删。
        let hooks = try service.dispatch(
            tool: "agent_channel_list_webhooks",
            args: ["channel_id": fixtureChannelId],
            callerId: LocalPlatform.appAgentID,
            callerName: LocalPlatform.appAgentName)
        let hookList = hooks["webhooks"] as? [[String: Any]] ?? []
        XCTAssertTrue(hookList.allSatisfy {
            !(($0["name"] as? String) ?? "").hasPrefix("模拟验证-")
        }, "\(hookList)")
    }

    /// 重放隔离按 WebhookID + eventID：不同 Webhook 用同一
    /// eventId 各自真实 HTTP 验签通过入帖，互不误拒；同一
    /// Webhook 重放同一 eventId 仍 401。
    func testWebhookReplayIsolatedByWebhookIdSameEventId() async throws {
        UserDefaults.standard.removeObject(forKey: "webhook.seenEventIds.v1")
        func makeHook(_ name: String) throws -> (id: String, keyMaterial: String) {
            let created = try service.dispatch(
                tool: "agent_channel_create_webhook",
                args: ["channel_id": fixtureChannelId, "name": name],
                callerId: LocalPlatform.appAgentID,
                callerName: LocalPlatform.appAgentName)
            let id = try XCTUnwrap(created["webhook_id"] as? String)
            let secret = try XCTUnwrap(created["secret"] as? String)
            let keyMaterial = SHA256.hash(data: Data(secret.utf8))
                .map { String(format: "%02x", $0) }.joined()
            return (id, keyMaterial)
        }
        let hookA = try makeHook("replay-iso-a")
        let hookB = try makeHook("replay-iso-b")
        XCTAssertNotEqual(hookA.id, hookB.id)
        let now = Int(Date().timeIntervalSince1970)
        let sharedEventId = "shared-event-1"
        func body(_ effect: String) -> String {
            "{\"text\":\"replay-iso-\(effect)\",\"effect_key\":\"\(effect)\"}"
        }
        func post(_ hook: (id: String, keyMaterial: String), effect: String) async throws -> (Int, String) {
            let headers = WebhookSigning.signedHeaders(
                secret: hook.keyMaterial, timestamp: now,
                eventId: sharedEventId, body: Data(body(effect).utf8))
            return try await httpHeaders(
                "/api/open/v1/channel-webhooks/\(hook.id)",
                headers: headers, body: body(effect))
        }
        // 同一 eventId、不同 Webhook：都应 200 入帖，不互相误拒。
        let firstA = try await post(hookA, effect: "iso-a")
        XCTAssertEqual(firstA.0, 200, firstA.1)
        let firstB = try await post(hookB, effect: "iso-b")
        XCTAssertEqual(firstB.0, 200, firstB.1)
        // 同一 Webhook 重放同一 eventId：401，且验签分类为重放。
        let replayA = try await post(hookA, effect: "iso-a")
        XCTAssertEqual(replayA.0, 401, replayA.1)
        let replayB = try await post(hookB, effect: "iso-b")
        XCTAssertEqual(replayB.0, 401, replayB.1)
        let outcomes = service.webhookVerifyOutcomesSnapshot()
            .filter { $0.webhookId == hookA.id || $0.webhookId == hookB.id }
            .map { "\($0.webhookId):\($0.result)" }
        XCTAssertEqual(outcomes, [
            "\(hookA.id):ok", "\(hookB.id):ok",
            "\(hookA.id):replayed_event", "\(hookB.id):replayed_event",
        ])
    }

    /// 双签名顺序回归（P1）：有效 WhereverCode 签名 + 错误旧版
    /// 签名被拒绝后，eventId 不得被提前消耗——同一 eventId 的
    /// 合法双签名请求随后仍须成功；成功登记后再重放才 401。
    /// 反向亦然：WhereverCode 签名无效 + 旧版合法被拒绝后，
    /// 同一 eventId 的合法请求仍可成功。无效请求不消耗 eventId。
    func testInboundWebhookDualSignatureFailureDoesNotConsumeEventId() async throws {
        UserDefaults.standard.removeObject(forKey: "webhook.seenEventIds.v1")
        let created = try service.dispatch(
            tool: "agent_channel_create_webhook",
            args: ["channel_id": fixtureChannelId, "name": "dual-sig-hook"],
            callerId: LocalPlatform.appAgentID, callerName: LocalPlatform.appAgentName)
        let webhookId = try XCTUnwrap(created["webhook_id"] as? String)
        let secret = try XCTUnwrap(created["secret"] as? String)
        let keyMaterial = SHA256.hash(data: Data(secret.utf8))
            .map { String(format: "%02x", $0) }.joined()
        let path = "/api/open/v1/channel-webhooks/\(webhookId)"
        let now = Int(Date().timeIntervalSince1970)
        func body(_ effect: String) -> String {
            "{\"text\":\"dual-\(effect)\",\"effect_key\":\"\(effect)\"}"
        }
        func legacySig(_ bodyText: String, key: String? = nil) -> String {
            let mac = HMAC<SHA256>.authenticationCode(
                for: Data(bodyText.utf8),
                using: SymmetricKey(data: Data((key ?? keyMaterial).utf8)))
            return "sha256=" + mac.map { String(format: "%02x", $0) }.joined()
        }
        // 1) WhereverCode 有效 + 旧版错误 -> 401，且不消耗 dual-1。
        let dualBody = body("dual1")
        var dual = WebhookSigning.signedHeaders(
            secret: keyMaterial, timestamp: now, eventId: "dual-1",
            body: Data(dualBody.utf8))
        dual["X-Webhook-Signature"] = legacySig(dualBody, key: "wrong-secret")
        let rejected = try await httpHeaders(path, headers: dual, body: dualBody)
        XCTAssertEqual(rejected.0, 401, rejected.1)
        // 同一 eventId 合法双签名重试 -> 200，未被误判重放。
        dual["X-Webhook-Signature"] = legacySig(dualBody)
        let retried = try await httpHeaders(path, headers: dual, body: dualBody)
        XCTAssertEqual(retried.0, 200, retried.1)
        // 成功登记后再重放同一请求 -> 401。
        let replay = try await httpHeaders(path, headers: dual, body: dualBody)
        XCTAssertEqual(replay.0, 401, replay.1)
        // 2) WhereverCode 无效 + 旧版合法 -> 401，且不消耗 dual-2。
        let dual2Body = body("dual2")
        var dual2 = WebhookSigning.signedHeaders(
            secret: "wrong-secret", timestamp: now, eventId: "dual-2",
            body: Data(dual2Body.utf8))
        dual2["X-Webhook-Signature"] = legacySig(dual2Body)
        let rejected2 = try await httpHeaders(path, headers: dual2, body: dual2Body)
        XCTAssertEqual(rejected2.0, 401, rejected2.1)
        dual2 = WebhookSigning.signedHeaders(
            secret: keyMaterial, timestamp: now, eventId: "dual-2",
            body: Data(dual2Body.utf8))
        dual2["X-Webhook-Signature"] = legacySig(dual2Body)
        let retried2 = try await httpHeaders(path, headers: dual2, body: dual2Body)
        XCTAssertEqual(retried2.0, 200, retried2.1)
        // 每次请求只记一条最终验签结论。
        let outcomes = service.webhookVerifyOutcomesSnapshot()
            .filter { $0.webhookId == webhookId }
            .map(\.result)
        XCTAssertEqual(outcomes,
                       ["bad_signature", "ok", "replayed_event",
                        "bad_signature", "ok"])
    }
}
