// WhereverCode Agent — iOS tests
//
// 网关形态一纯逻辑：订阅解析（base64/anytls/vless reality/
// Clash YAML + 逐条报错负例）、地区识别、规则引擎优先级与
// 负例、Clash 规则文本往返、节点选择/故障切换/手动优先、
// 路由判定与内核缺失 fail-closed、状态 Codable 往返。
// 不起真代理、不发真请求、不碰真 Keychain；真机 NOT_RUN。

import Foundation
import XCTest
@testable import WhereverCodeAgent

final class GatewayB2Tests: XCTestCase {

    private let uuid = "11111111-2222-3333-4444-555555555555"

    private func anyTLSLink(
        name: String = "JP-01", host: String = "jp.example.com"
    ) -> String {
        "anytls://secret-pass@\(host):8443?sni=\(host)#\(name)"
    }

    private func vlessLink(
        name: String = "HK-01", host: String = "hk.example.com"
    ) -> String {
        "vless://\(uuid)@\(host):443?security=reality&pbk=PUBKEY"
            + "&sid=abcd&sni=www.microsoft.com&flow=xtls-rprx-vision#\(name)"
    }

    // MARK: 订阅解析

    func testParseAnyTLSAndVlessLinks() {
        let result = GatewayB2SubscriptionParser.parse(
            anyTLSLink() + "\n" + vlessLink())
        XCTAssertEqual(result.errors, [])
        XCTAssertEqual(result.nodes.count, 2)
        XCTAssertEqual(result.nodes[0].name, "JP-01")
        XCTAssertEqual(result.nodes[0].config.type, .anyTLS)
        XCTAssertEqual(result.nodes[0].config.password, "secret-pass")
        XCTAssertEqual(result.nodes[0].config.port, 8443)
        XCTAssertTrue(result.nodes[0].config.tlsVerify)
        XCTAssertEqual(result.nodes[0].region, "日本")
        XCTAssertEqual(result.nodes[1].config.type, .vlessReality)
        XCTAssertEqual(result.nodes[1].config.uuid, uuid)
        XCTAssertEqual(result.nodes[1].config.realityPublicKey, "PUBKEY")
        XCTAssertEqual(result.nodes[1].config.shortId, "abcd")
        XCTAssertEqual(result.nodes[1].config.sni, "www.microsoft.com")
        XCTAssertEqual(result.nodes[1].region, "香港")
    }

    func testDuplicateQueryRejectedAndNegativeLatencyInvalid() {
        let dup = GatewayB2SubscriptionParser.parse(
            "anytls://secret-pass@jp.example.com:443"
                + "?insecure=0&insecure=1#JP")
        XCTAssertEqual(dup.nodes.count, 0)
        XCTAssertTrue(dup.errors.first?.contains("重复") == true)
        let bad = GatewayB2NodeLatency(
            nodeName: "bad", latencyMs: -1, error: nil)
        let good = GatewayB2NodeLatency(
            nodeName: "good", latencyMs: 50, error: nil)
        XCTAssertFalse(bad.ok)
        XCTAssertEqual(
            GatewayB2NodeSelection.pickFastest([bad, good]), "good")
        XCTAssertEqual(
            GatewayB2NodeSpeedTest.sortResults([bad, good]).first?.nodeName,
            "good")
    }

    func testParseBase64SubscriptionMissingPadding() {
        let plain = anyTLSLink() + "\n" + vlessLink()
        var encoded = Data(plain.utf8).base64EncodedString()
        while encoded.hasSuffix("=") { encoded.removeLast() }
        let result = GatewayB2SubscriptionParser.parse(encoded)
        XCTAssertEqual(result.nodes.count, 2)
        XCTAssertEqual(result.errors, [])
    }

    func testParseLinkErrorsArePerItemAndSanitized() {
        let text = [
            anyTLSLink(),
            "ss://whatever@example.com:8388#bad",
            "vless://\(uuid)@x.example.com:443?security=tls#not-reality",
            "anytls://@y.example.com:443#no-password",
            "vless://not-a-uuid@z.example.com:443?security=reality&pbk=K&sid=ab#bad-uuid",
            "anytls://secret-pass@w.example.com:notaport#bad-port",
        ].joined(separator: "\n")
        let result = GatewayB2SubscriptionParser.parse(text)
        XCTAssertEqual(result.nodes.count, 1)
        XCTAssertEqual(result.errors.count, 5)
        // 错误不回显密码/uuid 原文。
        for error in result.errors {
            XCTAssertFalse(error.contains("secret-pass"), error)
            XCTAssertFalse(error.contains(uuid), error)
        }
    }

    func testParseDeduplicatesByNameAndEndpoint() {
        let text = [
            anyTLSLink(name: "JP-01"),
            anyTLSLink(name: "jp-01", host: "other.example.com"),
            anyTLSLink(name: "JP-02"),
        ].joined(separator: "\n")
        let result = GatewayB2SubscriptionParser.parse(text)
        XCTAssertEqual(result.nodes.count, 1)
        XCTAssertEqual(result.nodes.first?.name, "JP-01")
    }

    func testParseClashYamlBlockAndFlow() {
        let yaml = """
        proxies:
          - name: "SG AnyTLS"
            type: anytls
            server: sg.example.com
            port: 8443
            password: clash-pass
            sni: sg.example.com
            skip-cert-verify: true
          - name: US Reality
            type: vless
            server: us.example.com
            port: 443
            uuid: \(uuid)
            flow: xtls-rprx-vision
            servername: www.microsoft.com
            reality-opts:
              public-key: CLASHPUB
              short-id: "0123"
          - name: Bad SS
            type: ss
            server: ss.example.com
            port: 8388
        proxy-groups:
          - name: PROXY
        """
        let result = GatewayB2SubscriptionParser.parse(yaml)
        XCTAssertEqual(result.nodes.count, 2)
        XCTAssertEqual(result.errors.count, 1)
        XCTAssertEqual(result.nodes[0].region, "新加坡")
        XCTAssertFalse(result.nodes[0].config.tlsVerify)
        XCTAssertEqual(result.nodes[1].region, "美国")
        XCTAssertEqual(result.nodes[1].config.realityPublicKey, "CLASHPUB")
        XCTAssertEqual(result.nodes[1].config.shortId, "0123")
        XCTAssertEqual(result.nodes[1].config.sni, "www.microsoft.com")

        let flow = "proxies: [{name: JP Flow, type: anytls, "
            + "server: jp2.example.com, port: 443, password: pw}]"
        let flowResult = GatewayB2SubscriptionParser.parse(flow)
        XCTAssertEqual(flowResult.nodes.count, 1)
        XCTAssertEqual(flowResult.nodes.first?.region, "日本")
    }

    func testParseEmptyAndGarbage() {
        XCTAssertEqual(
            GatewayB2SubscriptionParser.parse("  ").nodes.count, 0)
        let garbage = GatewayB2SubscriptionParser.parse("!!!not-base64!!!")
        XCTAssertEqual(garbage.nodes.count, 0)
        XCTAssertEqual(garbage.errors.count, 1)
    }

    func testRegionRecognitionNegatives() {
        XCTAssertEqual(GatewayB2Region.region(of: "🇯🇵 东京 01"), "日本")
        XCTAssertEqual(GatewayB2Region.region(of: "sg-01"), "新加坡")
        XCTAssertEqual(GatewayB2Region.region(of: "[HK] premium"), "香港")
        // BUSINESS 里的 US 不是美国代码。
        XCTAssertEqual(GatewayB2Region.region(of: "BUSINESS-01"), "其他")
        XCTAssertEqual(GatewayB2Region.region(of: ""), "其他")
        XCTAssertEqual(GatewayB2Region.region(of: "node-42"), "其他")
    }

    // MARK: 规则引擎

    func testRuleMatchingAndNegatives() {
        let suffix = GatewayB2Rule(
            kind: .domainSuffix, value: "byteimg.com", action: .direct)
        XCTAssertTrue(suffix.matches(host: "byteimg.com"))
        XCTAssertTrue(suffix.matches(host: "p1.ByteImg.com."))
        XCTAssertFalse(suffix.matches(host: "evilbyteimg.com"))
        XCTAssertFalse(suffix.matches(host: "byteimg.com.evil.com"))
        XCTAssertFalse(suffix.matches(host: ""))

        let exact = GatewayB2Rule(
            kind: .domain, value: "www.example.com", action: .node)
        XCTAssertTrue(exact.matches(host: "www.example.com"))
        XCTAssertFalse(exact.matches(host: "example.com"))
        XCTAssertFalse(exact.matches(host: "a.www.example.com"))

        let keyword = GatewayB2Rule(
            kind: .domainKeyword, value: "ads", action: .reject)
        XCTAssertTrue(keyword.matches(host: "ads.example.com"))
        XCTAssertFalse(keyword.matches(host: "example.com"))

        let cidr = GatewayB2Rule(
            kind: .ipCIDR, value: "203.0.113.0/24", action: .direct)
        XCTAssertTrue(cidr.matches(host: "203.0.113.9"))
        XCTAssertFalse(cidr.matches(host: "203.0.114.9"))
        XCTAssertFalse(cidr.matches(host: "example.com"))
        let badCIDR = GatewayB2Rule(
            kind: .ipCIDR, value: "203.0.113.0/33", action: .direct)
        XCTAssertFalse(badCIDR.matches(host: "203.0.113.9"))

        let cidr6 = GatewayB2Rule(
            kind: .ipCIDR, value: "2001:db8::/32", action: .node)
        XCTAssertTrue(cidr6.matches(host: "2001:db8:1::1"))
        XCTAssertFalse(cidr6.matches(host: "2001:db9::1"))
        XCTAssertFalse(cidr6.matches(host: "203.0.113.9"))
    }

    func testRuleEnginePriority() {
        // 用户 > 广告：用户 DIRECT 救回广告域名。
        let userDirect = [GatewayB2Rule(
            kind: .domainSuffix, value: "doubleclick.net",
            action: .direct)]
        XCTAssertEqual(
            GatewayB2RuleEngine.decide(
                host: "ads.doubleclick.net", userRules: userDirect,
                adBlockEnabled: true)?.action,
            .direct)
        // 广告 > 国内直连：pos.baidu.com 广告开时拒绝，关时直连。
        XCTAssertEqual(
            GatewayB2RuleEngine.decide(
                host: "pos.baidu.com", userRules: [],
                adBlockEnabled: true)?.action,
            .reject)
        XCTAssertEqual(
            GatewayB2RuleEngine.decide(
                host: "pos.baidu.com", userRules: [],
                adBlockEnabled: false)?.action,
            .direct)
        // 豆包字节系直连，仿冒域名不命中。
        XCTAssertEqual(
            GatewayB2RuleEngine.decide(
                host: "www.doubao.com", userRules: [],
                adBlockEnabled: false)?.action,
            .direct)
        XCTAssertNil(GatewayB2RuleEngine.decide(
            host: "notdoubao.com", userRules: [], adBlockEnabled: false))
        XCTAssertNil(GatewayB2RuleEngine.decide(
            host: "doubao.com.evil.com", userRules: [],
            adBlockEnabled: false))
        // 国内精选直连；国外服务不命中（默认走节点）。
        XCTAssertEqual(
            GatewayB2RuleEngine.decide(
                host: "www.taobao.com", userRules: [],
                adBlockEnabled: false)?.action,
            .direct)
        XCTAssertNil(GatewayB2RuleEngine.decide(
            host: "chatgpt.com", userRules: [], adBlockEnabled: true))
        XCTAssertNil(GatewayB2RuleEngine.decide(
            host: "www.google.com", userRules: [], adBlockEnabled: false))
        // 用户 PROXY 可把国内域名改走节点。
        let userProxy = [GatewayB2Rule(
            kind: .domainSuffix, value: "taobao.com", action: .node)]
        XCTAssertEqual(
            GatewayB2RuleEngine.decide(
                host: "www.taobao.com", userRules: userProxy,
                adBlockEnabled: false)?.action,
            .node)
    }

    func testRuleTextImportAndRoundTrip() {
        let text = """
        # comment
        DOMAIN,www.example.com,DIRECT
        DOMAIN-SUFFIX,example.org,PROXY
        DOMAIN-KEYWORD,ads,REJECT
        IP-CIDR,203.0.113.0/24,DIRECT,no-resolve
        GEOIP,CN,DIRECT
        DOMAIN,bad.example.com,MAYBE
        DOMAIN-SUFFIX,https://bad.example.com,DIRECT
        IP-CIDR,999.0.0.0/24,DIRECT
        broken-line
        """
        let result = GatewayB2RuleTextParser.parse(text)
        XCTAssertEqual(result.rules.count, 4)
        XCTAssertEqual(result.errors.count, 5)
        for rule in result.rules {
            let reparsed = GatewayB2RuleTextParser.parse(rule.clashLine)
            XCTAssertEqual(reparsed.errors, [])
            XCTAssertEqual(reparsed.rules.first, rule)
        }
    }

    // MARK: 节点选择

    func testNodeSelectionFastestFailoverManual() {
        let latencies = [
            GatewayB2NodeLatency(nodeName: "slow", latencyMs: 300, error: nil),
            GatewayB2NodeLatency(nodeName: "fast", latencyMs: 80, error: nil),
            GatewayB2NodeLatency(nodeName: "dead", latencyMs: nil, error: "x"),
            GatewayB2NodeLatency(nodeName: "mid", latencyMs: 150, error: nil),
        ]
        XCTAssertEqual(
            GatewayB2NodeSelection.pickFastest(latencies), "fast")
        XCTAssertEqual(
            GatewayB2NodeSelection.nextAfterFailure(
                currentName: "fast", latencies: latencies,
                failedNames: []),
            "mid")
        XCTAssertEqual(
            GatewayB2NodeSelection.nextAfterFailure(
                currentName: "fast", latencies: latencies,
                failedNames: ["mid"]),
            "slow")
        XCTAssertNil(GatewayB2NodeSelection.nextAfterFailure(
            currentName: "fast", latencies: latencies,
            failedNames: ["mid", "slow"]))
        XCTAssertNil(GatewayB2NodeSelection.pickFastest([
            GatewayB2NodeLatency(nodeName: "dead", latencyMs: nil, error: "x"),
        ]))
        // 手动优先；手动不存在回退自动；都无返回 nil。
        let names: Set<String> = ["fast", "slow"]
        XCTAssertEqual(
            GatewayB2NodeSelection.resolve(
                manualName: "slow", autoName: "fast",
                availableNames: names),
            "slow")
        XCTAssertEqual(
            GatewayB2NodeSelection.resolve(
                manualName: "ghost", autoName: "fast",
                availableNames: names),
            "fast")
        XCTAssertNil(GatewayB2NodeSelection.resolve(
            manualName: nil, autoName: nil, availableNames: names))
        // 排序：成功升序、失败在后。
        XCTAssertEqual(
            GatewayB2NodeSpeedTest.sortResults(latencies).map { $0.nodeName },
            ["fast", "mid", "slow", "dead"])
    }

    func testSpeedTestInjectedConnect() {
        let config = GatewayB2NodeConfig(
            server: "jp.example.com", port: 8443, sni: "jp.example.com",
            type: .anyTLS, password: "pw")
        let ok = GatewayB2NodeSpeedTest.measure(
            nodeName: "JP-01", config: config
        ) { host, port, _ in
            XCTAssertEqual(host, "jp.example.com")
            XCTAssertEqual(port, 8443)
            return 42
        }
        XCTAssertEqual(ok.latencyMs, 42)
        struct Boom: Error {}
        let failed = GatewayB2NodeSpeedTest.measure(
            nodeName: "JP-01", config: config
        ) { _, _, _ in throw Boom() }
        XCTAssertNil(failed.latencyMs)
        XCTAssertEqual(failed.error, "Boom")
        let negative = GatewayB2NodeSpeedTest.measure(
            nodeName: "JP-01", config: config
        ) { _, _, _ in -1 }
        XCTAssertEqual(negative.error, "invalid_latency")
    }

    func testSwitchLogRing() {
        let log = GatewayB2SwitchLog(capacity: 2)
        log.record(atMs: 1, fromName: nil, toName: "a", reason: "manual")
        log.record(atMs: 2, fromName: "a", toName: "b", reason: "failover")
        log.record(atMs: 3, fromName: "b", toName: "c", reason: "auto_fastest")
        XCTAssertEqual(log.snapshot().count, 2)
        XCTAssertEqual(log.lines().first, "2 a -> b : failover")
    }

    // MARK: 路由判定与内核 fail-closed

    func testRoutePolicyAndKernelMissingFailClosed() {
        // 豆包直连不依赖内核。
        let doubao = GatewayB2RoutePolicy.resolve(
            host: "www.doubao.com", userRules: [], adBlockEnabled: false,
            kernelAvailable: false, selectedNodeName: nil)
        XCTAssertEqual(doubao.route, .direct)
        XCTAssertTrue(doubao.executable)
        // 国外域名走节点：内核缺失 fail-closed 明说，不改直连。
        let node = GatewayB2RoutePolicy.resolve(
            host: "chatgpt.com", userRules: [], adBlockEnabled: false,
            kernelAvailable: false, selectedNodeName: "JP-01")
        XCTAssertEqual(node.route, .node)
        XCTAssertFalse(node.executable)
        XCTAssertEqual(
            node.failClosedReason,
            GatewayB2RoutePolicy.kernelMissingReason)
        // 内核可用但无选中节点同样 fail-closed。
        let noNode = GatewayB2RoutePolicy.resolve(
            host: "chatgpt.com", userRules: [], adBlockEnabled: false,
            kernelAvailable: true, selectedNodeName: nil)
        XCTAssertFalse(noNode.executable)
        // 内核可用且有节点才可执行。
        let ready = GatewayB2RoutePolicy.resolve(
            host: "chatgpt.com", userRules: [], adBlockEnabled: false,
            kernelAvailable: true, selectedNodeName: "JP-01")
        XCTAssertTrue(ready.executable)
        // bypass 不被用户规则改道。
        let userRejectAll = [GatewayB2Rule(
            kind: .domainKeyword, value: "local", action: .reject)]
        let bypass = GatewayB2RoutePolicy.resolve(
            host: "printer.local", userRules: userRejectAll,
            adBlockEnabled: true, kernelAvailable: false,
            selectedNodeName: nil)
        XCTAssertEqual(bypass.route, .bypass)
        XCTAssertTrue(bypass.executable)
        // 广告拒绝不依赖内核。
        let ad = GatewayB2RoutePolicy.resolve(
            host: "ads.doubleclick.net", userRules: [],
            adBlockEnabled: true, kernelAvailable: false,
            selectedNodeName: nil)
        XCTAssertEqual(ad.route, .reject)
        XCTAssertTrue(ad.executable)
        XCTAssertNotNil(ad.hitRule)
    }

    func testMissingKernelThrows() async {
        let kernel = GatewayB2MissingKernel()
        XCTAssertFalse(kernel.isAvailable)
        let config = GatewayB2NodeConfig(
            server: "jp.example.com", port: 8443, sni: "jp.example.com",
            type: .anyTLS, password: "pw")
        do {
            _ = try await kernel.start(node: config)
            XCTFail("missing kernel must throw")
        } catch let error as GatewayB2KernelError {
            XCTAssertEqual(
                error,
                .kernelMissing(
                    reason: GatewayB2RoutePolicy.kernelMissingReason))
        } catch {
            XCTFail("unexpected error \(error)")
        }
    }

    func testLoadGate() {
        XCTAssertEqual(
            GatewayB2LoadGate.decision(
                enabled: false, proxyPort: nil, proxyApplied: false,
                route: .node, kernelAvailable: false,
                selectedNodeName: nil),
            .directAllowed)
        if case .failClosed = GatewayB2LoadGate.decision(
            enabled: true, proxyPort: nil, proxyApplied: false,
            route: .direct, kernelAvailable: false,
            selectedNodeName: nil) {
        } else {
            XCTFail("enabled without proxy must fail closed")
        }
        if case .failClosed = GatewayB2LoadGate.decision(
            enabled: true, proxyPort: 8080, proxyApplied: true,
            route: .node, kernelAvailable: false,
            selectedNodeName: "JP-01") {
        } else {
            XCTFail("node route without kernel must fail closed")
        }
        XCTAssertEqual(
            GatewayB2LoadGate.decision(
                enabled: true, proxyPort: 8080, proxyApplied: true,
                route: .direct, kernelAvailable: false,
                selectedNodeName: nil),
            .viaProxy(port: 8080))
        var loaded = false
        let allowed = GatewayB2LoadGate.guardLoad(
            .failClosed(reason: "x")) { loaded = true }
        XCTAssertFalse(allowed)
        XCTAssertFalse(loaded)
    }

    /// E round3：App 内 WKWebView 入口全登记、全覆盖（CI 重触发2：Xcode job 队列 cancelled）；
    /// 系统打开（附件预览）明说未覆盖不冒充。
    func testWebViewCoverageRegistry() {
        let entries = GatewayWebViewCoverage.entries
        // 每个 Surface 恰登记一次，无遗漏无重复。
        XCTAssertEqual(
            entries.map(\.surface).sorted { $0.rawValue < $1.rawValue },
            GatewayWebViewCoverage.Surface.allCases
                .sorted { $0.rawValue < $1.rawValue })
        // App 内三个创建点：网页腿 + 探针页 + 附件预览，均接线+加载门。
        let inApp = entries.filter(\.isInAppWebView)
        XCTAssertEqual(
            Set(inApp.map(\.surface)),
            [.webSeat, .gatewayProbe, .attachmentPreview])
        for entry in inApp {
            XCTAssertTrue(entry.usesGatewayWiring, "\(entry.surface)")
            XCTAssertTrue(entry.usesLoadGate, "\(entry.surface)")
            XCTAssertTrue(entry.covered, "\(entry.surface)")
            XCTAssertFalse(entry.creationSite.isEmpty)
        }
        XCTAssertEqual(
            GatewayWebViewCoverage.uncoveredInAppSurfaces, [])
        // 附件预览改 App 内浏览器：已覆盖，不再系统打开绕过。
        let preview = entries.first { $0.surface == .attachmentPreview }
        XCTAssertEqual(preview?.isInAppWebView, true)
        XCTAssertEqual(preview?.covered, true)
        XCTAssertEqual(preview?.usesGatewayWiring, true)
        XCTAssertEqual(preview?.usesLoadGate, true)
        // 创建点登记须指向真实文件，审查可逐一核对。
        XCTAssertTrue(entries[0].creationSite.hasPrefix("WebSeat.swift:"))
        XCTAssertTrue(entries[1].creationSite.hasPrefix("GatewayProbeView.swift:"))
        XCTAssertTrue(entries[2].creationSite.hasPrefix("GatewayAttachmentPreview.swift:"))
    }

    /// 探针页加载门同口径：配置未应用成功即 fail-closed，
    /// 应用成功才 viaProxy 放行（与网页腿同一判定函数）。
    func testProbeLoadGateParity() {
        if case .failClosed = GatewayB2LoadGate.decision(
            enabled: true, proxyPort: 18080, proxyApplied: false,
            route: .direct, kernelAvailable: false,
            selectedNodeName: nil) {
        } else {
            XCTFail("probe without applied config must fail closed")
        }
        XCTAssertEqual(
            GatewayB2LoadGate.decision(
                enabled: true, proxyPort: 18080, proxyApplied: true,
                route: .direct, kernelAvailable: false,
                selectedNodeName: nil),
            .viaProxy(port: 18080))
    }

    // MARK: 状态往返 / 调度 / 校验

    func testStateCodableRoundTrip() throws {
        let parsed = GatewayB2SubscriptionParser.parse(
            anyTLSLink() + "\n" + vlessLink())
        var state = GatewayB2State()
        state.enabled = true
        state.adBlockEnabled = true
        state.subscription.url = "https://example.com/sub"
        state.subscription.nodes = parsed.nodes
        state.subscription.manualName = "HK-01"
        state.subscription.autoName = "JP-01"
        state.subscription.intervalHours = 12
        state.subscription.lastUpdatedAtMs = 123456
        state.subscription.latenciesMs = ["JP-01": 80, "HK-01": 120]
        state.userRules = [GatewayB2Rule(
            kind: .domainSuffix, value: "example.com", action: .node)]

        let data = try JSONEncoder().encode(state)
        let decoded = try JSONDecoder().decode(GatewayB2State.self, from: data)
        XCTAssertEqual(decoded, state)
        // 手动优先于自动最快。
        XCTAssertEqual(decoded.subscription.activeNode()?.name, "HK-01")
        // description 不泄订阅链接/密码。
        XCTAssertFalse(decoded.subscription.description.contains("example.com/sub"))
        XCTAssertFalse(
            decoded.subscription.nodes[0].config.description
                .contains("secret-pass"))
    }

    func testLegacyNodeJSONDefaults() throws {
        // 旧存量 JSON 无 type/password/tlsVerify：按 VLESS 兼容。
        let legacy = """
        {"server":"hk.example.com","port":443,"uuid":"\(uuid)",
         "realityPublicKey":"PUB","shortId":"ab",
         "sni":"www.microsoft.com","flow":"xtls-rprx-vision",
         "coreSocksPort":0}
        """
        let config = try JSONDecoder().decode(
            GatewayB2NodeConfig.self, from: Data(legacy.utf8))
        XCTAssertEqual(config.type, .vlessReality)
        XCTAssertEqual(config.password, "")
        XCTAssertTrue(config.tlsVerify)
        XCTAssertNil(config.validate())
        // 未知 type 抛错，不猜协议。
        let unknown = """
        {"server":"x.example.com","port":443,"sni":"x.example.com",
         "type":"WIREGUARD"}
        """
        XCTAssertThrowsError(try JSONDecoder().decode(
            GatewayB2NodeConfig.self, from: Data(unknown.utf8)))
    }

    func testNodeValidateNegatives() {
        XCTAssertNotNil(GatewayB2NodeConfig(
            server: "", port: 443, sni: "x.com",
            type: .anyTLS, password: "pw").validate())
        XCTAssertNotNil(GatewayB2NodeConfig(
            server: "x.com", port: 0, sni: "x.com",
            type: .anyTLS, password: "pw").validate())
        XCTAssertNotNil(GatewayB2NodeConfig(
            server: "x.com", port: 443, sni: "x.com",
            type: .anyTLS, password: "").validate())
        XCTAssertNotNil(GatewayB2NodeConfig(
            server: "x.com", port: 443, uuid: uuid,
            realityPublicKey: "PUB", shortId: "abc",
            sni: "x.com").validate()) // shortId 奇数位
        XCTAssertNotNil(GatewayB2NodeConfig(
            server: "x.com", port: 443, uuid: uuid,
            realityPublicKey: "PUB", shortId: "ab", sni: "x.com",
            flow: "unsupported-flow").validate())
        XCTAssertNil(GatewayB2NodeConfig(
            server: "x.com", port: 443, sni: "x.com",
            type: .anyTLS, password: "pw").validate())
    }

    func testSubscriptionSchedule() {
        XCTAssertFalse(GatewayB2SubscriptionSchedule.isDue(
            lastUpdatedAtMs: 0, intervalHours: 0, nowMs: 999999))
        XCTAssertTrue(GatewayB2SubscriptionSchedule.isDue(
            lastUpdatedAtMs: 0, intervalHours: 24, nowMs: 1))
        let hour: Int64 = 60 * 60 * 1000
        XCTAssertFalse(GatewayB2SubscriptionSchedule.isDue(
            lastUpdatedAtMs: 100 * hour, intervalHours: 24,
            nowMs: 110 * hour))
        XCTAssertTrue(GatewayB2SubscriptionSchedule.isDue(
            lastUpdatedAtMs: 100 * hour, intervalHours: 24,
            nowMs: 124 * hour))
        // 时钟回拨未到期。
        XCTAssertFalse(GatewayB2SubscriptionSchedule.isDue(
            lastUpdatedAtMs: 100 * hour, intervalHours: 24,
            nowMs: 50 * hour))
    }

    func testSubscriptionAutoUpdateDecision() {
        let hour: Int64 = 60 * 60 * 1000
        var sub = GatewayB2SubscriptionState(
            url: "https://example.com/sub", intervalHours: 24,
            lastUpdatedAtMs: 100 * hour)
        // 到期 + 有链接 -> 自动更新。
        XCTAssertTrue(GatewayB2SubscriptionAutoUpdate.shouldUpdate(
            subscription: sub, nowMs: 124 * hour))
        // 未到期不拉。
        XCTAssertFalse(GatewayB2SubscriptionAutoUpdate.shouldUpdate(
            subscription: sub, nowMs: 110 * hour))
        // 无链接（空/纯空白）到期也不拉，不猜地址。
        sub.url = "   "
        XCTAssertFalse(GatewayB2SubscriptionAutoUpdate.shouldUpdate(
            subscription: sub, nowMs: 999 * hour))
        // 间隔关（0）不自动更新。
        sub.url = "https://example.com/sub"
        sub.intervalHours = 0
        XCTAssertFalse(GatewayB2SubscriptionAutoUpdate.shouldUpdate(
            subscription: sub, nowMs: 999 * hour))
        // 从未更新 + 有链接 -> 到期自动拉。
        sub.intervalHours = 24
        sub.lastUpdatedAtMs = 0
        XCTAssertTrue(GatewayB2SubscriptionAutoUpdate.shouldUpdate(
            subscription: sub, nowMs: 1))
        // 间隔解析：空/非法/负数保留旧值，0 合法，上限 720。
        XCTAssertEqual(GatewayB2SubscriptionAutoUpdate
            .clampIntervalHours(text: "", fallback: 12), 12)
        XCTAssertEqual(GatewayB2SubscriptionAutoUpdate
            .clampIntervalHours(text: "abc", fallback: 12), 12)
        XCTAssertEqual(GatewayB2SubscriptionAutoUpdate
            .clampIntervalHours(text: "-3", fallback: 12), 12)
        XCTAssertEqual(GatewayB2SubscriptionAutoUpdate
            .clampIntervalHours(text: "0", fallback: 12), 0)
        XCTAssertEqual(GatewayB2SubscriptionAutoUpdate
            .clampIntervalHours(text: " 48 ", fallback: 12), 48)
        XCTAssertEqual(GatewayB2SubscriptionAutoUpdate
            .clampIntervalHours(text: "9999", fallback: 12), 720)
    }

    func testDoubaoDirectPolicyNegatives() {
        XCTAssertTrue(GatewayB2DoubaoDirectPolicy.isDirect(
            host: "api.doubao.com:443"))
        XCTAssertTrue(GatewayB2DoubaoDirectPolicy.isDirect(
            host: "p1.byteimg.com"))
        XCTAssertFalse(GatewayB2DoubaoDirectPolicy.isDirect(
            host: "evilbyteimg.com"))
        XCTAssertFalse(GatewayB2DoubaoDirectPolicy.isDirect(
            host: "byteimg.com.evil.com"))
        XCTAssertFalse(GatewayB2DoubaoDirectPolicy.isDirect(host: ""))
    }

    // MARK: D 返修：运行时接线（代理启停/加载门/清配置/内核拒绝）

    func testProxyRouteDecisions() {
        var state = GatewayB2State(enabled: true)
        state.subscription.nodes = GatewayB2SubscriptionParser
            .parse(anyTLSLink()).nodes
        state.subscription.manualName = "JP-01"
        // 豆包直连经代理校验公网出口；私网 bypass 允许私网。
        XCTAssertEqual(
            GatewayB2Runtime.proxyRoute(
                host: "www.doubao.com", state: state,
                kernelAvailable: false),
            .directValidated)
        XCTAssertEqual(
            GatewayB2Runtime.proxyRoute(
                host: "127.0.0.1", state: state, kernelAvailable: false),
            .directBypass)
        // 节点路由内核缺失：明确 502 拒绝，绝不改直连。
        let nodeDecision = GatewayB2Runtime.proxyRoute(
            host: "chatgpt.com", state: state, kernelAvailable: false)
        guard case .reject(let status, let reason) = nodeDecision else {
            return XCTFail("node route without kernel must reject")
        }
        XCTAssertTrue(status.hasPrefix("502"))
        XCTAssertTrue(reason.contains("内核缺失"))
        // 内核就绪（SOCKS 端口在场）：节点路由走 socks 上游，
        // 内核可用但未启动（无端口）仍 502 拒绝不直连。
        XCTAssertEqual(
            GatewayB2Runtime.proxyRoute(
                host: "chatgpt.com", state: state,
                kernelAvailable: true, kernelSocksPort: 18089),
            .viaKernelSocks(port: 18089))
        guard case .reject = GatewayB2Runtime.proxyRoute(
            host: "chatgpt.com", state: state,
            kernelAvailable: true, kernelSocksPort: nil)
        else {
            return XCTFail("kernel available without socks port must reject")
        }
        // REJECT 规则拒绝。
        state.adBlockEnabled = true
        let adDecision = GatewayB2Runtime.proxyRoute(
            host: "ads.doubleclick.net", state: state,
            kernelAvailable: false)
        guard case .reject = adDecision else {
            return XCTFail("ad host must reject when adBlock on")
        }
    }

    func testRuntimeEnableApplyDisableClears() async {
        final class Box: @unchecked Sendable {
            var appliedPorts: [UInt16?] = []
            var stopped = false
            let lock = NSLock()
            func record(_ port: UInt16?) {
                lock.lock(); appliedPorts.append(port); lock.unlock()
            }
        }
        let box = Box()
        let runtime = GatewayB2Runtime(starter: { _ in
            GatewayB2ProxyHandle(
                port: 18081,
                credential: GatewayCallerCredential(
                    username: "gwprobe", password: "test-only"),
                stop: { box.stopped = true })
        })
        var state = GatewayB2State(enabled: true)
        state.subscription.nodes = GatewayB2SubscriptionParser
            .parse(anyTLSLink()).nodes
        state.subscription.manualName = "JP-01"

        // 启用前：开关关直连放行（正常口径）。
        XCTAssertEqual(
            runtime.loadDecision(host: "www.doubao.com"), .directAllowed)

        // 启用但尚无数据仓确认应用：加载门 fail-closed 不许 load。
        let error = await runtime.setEnabled(true, state: state)
        XCTAssertNil(error)
        XCTAssertEqual(runtime.snapshot.proxyPort, 18081)
        XCTAssertFalse(runtime.snapshot.proxyApplied)
        if case .failClosed = runtime.loadDecision(host: "www.doubao.com") {
        } else {
            XCTFail("enabled before proxyApplied must fail closed")
        }

        // 注册数据仓 applier：立刻应用当前代理，之后经代理 load。
        runtime.registerStoreApplier(id: "seat-a") { port, credential, _ in
            box.record(port)
            return port != nil && credential != nil
        }
        XCTAssertTrue(runtime.snapshot.proxyApplied)
        XCTAssertEqual(
            runtime.loadDecision(host: "www.doubao.com"),
            .viaProxy(port: 18081))
        // 节点路由内核缺失仍 fail-closed。
        if case .failClosed(let reason) =
            runtime.loadDecision(host: "chatgpt.com") {
            XCTAssertTrue(reason.contains("内核缺失"))
        } else {
            XCTFail("node route without kernel must fail closed")
        }
        let generationOn = runtime.snapshot.generation

        // 关闭：停代理、applier 收到 nil 清配置、generation 递增。
        let offError = await runtime.setEnabled(false, state: state)
        XCTAssertNil(offError)
        XCTAssertTrue(box.stopped)
        XCTAssertEqual(box.appliedPorts, [18081, nil])
        XCTAssertNil(runtime.snapshot.proxyPort)
        XCTAssertFalse(runtime.snapshot.proxyApplied)
        XCTAssertGreaterThan(runtime.snapshot.generation, generationOn)
        XCTAssertEqual(
            runtime.loadDecision(host: "www.doubao.com"), .directAllowed)
    }

    func testRuntimeStartFailureFailClosed() async {
        struct Boom: Error {}
        let runtime = GatewayB2Runtime(starter: { _ in throw Boom() })
        let state = GatewayB2State(enabled: true)
        let error = await runtime.setEnabled(true, state: state)
        XCTAssertNotNil(error)
        XCTAssertNil(runtime.snapshot.proxyPort)
        if case .failClosed = runtime.loadDecision(host: "www.doubao.com") {
        } else {
            XCTFail("proxy start failure must fail closed, never direct")
        }
    }

    func testRuntimePerStoreAppliedGateAndUnregister() async {
        let runtime = GatewayB2Runtime(starter: { _ in
            GatewayB2ProxyHandle(
                port: 18082,
                credential: GatewayCallerCredential(
                    username: "gwprobe", password: "test" + "-only"),
                stop: {})
        })
        let state = GatewayB2State(enabled: true)
        _ = await runtime.setEnabled(true, state: state)
        // seat-a 应用成功，seat-b 应用失败：b 不得被 a 放行。
        let tokenA = runtime.registerStoreApplier(id: "seat-a") {
            port, _, _ in port != nil
        }
        let tokenB = runtime.registerStoreApplier(id: "seat-b") {
            _, _, _ in false
        }
        XCTAssertFalse(runtime.snapshot.proxyApplied)
        XCTAssertEqual(runtime.snapshot.appliedStoreIds, ["seat-a"])
        XCTAssertEqual(
            runtime.loadDecision(host: "www.doubao.com", storeId: "seat-a"),
            .viaProxy(port: 18082))
        if case .failClosed = runtime.loadDecision(
            host: "www.doubao.com", storeId: "seat-b") {
        } else {
            XCTFail("failed store must stay fail-closed")
        }
        // 注销失败的 seat-b 后全局才算全部应用；注销 a 后清空。
        runtime.unregisterStoreApplier(id: "seat-b", token: tokenB)
        XCTAssertTrue(runtime.snapshot.proxyApplied)
        runtime.unregisterStoreApplier(id: "seat-a", token: tokenA)
        XCTAssertFalse(runtime.snapshot.proxyApplied)
        XCTAssertTrue(runtime.snapshot.appliedStoreIds.isEmpty)
        if case .failClosed = runtime.loadDecision(
            host: "www.doubao.com", storeId: "seat-a") {
        } else {
            XCTFail("unregistered store must fail closed")
        }
    }

    /// GPT P1/P2：applier 内先 confirm 再 load 时加载门已放行；
    /// 失败仓不放行；旧 token 注销/确认不动新注册。
    func testRuntimeConfirmBeforeLoadAndStaleToken() async {
        let runtime = GatewayB2Runtime(starter: { _ in
            GatewayB2ProxyHandle(
                port: 18083,
                credential: GatewayCallerCredential(
                    username: "gwprobe", password: "test" + "-only"),
                stop: {})
        })
        let state = GatewayB2State(enabled: true)
        _ = await runtime.setEnabled(true, state: state)
        // 模拟 WebSeat：应用成功 -> confirm -> loadHome 判定。
        let token = UUID()
        var decisionInApplier: GatewayB2LoadGate.Decision?
        runtime.registerStoreApplier(id: "seat-a", token: token) {
            port, _, generation in
            guard let port else { return false }
            XCTAssertTrue(runtime.confirmStoreApplied(
                id: "seat-a", token: token, port: port,
                generation: generation))
            decisionInApplier = runtime.loadDecision(
                host: "www.doubao.com", storeId: "seat-a")
            return true
        }
        XCTAssertEqual(decisionInApplier, .viaProxy(port: 18083))
        // 同 id 新 Session 替换注册（尚未确认）：旧 token 的
        // 注销与迟到确认都不得动新注册。
        let newToken = UUID()
        runtime.registerStoreApplier(id: "seat-a", token: newToken) {
            _, _, _ in false
        }
        XCTAssertTrue(runtime.snapshot.appliedStoreIds.isEmpty)
        runtime.unregisterStoreApplier(id: "seat-a", token: token)
        XCTAssertFalse(runtime.confirmStoreApplied(
            id: "seat-a", token: token, port: 18083,
            generation: runtime.snapshot.generation))
        if case .failClosed = runtime.loadDecision(
            host: "www.doubao.com", storeId: "seat-a") {
        } else {
            XCTFail("stale token must not release the load gate")
        }
        // 新 token 确认后放行；注销新 token 后 fail-closed。
        XCTAssertTrue(runtime.confirmStoreApplied(
            id: "seat-a", token: newToken, port: 18083,
            generation: runtime.snapshot.generation))
        XCTAssertEqual(
            runtime.loadDecision(host: "www.doubao.com", storeId: "seat-a"),
            .viaProxy(port: 18083))
        runtime.unregisterStoreApplier(id: "seat-a", token: newToken)
        if case .failClosed = runtime.loadDecision(
            host: "www.doubao.com", storeId: "seat-a") {
        } else {
            XCTFail("unregistered store must fail closed")
        }
    }
    /// GPT 打回：stop/re-enable 后旧代理迟到确认拒绝；
    /// setEnabled 合并不得清掉并发新 Session 的确认。
    func testRuntimeStaleGenerationConfirmAndMergeRace() async throws {
        final class Box: @unchecked Sendable {
            var nextPort: UInt16 = 18084
            var applySucceeds = true
            let lock = NSLock()
            func port() -> UInt16 {
                lock.lock(); defer { lock.unlock() }
                defer { nextPort += 1 }
                return nextPort
            }
        }
        let box = Box()
        let runtime = GatewayB2Runtime(starter: { _ in
            GatewayB2ProxyHandle(
                port: box.port(),
                credential: GatewayCallerCredential(
                    username: "gwprobe", password: "test" + "-only"),
                stop: {})
        })
        let state = GatewayB2State(enabled: true)
        let token = UUID()
        var firstContext: (port: UInt16, generation: Int)?
        runtime.registerStoreApplier(id: "seat-a", token: token) {
            port, _, generation in
            guard let port else { return true }
            if firstContext == nil {
                firstContext = (port, generation)
            }
            return box.applySucceeds
        }
        _ = await runtime.setEnabled(true, state: state)
        let stale = try XCTUnwrap(firstContext)
        XCTAssertEqual(
            runtime.loadDecision(host: "www.doubao.com", storeId: "seat-a"),
            .viaProxy(port: stale.port))
        // stop 后 re-enable 换新端口/generation，且本次应用失败：
        // 旧回调迟到确认不得按新配置放行。
        _ = await runtime.setEnabled(false, state: state)
        box.applySucceeds = false
        _ = await runtime.setEnabled(true, state: state)
        XCTAssertNotEqual(runtime.snapshot.proxyPort, stale.port)
        XCTAssertFalse(runtime.confirmStoreApplied(
            id: "seat-a", token: token, port: stale.port,
            generation: stale.generation))
        // 端口对但 generation 旧、generation 对但端口旧，同样拒绝。
        XCTAssertFalse(runtime.confirmStoreApplied(
            id: "seat-a", token: token,
            port: runtime.snapshot.proxyPort!,
            generation: stale.generation))
        XCTAssertFalse(runtime.confirmStoreApplied(
            id: "seat-a", token: token, port: stale.port,
            generation: runtime.snapshot.generation))
        if case .failClosed = runtime.loadDecision(
            host: "www.doubao.com", storeId: "seat-a") {
        } else {
            XCTFail("stale confirm must not release the load gate")
        }
        // 并发合并：setEnabled 应用 seat-a 期间注册 seat-b 并
        // 确认，合并后 seat-b 确认不得被整体覆盖清掉。
        _ = await runtime.setEnabled(false, state: state)
        box.applySucceeds = true
        var registeredB = false
        let runtimeSeatBToken = UUID()
        runtime.registerStoreApplier(id: "seat-c") { port, _, _ in
            guard port != nil else { return true }
            if !registeredB {
                registeredB = true
                runtime.registerStoreApplier(
                    id: "seat-b", token: runtimeSeatBToken) {
                    innerPort, _, innerGeneration in
                    guard let innerPort else { return true }
                    return runtime.confirmStoreApplied(
                        id: "seat-b",
                        token: runtimeSeatBToken,
                        port: innerPort, generation: innerGeneration)
                }
            }
            return true
        }
        _ = await runtime.setEnabled(true, state: state)
        XCTAssertTrue(
            runtime.snapshot.appliedStoreIds.contains("seat-b"),
            "concurrent confirm must survive setEnabled merge")
    }

    /// GPT 阻断：代理应用成功但确认过期时整体返回 false，
    /// 且加载门保持 fail-closed（不放行、不报成功）。
    func testExpiredConfirmReturnsFalseAndLoadGateFailClosed() async {
        XCTAssertFalse(GatewayB2LoadGate.storeApplySucceeded(
            applied: true, needsConfirm: true, confirmed: false))
        XCTAssertTrue(GatewayB2LoadGate.storeApplySucceeded(
            applied: true, needsConfirm: true, confirmed: true))
        XCTAssertTrue(GatewayB2LoadGate.storeApplySucceeded(
            applied: true, needsConfirm: false, confirmed: false))
        XCTAssertFalse(GatewayB2LoadGate.storeApplySucceeded(
            applied: false, needsConfirm: false, confirmed: true))
        let runtime = GatewayB2Runtime(starter: { _ in
            GatewayB2ProxyHandle(
                port: 18085,
                credential: GatewayCallerCredential(
                    username: "gwprobe", password: "test" + "-only"),
                stop: {})
        })
        let state = GatewayB2State(enabled: true)
        _ = await runtime.setEnabled(true, state: state)
        let token = UUID()
        var applierResult: Bool?
        // 模拟 WebSeat：应用成功，但用过期 generation 确认。
        runtime.registerStoreApplier(id: "seat-a", token: token) {
            port, _, generation in
            guard let port else { return false }
            let applied = true
            let confirmed = applied && runtime.confirmStoreApplied(
                id: "seat-a", token: token, port: port,
                generation: generation - 1)
            let result = GatewayB2LoadGate.storeApplySucceeded(
                applied: applied, needsConfirm: true,
                confirmed: confirmed)
            applierResult = result
            return result
        }
        XCTAssertEqual(applierResult, false)
        XCTAssertTrue(runtime.snapshot.appliedStoreIds.isEmpty)
        if case .failClosed = runtime.loadDecision(
            host: "www.doubao.com", storeId: "seat-a") {
        } else {
            XCTFail("expired confirm must keep load gate fail-closed")
        }
    }


    // MARK: E 返修：kernel 生命周期 / Keychain 更新

    func testInjectedKernelSurvivesSetEnabled() async {
        final class FakeKernel: GatewayB2OutboundKernel,
            @unchecked Sendable {
            var isAvailable: Bool { true }
            var unavailableReason: String { "" }
            private(set) var startedNode: String?
            private(set) var stopCount = 0
            func start(node: GatewayB2NodeConfig) async throws -> UInt16 {
                startedNode = node.server
                return 19090
            }
            func stop() { stopCount += 1 }
        }
        let kernel = FakeKernel()
        let runtime = GatewayB2Runtime(starter: { _ in
            GatewayB2ProxyHandle(
                port: 18090,
                credential: GatewayCallerCredential(
                    username: "gwprobe", password: "test-only"),
                stop: {})
        })
        var state = GatewayB2State(enabled: true)
        state.subscription.nodes = GatewayB2SubscriptionParser
            .parse(anyTLSLink()).nodes
        state.subscription.manualName = "JP-01"
        runtime.injectKernel(kernel)
        // setEnabled/configure 默认路径不得覆盖注入内核。
        runtime.configure(state: state)
        XCTAssertTrue(runtime.kernelAvailable)
        let error = await runtime.setEnabled(true, state: state)
        XCTAssertNil(error)
        XCTAssertTrue(runtime.kernelAvailable)
        XCTAssertNotNil(kernel.startedNode)
        runtime.registerStoreApplier(id: "seat-k") { port, credential, _ in
            port != nil && credential != nil
        }
        // 节点路由经注入内核放行（不再 502 内核缺失）。
        XCTAssertEqual(
            runtime.loadDecision(host: "chatgpt.com"),
            .viaProxy(port: 18090))
        XCTAssertEqual(
            GatewayB2Runtime.proxyRoute(
                host: "chatgpt.com", state: state,
                kernelAvailable: true, kernelSocksPort: 19090),
            .viaKernelSocks(port: 19090))
        // 关开关停内核，再开仍保留注入（不被 Missing 覆盖）。
        _ = await runtime.setEnabled(false, state: state)
        XCTAssertGreaterThan(kernel.stopCount, 0)
        XCTAssertTrue(runtime.kernelAvailable)
        _ = await runtime.setEnabled(true, state: state)
        XCTAssertTrue(runtime.kernelAvailable)
        _ = await runtime.setEnabled(false, state: state)
    }

    /// GPT P1 竞态：setEnabled(true) 在 kernel.start await 期间
    /// 并发 setEnabled(false)，start 释放后须停刚启动的内核、
    /// 不得再起 proxy、不得发布端口。
    func testDisableDuringKernelStartStopsKernelAndSkipsProxy() async {
        final class BlockingKernel: GatewayB2OutboundKernel,
            @unchecked Sendable {
            var isAvailable: Bool { true }
            var unavailableReason: String { "" }
            private let lock = NSLock()
            private var continuation: CheckedContinuation<Void, Never>?
            private var released = false
            private var enteredFlag = false
            private var stops = 0
            var entered: Bool {
                lock.lock(); defer { lock.unlock() }
                return enteredFlag
            }
            var stopCount: Int {
                lock.lock(); defer { lock.unlock() }
                return stops
            }
            func start(node: GatewayB2NodeConfig) async throws -> UInt16 {
                await withCheckedContinuation { cont in
                    lock.lock()
                    enteredFlag = true
                    if released {
                        lock.unlock()
                        cont.resume()
                    } else {
                        continuation = cont
                        lock.unlock()
                    }
                }
                return 19091
            }
            func releaseStart() {
                lock.lock()
                released = true
                let cont = continuation
                continuation = nil
                lock.unlock()
                cont?.resume()
            }
            func stop() {
                lock.lock()
                stops += 1
                lock.unlock()
            }
        }
        final class StarterBox: @unchecked Sendable {
            var called = false
        }
        let kernel = BlockingKernel()
        let starterBox = StarterBox()
        let runtime = GatewayB2Runtime(starter: { _ in
            starterBox.called = true
            return GatewayB2ProxyHandle(
                port: 18091,
                credential: GatewayCallerCredential(
                    username: "gwprobe", password: "test-only"),
                stop: {})
        })
        var state = GatewayB2State(enabled: true)
        state.subscription.nodes = GatewayB2SubscriptionParser
            .parse(anyTLSLink()).nodes
        state.subscription.manualName = "JP-01"
        runtime.injectKernel(kernel)
        let enableTask = Task {
            await runtime.setEnabled(true, state: state)
        }
        // 等 kernel.start 真正阻塞中再并发 disable。
        for _ in 0..<500 where !kernel.entered {
            try? await Task.sleep(nanoseconds: 10_000_000)
        }
        XCTAssertTrue(kernel.entered, "kernel.start must be in flight")
        _ = await runtime.setEnabled(false, state: state)
        let stopsAtDisable = kernel.stopCount
        kernel.releaseStart()
        _ = await enableTask.value
        XCTAssertGreaterThan(
            kernel.stopCount, stopsAtDisable,
            "stale kernel start must stop the just-started kernel")
        XCTAssertFalse(
            starterBox.called,
            "proxy starter must not run after disable")
        XCTAssertFalse(runtime.snapshot.enabled)
        XCTAssertNil(runtime.snapshot.proxyPort)
    }

    // MARK: 缺项补码：failover 门 / currentName / 内核重启

    func testFailoverGateThresholdWindowCooldownAndSuccessReset() {
        var gate = GatewayB2FailoverGate(
            threshold: 3, windowMs: 60_000, cooldownMs: 30_000)
        XCTAssertFalse(gate.recordFailure(nowMs: 0))
        XCTAssertFalse(gate.recordFailure(nowMs: 1_000))
        gate.recordSuccess()
        XCTAssertFalse(gate.recordFailure(nowMs: 2_000))
        XCTAssertFalse(gate.recordFailure(nowMs: 3_000))
        XCTAssertTrue(gate.recordFailure(nowMs: 4_000))
        // 冷却内并发批量失败不重复触发。
        XCTAssertFalse(gate.recordFailure(nowMs: 5_000))
        XCTAssertFalse(gate.recordFailure(nowMs: 33_999))
        // 冷却后窗口外旧故障不累计。
        XCTAssertFalse(gate.recordFailure(nowMs: 100_000))
        XCTAssertFalse(gate.recordFailure(nowMs: 161_000))
        XCTAssertFalse(gate.recordFailure(nowMs: 162_000))
        XCTAssertTrue(gate.recordFailure(nowMs: 163_000))
    }

    func testCurrentNamePrecedenceAndLegacyDecode() throws {
        var sub = GatewayB2SubscriptionState()
        sub.nodes = GatewayB2SubscriptionParser.parse(
            anyTLSLink() + "\n" + anyTLSLink(
                name: "US-01", host: "us.example.com")).nodes
        sub.manualName = "JP-01"
        sub.autoName = "US-01"
        XCTAssertEqual(sub.activeNode()?.name, "JP-01")
        // 故障切换后 current 指向备选，手动偏好保留。
        sub.currentName = "US-01"
        XCTAssertEqual(sub.activeNode()?.name, "US-01")
        XCTAssertEqual(sub.manualName, "JP-01")
        // current 指向已删节点回退手动，不指向幽灵。
        sub.currentName = "ghost"
        XCTAssertEqual(sub.activeNode()?.name, "JP-01")
        // 旧存量 JSON 无 currentName 兼容读回。
        let legacy = """
        {"url":"","nodes":[],"manualName":"JP-01","autoName":null,
         "intervalHours":24,"lastUpdatedAtMs":0,"lastError":null,
         "latenciesMs":{}}
        """
        let decoded = try JSONDecoder().decode(
            GatewayB2SubscriptionState.self, from: Data(legacy.utf8))
        XCTAssertNil(decoded.currentName)
        XCTAssertEqual(decoded.manualName, "JP-01")
    }

    /// 已启用保存/导入/切节点：setEnabled(true) 再次 apply
    /// 必须停旧内核并以新节点重启，不沿用旧配置。
    func testRefreshKernelRestartsWithNewNodeWhileEnabled() async {
        final class FakeKernel: GatewayB2OutboundKernel,
            @unchecked Sendable {
            var isAvailable: Bool { true }
            var unavailableReason: String { "" }
            private(set) var startedServers: [String] = []
            private(set) var stopCount = 0
            func start(node: GatewayB2NodeConfig) async throws -> UInt16 {
                startedServers.append(node.server)
                return 19092
            }
            func stop() { stopCount += 1 }
        }
        let kernel = FakeKernel()
        let runtime = GatewayB2Runtime(starter: { _ in
            GatewayB2ProxyHandle(
                port: 18092,
                credential: GatewayCallerCredential(
                    username: "gwprobe", password: "test" + "-only"),
                stop: {})
        })
        var state = GatewayB2State(enabled: true)
        state.subscription.nodes = GatewayB2SubscriptionParser.parse(
            anyTLSLink() + "\n" + anyTLSLink(
                name: "US-01", host: "us.example.com")).nodes
        state.subscription.manualName = "JP-01"
        state.subscription.currentName = "JP-01"
        runtime.injectKernel(kernel)
        _ = await runtime.setEnabled(true, state: state)
        XCTAssertEqual(kernel.startedServers, ["jp.example.com"])
        XCTAssertEqual(runtime.snapshot.kernelSocksPort, 19092)
        // 故障切换/导入后再次 apply：停旧起新，代理端口不变。
        state.subscription.currentName = "US-01"
        let stopsBefore = kernel.stopCount
        let error = await runtime.setEnabled(true, state: state)
        XCTAssertNil(error)
        XCTAssertEqual(
            kernel.startedServers,
            ["jp.example.com", "us.example.com"])
        XCTAssertGreaterThan(kernel.stopCount, stopsBefore)
        XCTAssertEqual(runtime.snapshot.proxyPort, 18092)
        XCTAssertEqual(runtime.snapshot.kernelSocksPort, 19092)
        _ = await runtime.setEnabled(false, state: state)
    }

    /// 运行时故障上报：阈值内不触发，达阈值回调一次，
    /// 成功清零，关开关不上报触发。
    func testNoteNodeFailureTriggersHandlerAtThreshold() async {
        final class Box: @unchecked Sendable {
            var reasons: [String] = []
            let lock = NSLock()
            func add(_ reason: String) {
                lock.lock(); reasons.append(reason); lock.unlock()
            }
        }
        let box = Box()
        let runtime = GatewayB2Runtime(starter: { _ in
            GatewayB2ProxyHandle(
                port: 18093,
                credential: GatewayCallerCredential(
                    username: "gwprobe", password: "test" + "-only"),
                stop: {})
        })
        runtime.setNodeFailureHandler { box.add($0) }
        let state = GatewayB2State(enabled: true)
        // 未启用：故障不触发。
        runtime.noteNodeFailure(reason: "x", nowMs: 0)
        runtime.noteNodeFailure(reason: "x", nowMs: 1)
        runtime.noteNodeFailure(reason: "x", nowMs: 2)
        XCTAssertTrue(box.reasons.isEmpty)
        _ = await runtime.setEnabled(true, state: state)
        runtime.noteNodeFailure(reason: "socks", nowMs: 10_000)
        runtime.noteNodeFailure(reason: "socks", nowMs: 11_000)
        XCTAssertTrue(box.reasons.isEmpty)
        runtime.noteNodeSuccess()
        runtime.noteNodeFailure(reason: "socks", nowMs: 12_000)
        runtime.noteNodeFailure(reason: "socks", nowMs: 13_000)
        XCTAssertTrue(box.reasons.isEmpty)
        runtime.noteNodeFailure(reason: "socks", nowMs: 14_000)
        XCTAssertEqual(box.reasons, ["socks"])
        // 冷却内不重复触发。
        runtime.noteNodeFailure(reason: "socks", nowMs: 15_000)
        runtime.noteNodeFailure(reason: "socks", nowMs: 16_000)
        runtime.noteNodeFailure(reason: "socks", nowMs: 17_000)
        XCTAssertEqual(box.reasons, ["socks"])
        _ = await runtime.setEnabled(false, state: state)
    }

    func testKeychainSaveUpdateFailureKeepsOldData() throws {
        final class Box: @unchecked Sendable {
            var stored: Data? = Data("old".utf8)
            var failUpdate = true
        }
        let box = Box()
        let backend = GatewayB2KeychainStore.Backend(
            update: { data, _ in
                if box.failUpdate { return errSecAuthFailed }
                if box.stored == nil { return errSecItemNotFound }
                box.stored = data
                return errSecSuccess
            },
            add: { data, _ in
                box.stored = data
                return errSecSuccess
            })
        // 更新失败抛错且旧数据原样可读（不先删）。
        XCTAssertThrowsError(try GatewayB2KeychainStore.save(
            data: Data("new".utf8), account: "a", backend: backend))
        XCTAssertEqual(box.stored, Data("old".utf8))
        // 更新成功替换；不存在时走 Add。
        box.failUpdate = false
        try GatewayB2KeychainStore.save(
            data: Data("new".utf8), account: "a", backend: backend)
        XCTAssertEqual(box.stored, Data("new".utf8))
        box.stored = nil
        try GatewayB2KeychainStore.save(
            data: Data("first".utf8), account: "a", backend: backend)
        XCTAssertEqual(box.stored, Data("first".utf8))
    }

    func testDiagnosticReportTruthfulWhenOffAndUnset() {
        let lines = GatewayB2DiagnosticReport.lines(
            host: "www.doubao.com", state: GatewayB2State(),
            snapshot: GatewayB2Runtime.Snapshot(),
            kernelAvailable: false,
            kernelUnavailableReason: "内核缺失")
            .joined(separator: "\n")
        XCTAssertTrue(lines.contains("订阅=未设置（无订阅节点）"))
        XCTAssertTrue(lines.contains("判定=网关关，不经网关"))
        XCTAssertFalse(lines.contains("可执行：是"))
        XCTAssertTrue(lines.contains("出口 IP=未实测（NOT_RUN"))
        XCTAssertTrue(lines.contains("TUN=iOS 无 TUN"))
        XCTAssertTrue(lines.contains("本地代理=未启动"))
        XCTAssertTrue(lines.contains("内核 SOCKS=未就绪"))
        XCTAssertTrue(lines.contains("当前节点=未选"))
    }

    func testDiagnosticReportFailClosedWhenProxyNotApplied() {
        var state = GatewayB2State()
        state.enabled = true
        var snap = GatewayB2Runtime.Snapshot()
        snap.enabled = true
        snap.proxyPort = 18080
        snap.proxyApplied = false
        let lines = GatewayB2DiagnosticReport.lines(
            host: "www.doubao.com", state: state, snapshot: snap,
            kernelAvailable: true, kernelUnavailableReason: "")
            .joined(separator: "\n")
        XCTAssertTrue(lines.contains("判定=fail-closed"))
        XCTAssertTrue(lines.contains("出口 IP=未实测（NOT_RUN"))
        XCTAssertTrue(lines.contains("代理配置未设置成功"))
    }

    func testDiagnosticReportEnabledBypassNotReportedOff() {
        var state = GatewayB2State()
        state.enabled = true
        var snap = GatewayB2Runtime.Snapshot()
        snap.enabled = true
        snap.proxyPort = 18080
        snap.proxyApplied = true
        let lines = GatewayB2DiagnosticReport.lines(
            host: "localhost", state: state, snapshot: snap,
            kernelAvailable: false, kernelUnavailableReason: "内核缺失")
            .joined(separator: "\n")
        XCTAssertTrue(lines.contains("网关开关=开"))
        XCTAssertTrue(lines.contains("路由=BYPASS"))
        XCTAssertFalse(lines.contains("网关关"))
        XCTAssertTrue(lines.contains("出口 IP=未实测（NOT_RUN"))
    }

    func testDiagnosticReportReverseMismatchNotReportedOff() {
        // 界面/持久化关、运行时仍开：双向一致性检查先行，
        // 不得报网关关/不经网关假绿。
        let state = GatewayB2State()
        var snap = GatewayB2Runtime.Snapshot()
        snap.enabled = true
        snap.proxyPort = 18080
        snap.proxyApplied = true
        let lines = GatewayB2DiagnosticReport.lines(
            host: "www.doubao.com", state: state, snapshot: snap,
            kernelAvailable: true, kernelUnavailableReason: "")
            .joined(separator: "\n")
        XCTAssertTrue(lines.contains("判定=状态不一致：开关关但运行时仍启用"))
        XCTAssertFalse(lines.contains("判定=网关关，不经网关"))
        // 关但代理残留同样状态不一致。
        var residual = GatewayB2Runtime.Snapshot()
        residual.enabled = false
        residual.proxyPort = 18080
        residual.proxyApplied = true
        let residualLines = GatewayB2DiagnosticReport.lines(
            host: "www.doubao.com", state: state, snapshot: residual,
            kernelAvailable: false, kernelUnavailableReason: "内核缺失")
            .joined(separator: "\n")
        XCTAssertTrue(residualLines.contains("判定=状态不一致：开关关但代理/覆盖仍在"))
        XCTAssertFalse(residualLines.contains("判定=网关关，不经网关"))
        // 反向：state 开、运行时未开，同样状态不一致 fail-closed。
        var stateOn = GatewayB2State()
        stateOn.enabled = true
        let onOff = GatewayB2DiagnosticReport.lines(
            host: "www.doubao.com", state: stateOn,
            snapshot: GatewayB2Runtime.Snapshot(),
            kernelAvailable: false, kernelUnavailableReason: "内核缺失")
            .joined(separator: "\n")
        XCTAssertTrue(onOff.contains("判定=状态不一致：开关开但运行时未启用"))
        XCTAssertTrue(onOff.contains("fail-closed"))
        XCTAssertFalse(onOff.contains("判定=网关关，不经网关"))
    }

    func testDiagnosticReportNodeNeedsKernelSocks() {
        var state = GatewayB2State()
        state.enabled = true
        state.subscription = GatewayB2SubscriptionState(
            url: "https://example.com/sub",
            nodes: [GatewayB2SubscriptionNode(
                name: "JP-01",
                config: GatewayB2NodeConfig(
                    server: "jp.example.com", port: 8443,
                    sni: "jp.example.com",
                    type: .anyTLS, password: "x"))],
            manualName: "JP-01")
        var snap = GatewayB2Runtime.Snapshot()
        snap.enabled = true
        snap.proxyPort = 18080
        snap.proxyApplied = true
        snap.kernelSocksPort = nil
        let lines = GatewayB2DiagnosticReport.lines(
            host: "chatgpt.com", state: state, snapshot: snap,
            kernelAvailable: true, kernelUnavailableReason: "")
            .joined(separator: "\n")
        XCTAssertTrue(lines.contains("订阅=已设置，节点=1"))
        XCTAssertTrue(lines.contains("内核 SOCKS 未就绪"))
        snap.kernelSocksPort = 11082
        let ready = GatewayB2DiagnosticReport.lines(
            host: "chatgpt.com", state: state, snapshot: snap,
            kernelAvailable: true, kernelUnavailableReason: "")
            .joined(separator: "\n")
        XCTAssertTrue(ready.contains("经本地代理"))
        XCTAssertTrue(ready.contains("出口未实测"))
    }

    func testDiagnosticReportInvalidActiveNodeFailClosed() {
        // 代理已应用、kernel SOCKS 有值、kernelAvailable=true，
        // 但选中节点配置无效：不得报经本地代理执行假绿。
        func report(
            host: String, config: GatewayB2NodeConfig
        ) -> String {
            var state = GatewayB2State()
            state.enabled = true
            state.subscription = GatewayB2SubscriptionState(
                url: "https://example.com/sub",
                nodes: [GatewayB2SubscriptionNode(
                    name: "JP-01", config: config)],
                manualName: "JP-01")
            var snap = GatewayB2Runtime.Snapshot()
            snap.enabled = true
            snap.proxyPort = 18080
            snap.proxyApplied = true
            snap.kernelSocksPort = 11082
            return GatewayB2DiagnosticReport.lines(
                host: host, state: state, snapshot: snap,
                kernelAvailable: true, kernelUnavailableReason: "")
                .joined(separator: "\n")
        }
        let badPort = report(
            host: "chatgpt.com",
            config: GatewayB2NodeConfig(
                server: "jp.example.com", port: 0,
                sni: "jp.example.com",
                type: .anyTLS, password: "x"))
        XCTAssertTrue(badPort.contains("已存但无效"))
        XCTAssertTrue(badPort.contains("判定=fail-closed"))
        XCTAssertFalse(badPort.contains("经本地代理"))
        let emptyPassword = report(
            host: "chatgpt.com",
            config: GatewayB2NodeConfig(
                server: "jp.example.com", port: 8443,
                sni: "jp.example.com",
                type: .anyTLS, password: ""))
        XCTAssertTrue(emptyPassword.contains("已存但无效"))
        XCTAssertTrue(emptyPassword.contains("判定=fail-closed"))
        XCTAssertFalse(emptyPassword.contains("经本地代理"))
        // 有效节点正例：仍报经本地代理执行（出口未实测）。
        let valid = report(
            host: "chatgpt.com",
            config: GatewayB2NodeConfig(
                server: "jp.example.com", port: 8443,
                sni: "jp.example.com",
                type: .anyTLS, password: "x"))
        XCTAssertTrue(valid.contains("经本地代理"))
        XCTAssertTrue(valid.contains("出口未实测"))
        // 坏节点不阻断合法 BYPASS 直连。
        let bypass = report(
            host: "localhost",
            config: GatewayB2NodeConfig(
                server: "jp.example.com", port: 0,
                sni: "jp.example.com",
                type: .anyTLS, password: "x"))
        XCTAssertFalse(bypass.contains("判定=fail-closed：节点已存但无效"))
    }
}
