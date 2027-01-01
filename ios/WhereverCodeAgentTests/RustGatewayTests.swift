import XCTest
@testable import WhereverCodeAgent

/// Rust gateway whole-block wiring: Rust-first routing, legacy
/// fallback on binding failure, and negative regressions (bad
/// subscription, empty nodes, health failure). In the SPM
/// pure-logic build native bindings are absent, so production
/// entries must decide on the legacy Swift path unchanged; the
/// sentinel backend proves entries consult Rust first when a
/// backend is present. Real-device NOT_RUN.
final class RustGatewayTests: XCTestCase {
    override func tearDown() {
        RustGateway.setBackendForTesting(nil)
        super.tearDown()
    }

    private class ThrowingBackend: RustGatewayBackend {
    func parseSubscription(_ text: String) throws -> GatewayB2SubscriptionParseResult {
        throw RustGatewayError.unavailable
    }
    func validateNode(_ config: GatewayB2NodeConfig) throws -> String? {
        throw RustGatewayError.unavailable
    }
    func region(of name: String) throws -> String {
        throw RustGatewayError.unavailable
    }
    func parseRuleText(_ text: String) throws -> GatewayB2RuleTextParser.Result {
        throw RustGatewayError.unavailable
    }
    func ruleClashLine(_ rule: GatewayB2Rule) throws -> String {
        throw RustGatewayError.unavailable
    }
    func routeResolve(
            host: String, userRules: [GatewayB2Rule], adBlockEnabled: Bool,
            kernelAvailable: Bool, selectedNodeName: String?
        ) throws -> GatewayB2RouteDecision {
        throw RustGatewayError.unavailable
    }
    func loadGateDecision(
            enabled: Bool, proxyPort: UInt16?, proxyApplied: Bool,
            route: GatewayB2Route, kernelAvailable: Bool,
            selectedNodeName: String?
        ) throws -> GatewayB2LoadGate.Decision {
        throw RustGatewayError.unavailable
    }
    func storeApplySucceeded(
            applied: Bool, needsConfirm: Bool, confirmed: Bool
        ) throws -> Bool {
        throw RustGatewayError.unavailable
    }
    func sortLatencies(
            _ latencies: [GatewayB2NodeLatency]
        ) throws -> [GatewayB2NodeLatency] {
        throw RustGatewayError.unavailable
    }
    func pickFastest(_ latencies: [GatewayB2NodeLatency]) throws -> String? {
        throw RustGatewayError.unavailable
    }
    func nextAfterFailure(
            currentName: String?, latencies: [GatewayB2NodeLatency],
            failedNames: [String]
        ) throws -> String? {
        throw RustGatewayError.unavailable
    }
    func activeNodeName(
            currentName: String?, manualName: String?, autoName: String?,
            availableNames: [String]
        ) throws -> String? {
        throw RustGatewayError.unavailable
    }
    func failoverRecordFailure(
            gate: RustGatewayFailoverState, nowMs: Int64
        ) throws -> RustGatewayFailoverOutcome {
        throw RustGatewayError.unavailable
    }
    func failoverRecordSuccess(
            gate: RustGatewayFailoverState
        ) throws -> RustGatewayFailoverState {
        throw RustGatewayError.unavailable
    }
    func subscriptionShouldUpdate(
            url: String, lastUpdatedAtMs: Int64, intervalHours: Int,
            nowMs: Int64
        ) throws -> Bool {
        throw RustGatewayError.unavailable
    }
    func subscriptionIsDue(
            lastUpdatedAtMs: Int64, intervalHours: Int, nowMs: Int64
        ) throws -> Bool {
        throw RustGatewayError.unavailable
    }
    func clampIntervalHours(text: String, fallback: Int) throws -> Int {
        throw RustGatewayError.unavailable
    }
    func speedTestPrecheck(
            server: String, port: Int, timeoutMs: Int
        ) throws -> String? {
        throw RustGatewayError.unavailable
    }
    func speedTestResult(
            nodeName: String, latencyMs: Int64?, error: String?
        ) throws -> GatewayB2NodeLatency {
        throw RustGatewayError.unavailable
    }
    func switchLogAppend(
            records: [GatewayB2SwitchRecord], record: GatewayB2SwitchRecord,
            capacity: Int
        ) throws -> [GatewayB2SwitchRecord] {
        throw RustGatewayError.unavailable
    }
    func switchLogLines(
            records: [GatewayB2SwitchRecord]
        ) throws -> [String] {
        throw RustGatewayError.unavailable
    }
    func subscriptionCleanup(
            manualName: String?, autoName: String?, currentName: String?,
            latencyNames: [String], availableNames: [String]
        ) throws -> RustGatewaySubscriptionCleanup {
        throw RustGatewayError.unavailable
    }
    func speedSelection(
            manualName: String?, currentName: String?,
            latencies: [GatewayB2NodeLatency]
        ) throws -> RustGatewaySpeedSelection {
        throw RustGatewayError.unavailable
    }
    func coreGroupApply(
            groupName: String, nodes: [RustGatewayCoreNode],
            strategy: RustGatewaySelectorStrategy, maxLatencyMs: UInt32,
            health: [RustGatewayCoreHealth], rrCursor: UInt32,
            lastSelected: UInt32?, operation: RustGatewayCoreGroupOperation,
            operationIndex: UInt32?
        ) throws -> RustGatewayCoreGroupResult {
        throw RustGatewayError.unavailable
    }
    func validateUserRules(
            _ rules: [(suffix: String, action: GatewayB2RuleAction)]
        ) throws -> String? {
        throw RustGatewayError.unavailable
    }
    func dedupUserRules(
            _ rules: [(suffix: String, action: GatewayB2RuleAction)]
        ) throws -> [(suffix: String, action: GatewayB2RuleAction)] {
        throw RustGatewayError.unavailable
    }
    }

    /// Sentinel backend: every method returns a value the legacy
    /// Swift path would not produce for the test inputs, so a
    /// production entry returning the sentinel proves it consulted
    /// Rust first with the expected argument mapping.
    private final class SentinelBackend: ThrowingBackend {
        var precheckError: String?
        override func parseSubscription(
            _ text: String
        ) throws -> GatewayB2SubscriptionParseResult {
            GatewayB2SubscriptionParseResult(
                nodes: [], errors: ["rust-sentinel"])
        }
        override func validateNode(
            _ config: GatewayB2NodeConfig
        ) throws -> String? { "rust-node-error" }
        override func region(of name: String) throws -> String {
            "Rust地区"
        }
        override func parseRuleText(
            _ text: String
        ) throws -> GatewayB2RuleTextParser.Result {
            GatewayB2RuleTextParser.Result(
                rules: [GatewayB2Rule(
                    kind: .domainSuffix, value: "rust.example",
                    action: .reject, source: "user")],
                errors: ["rust-rule-error"])
        }
        override func ruleClashLine(
            _ rule: GatewayB2Rule
        ) throws -> String { "RUST-SENTINEL,line,REJECT" }
        override func routeResolve(
            host: String, userRules: [GatewayB2Rule],
            adBlockEnabled: Bool, kernelAvailable: Bool,
            selectedNodeName: String?
        ) throws -> GatewayB2RouteDecision {
            GatewayB2RouteDecision(
                route: .reject,
                hitRule: GatewayB2Rule(
                    kind: .domainSuffix, value: "rust.example",
                    action: .reject, source: "user"),
                failClosedReason: "rust-route")
        }
        override func loadGateDecision(
            enabled: Bool, proxyPort: UInt16?, proxyApplied: Bool,
            route: GatewayB2Route, kernelAvailable: Bool,
            selectedNodeName: String?
        ) throws -> GatewayB2LoadGate.Decision {
            .failClosed(reason: "rust-gate")
        }
        override func storeApplySucceeded(
            applied: Bool, needsConfirm: Bool, confirmed: Bool
        ) throws -> Bool { false }
        override func sortLatencies(
            _ latencies: [GatewayB2NodeLatency]
        ) throws -> [GatewayB2NodeLatency] {
            Array(latencies.reversed())
        }
        override func pickFastest(
            _ latencies: [GatewayB2NodeLatency]
        ) throws -> String? { "rust-fastest" }
        override func nextAfterFailure(
            currentName: String?, latencies: [GatewayB2NodeLatency],
            failedNames: [String]
        ) throws -> String? { "rust-next" }
        override func activeNodeName(
            currentName: String?, manualName: String?,
            autoName: String?, availableNames: [String]
        ) throws -> String? { "rust-active" }
        override func failoverRecordFailure(
            gate: RustGatewayFailoverState, nowMs: Int64
        ) throws -> RustGatewayFailoverOutcome {
            var next = gate
            next.failureTimesMs = [424_242]
            next.lastTriggeredMs = nowMs
            return RustGatewayFailoverOutcome(
                gate: next, shouldFailover: true)
        }
        override func failoverRecordSuccess(
            gate: RustGatewayFailoverState
        ) throws -> RustGatewayFailoverState {
            var next = gate
            next.failureTimesMs = [777]
            next.lastTriggeredMs = nil
            return next
        }
        override func subscriptionShouldUpdate(
            url: String, lastUpdatedAtMs: Int64, intervalHours: Int,
            nowMs: Int64
        ) throws -> Bool { true }
        override func subscriptionIsDue(
            lastUpdatedAtMs: Int64, intervalHours: Int, nowMs: Int64
        ) throws -> Bool { false }
        override func clampIntervalHours(
            text: String, fallback: Int
        ) throws -> Int { 999 }
        override func speedTestPrecheck(
            server: String, port: Int, timeoutMs: Int
        ) throws -> String? { precheckError }
        override func speedTestResult(
            nodeName: String, latencyMs: Int64?, error: String?
        ) throws -> GatewayB2NodeLatency {
            GatewayB2NodeLatency(
                nodeName: nodeName, latencyMs: 777,
                error: "rust-result")
        }
        override func switchLogAppend(
            records: [GatewayB2SwitchRecord],
            record: GatewayB2SwitchRecord, capacity: Int
        ) throws -> [GatewayB2SwitchRecord] {
            [GatewayB2SwitchRecord(
                atMs: 1, fromName: "rust-from", toName: "rust-to",
                reason: "rust-append")]
        }
        override func switchLogLines(
            records: [GatewayB2SwitchRecord]
        ) throws -> [String] { ["rust-line"] }
        override func subscriptionCleanup(
            manualName: String?, autoName: String?,
            currentName: String?, latencyNames: [String],
            availableNames: [String]
        ) throws -> RustGatewaySubscriptionCleanup {
            RustGatewaySubscriptionCleanup(
                manualName: "rust-manual", autoName: nil,
                currentName: "rust-current",
                latencyNames: ["rust-latency"])
        }
        override func speedSelection(
            manualName: String?, currentName: String?,
            latencies: [GatewayB2NodeLatency]
        ) throws -> RustGatewaySpeedSelection {
            RustGatewaySpeedSelection(
                autoName: "rust-auto", currentName: "rust-current")
        }
        override func coreGroupApply(
            groupName: String, nodes: [RustGatewayCoreNode],
            strategy: RustGatewaySelectorStrategy, maxLatencyMs: UInt32,
            health: [RustGatewayCoreHealth], rrCursor: UInt32,
            lastSelected: UInt32?,
            operation: RustGatewayCoreGroupOperation,
            operationIndex: UInt32?
        ) throws -> RustGatewayCoreGroupResult {
            // Index 0 of the name-descending candidate list is the
            // legacy loser in the selector tests below.
            RustGatewayCoreGroupResult(
                selectedIndex: nodes.isEmpty ? nil : 0,
                health: health, rrCursor: rrCursor,
                lastSelected: nodes.isEmpty ? nil : 0,
                validationError: nil)
        }
        override func validateUserRules(
            _ rules: [(suffix: String, action: GatewayB2RuleAction)]
        ) throws -> String? {
            rules.contains { $0.suffix.contains("sentinel-invalid") }
                ? "rust-invalid-rule" : nil
        }
        override func dedupUserRules(
            _ rules: [(suffix: String, action: GatewayB2RuleAction)]
        ) throws -> [(suffix: String, action: GatewayB2RuleAction)] {
            // Later-wins dedup, but surviving action flipped to
            // .reject so tests can tell Rust dedup ran.
            var byKey: [String: GatewayB2RuleAction] = [:]
            for rule in rules {
                byKey[GatewayB2UserRuleTable.normalizedSuffix(
                    rule.suffix)] = .reject
            }
            return byKey.keys.sorted().map {
                (suffix: $0, action: byKey[$0] ?? .reject)
            }
        }
    }

    private func latency(
        _ name: String, _ ms: Int64?
    ) -> GatewayB2NodeLatency {
        GatewayB2NodeLatency(
            nodeName: name, latencyMs: ms,
            error: ms == nil ? "connect_failed" : nil)
    }

    private func validConfig() -> GatewayB2NodeConfig {
        GatewayB2NodeConfig(
            server: "jp.example.com", port: 443,
            uuid: "11111111-2222-3333-4444-555555555555",
            realityPublicKey: "pubkey", shortId: "abcd",
            sni: "jp.example.com")
    }

    // MARK: Sentinel: every production entry consults Rust first

    func testSentinelSubscriptionNodeRegionRuleEntries() {
        RustGateway.setBackendForTesting(SentinelBackend())
        XCTAssertEqual(
            GatewayB2SubscriptionParser.parse("anything").errors,
            ["rust-sentinel"])
        XCTAssertEqual(validConfig().validate(), "rust-node-error")
        XCTAssertEqual(GatewayB2Region.region(of: "JP-01"), "Rust地区")
        let parsed = GatewayB2RuleTextParser.parse(
            "DOMAIN-SUFFIX,example.com,DIRECT")
        XCTAssertEqual(parsed.errors, ["rust-rule-error"])
        XCTAssertEqual(parsed.rules.first?.value, "rust.example")
        let rule = GatewayB2Rule(
            kind: .domainSuffix, value: "example.com",
            action: .direct, source: "user")
        XCTAssertEqual(rule.clashLine, "RUST-SENTINEL,line,REJECT")
    }

    func testSentinelRouteLoadGateStoreEntries() {
        RustGateway.setBackendForTesting(SentinelBackend())
        let decision = GatewayB2RoutePolicy.resolve(
            host: "example.com", userRules: [], adBlockEnabled: false,
            kernelAvailable: true, selectedNodeName: "node-a")
        XCTAssertEqual(decision.route, .reject)
        XCTAssertEqual(decision.failClosedReason, "rust-route")
        XCTAssertEqual(decision.hitRule?.value, "rust.example")
        XCTAssertEqual(
            GatewayB2LoadGate.decision(
                enabled: false, proxyPort: nil, proxyApplied: false,
                route: .direct, kernelAvailable: false,
                selectedNodeName: nil),
            .failClosed(reason: "rust-gate"))
        XCTAssertFalse(GatewayB2LoadGate.storeApplySucceeded(
            applied: true, needsConfirm: false, confirmed: false))
    }

    func testSentinelLatencySelectorHealthEntries() {
        RustGateway.setBackendForTesting(SentinelBackend())
        let results = [latency("a-node", 10), latency("b-node", 20)]
        XCTAssertEqual(
            GatewayB2NodeSpeedTest.sortResults(results)
                .map { $0.nodeName },
            ["b-node", "a-node"])
        // Core-group selector sentinel (index 0 of name-descending
        // candidates) beats both ios_app pickFastest and legacy.
        XCTAssertEqual(
            GatewayB2NodeSelection.pickFastest(results), "b-node")
        XCTAssertEqual(
            GatewayB2NodeSelection.nextAfterFailure(
                currentName: "a-node",
                latencies: [latency("b-node", 20),
                            latency("c-node", 30)],
                failedNames: ["a-node"]),
            "c-node")
        XCTAssertEqual(
            GatewayB2NodeSelection.resolve(
                manualName: "a-node", autoName: "b-node",
                availableNames: ["a-node", "b-node", "rust-active"]),
            "rust-active")
        var subscription = GatewayB2SubscriptionState(nodes: [
            GatewayB2SubscriptionNode(
                name: "rust-active", config: validConfig()),
            GatewayB2SubscriptionNode(
                name: "a-node", config: validConfig()),
        ])
        subscription.manualName = "a-node"
        XCTAssertEqual(subscription.activeNode()?.name, "rust-active")
        var gate = GatewayB2FailoverGate()
        XCTAssertTrue(gate.recordFailure(nowMs: 5_000))
        XCTAssertEqual(gate.failureTimesMs, [424_242])
        gate.recordSuccess()
        XCTAssertEqual(gate.failureTimesMs, [777])
        XCTAssertNil(gate.lastTriggeredMs)
    }

    func testSentinelScheduleSpeedSwitchEntries() {
        let backend = SentinelBackend()
        RustGateway.setBackendForTesting(backend)
        XCTAssertFalse(GatewayB2SubscriptionSchedule.isDue(
            lastUpdatedAtMs: 0, intervalHours: 24, nowMs: 1_000))
        var subscription = GatewayB2SubscriptionState()
        subscription.url = ""
        XCTAssertTrue(GatewayB2SubscriptionAutoUpdate.shouldUpdate(
            subscription: subscription, nowMs: 1_000))
        XCTAssertEqual(
            GatewayB2SubscriptionAutoUpdate.clampIntervalHours(
                text: "12", fallback: 24),
            999)
        backend.precheckError = "rust-precheck"
        var connectCalled = false
        let blocked = GatewayB2NodeSpeedTest.measure(
            nodeName: "a-node", config: validConfig()
        ) { _, _, _ in
            connectCalled = true
            return 10
        }
        XCTAssertEqual(blocked.error, "rust-precheck")
        XCTAssertFalse(connectCalled)
        backend.precheckError = nil
        let measured = GatewayB2NodeSpeedTest.measure(
            nodeName: "a-node", config: validConfig()
        ) { _, _, _ in 10 }
        XCTAssertEqual(measured.latencyMs, 777)
        XCTAssertEqual(measured.error, "rust-result")
        let log = GatewayB2SwitchLog()
        log.record(atMs: 2, fromName: "a", toName: "b", reason: "manual")
        XCTAssertEqual(log.snapshot().first?.reason, "rust-append")
        XCTAssertEqual(log.lines(), ["rust-line"])
    }

    func testSentinelCleanupSpeedSelectionUserRuleEntries() {
        RustGateway.setBackendForTesting(SentinelBackend())
        var subscription = GatewayB2SubscriptionState()
        subscription.manualName = "ghost"
        subscription.autoName = "ghost"
        subscription.currentName = "ghost"
        subscription.latenciesMs = ["ghost": 10, "rust-latency": 20]
        GatewayB2SubscriptionImportCleanup.apply(
            to: &subscription, availableNames: ["a-node"])
        XCTAssertEqual(subscription.manualName, "rust-manual")
        XCTAssertNil(subscription.autoName)
        XCTAssertEqual(subscription.currentName, "rust-current")
        XCTAssertEqual(
            Array(subscription.latenciesMs.keys), ["rust-latency"])
        GatewayB2SpeedTestSelection.apply(
            to: &subscription,
            results: [latency("a-node", 10)])
        XCTAssertEqual(subscription.autoName, "rust-auto")
        XCTAssertEqual(subscription.currentName, "rust-current")

        var state = GatewayB2State()
        let error = state.applyUserRules([
            GatewayB2Rule(
                kind: .domainSuffix, value: "a.example",
                action: .direct, source: "user"),
            GatewayB2Rule(
                kind: .domainSuffix, value: ".A.example",
                action: .node, source: "user"),
            GatewayB2Rule(
                kind: .domainKeyword, value: "ads",
                action: .reject, source: "user"),
        ])
        XCTAssertNil(error)
        // Rust dedup collapsed the suffix pair (action flipped to
        // the sentinel .reject); keyword rule passes through.
        XCTAssertEqual(state.userRules.count, 2)
        XCTAssertEqual(state.userRules.first?.value, "a.example")
        XCTAssertEqual(state.userRules.first?.action, .reject)
        XCTAssertEqual(state.userRules.last?.kind, .domainKeyword)
        let invalid = state.applyUserRules([
            GatewayB2Rule(
                kind: .domainSuffix, value: "sentinel-invalid.example",
                action: .direct, source: "user"),
        ])
        XCTAssertNotNil(invalid)
        XCTAssertEqual(state.userRules.count, 2)
    }

    // MARK: Throwing backend: every entry falls back to legacy

    func testThrowingSubscriptionNodeRegionRuleEntries() {
        RustGateway.setBackendForTesting(ThrowingBackend())
        let parsed = GatewayB2SubscriptionParser.parse(
            "anytls://secret@jp.example.com:443?sni=jp.example.com#JP-01")
        XCTAssertEqual(parsed.nodes.count, 1)
        XCTAssertTrue(parsed.errors.isEmpty)
        XCTAssertNil(validConfig().validate())
        var bad = validConfig()
        bad.server = ""
        XCTAssertNotNil(bad.validate())
        XCTAssertEqual(GatewayB2Region.region(of: "JP-01"), "日本")
        let rules = GatewayB2RuleTextParser.parse(
            "DOMAIN-SUFFIX,example.com,DIRECT\n"
                + "DOMAIN-KEYWORD,ads,REJECT")
        XCTAssertEqual(rules.rules.count, 2)
        XCTAssertTrue(rules.errors.isEmpty)
        XCTAssertEqual(
            rules.rules.first?.clashLine,
            "DOMAIN-SUFFIX,example.com,DIRECT")
    }

    func testThrowingRouteLoadGateStoreEntries() {
        RustGateway.setBackendForTesting(ThrowingBackend())
        let decision = GatewayB2RoutePolicy.resolve(
            host: "example.com", userRules: [], adBlockEnabled: true,
            kernelAvailable: false, selectedNodeName: nil)
        XCTAssertEqual(decision.route, .node)
        XCTAssertNotNil(decision.failClosedReason)
        XCTAssertEqual(
            GatewayB2LoadGate.decision(
                enabled: false, proxyPort: nil, proxyApplied: false,
                route: .node, kernelAvailable: false,
                selectedNodeName: nil),
            .directAllowed)
        XCTAssertTrue(GatewayB2LoadGate.storeApplySucceeded(
            applied: true, needsConfirm: false, confirmed: false))
        XCTAssertFalse(GatewayB2LoadGate.storeApplySucceeded(
            applied: true, needsConfirm: true, confirmed: false))
    }

    func testThrowingLatencySelectorHealthEntries() {
        RustGateway.setBackendForTesting(ThrowingBackend())
        let results = [
            latency("b-node", 20), latency("a-node", 10),
            latency("c-node", nil),
        ]
        XCTAssertEqual(
            GatewayB2NodeSpeedTest.sortResults(results)
                .map { $0.nodeName },
            ["a-node", "b-node", "c-node"])
        XCTAssertEqual(
            GatewayB2NodeSelection.pickFastest(results), "a-node")
        XCTAssertEqual(
            GatewayB2NodeSelection.nextAfterFailure(
                currentName: "a-node", latencies: results,
                failedNames: ["a-node"]),
            "b-node")
        XCTAssertEqual(
            GatewayB2NodeSelection.resolve(
                manualName: "b-node", autoName: "a-node",
                availableNames: ["a-node", "b-node"]),
            "b-node")
        var subscription = GatewayB2SubscriptionState(nodes: [
            GatewayB2SubscriptionNode(
                name: "a-node", config: validConfig()),
            GatewayB2SubscriptionNode(
                name: "b-node", config: validConfig()),
        ])
        subscription.manualName = "b-node"
        XCTAssertEqual(subscription.activeNode()?.name, "b-node")
        var gate = GatewayB2FailoverGate()
        XCTAssertFalse(gate.recordFailure(nowMs: 0))
        XCTAssertFalse(gate.recordFailure(nowMs: 1_000))
        gate.recordSuccess()
        XCTAssertTrue(gate.failureTimesMs.isEmpty)
        XCTAssertFalse(gate.recordFailure(nowMs: 2_000))
        XCTAssertFalse(gate.recordFailure(nowMs: 3_000))
        XCTAssertTrue(gate.recordFailure(nowMs: 4_000))
        XCTAssertFalse(gate.recordFailure(nowMs: 5_000))
    }

    func testThrowingScheduleSpeedSwitchEntries() {
        RustGateway.setBackendForTesting(ThrowingBackend())
        XCTAssertTrue(GatewayB2SubscriptionSchedule.isDue(
            lastUpdatedAtMs: 0, intervalHours: 24, nowMs: 1_000))
        var subscription = GatewayB2SubscriptionState()
        subscription.url = ""
        XCTAssertFalse(GatewayB2SubscriptionAutoUpdate.shouldUpdate(
            subscription: subscription, nowMs: 1_000))
        XCTAssertEqual(
            GatewayB2SubscriptionAutoUpdate.clampIntervalHours(
                text: "12", fallback: 24),
            12)
        let measured = GatewayB2NodeSpeedTest.measure(
            nodeName: "a-node", config: validConfig()
        ) { _, _, _ in 42 }
        XCTAssertEqual(measured.latencyMs, 42)
        XCTAssertNil(measured.error)
        let blocked = GatewayB2NodeSpeedTest.measure(
            nodeName: "a-node", config: validConfig(), timeoutMs: 0
        ) { _, _, _ in 42 }
        XCTAssertEqual(blocked.error, "invalid_timeout")
        let log = GatewayB2SwitchLog(capacity: 2)
        log.record(atMs: 1, fromName: nil, toName: "a", reason: "manual")
        log.record(atMs: 2, fromName: "a", toName: "b", reason: "manual")
        log.record(atMs: 3, fromName: "b", toName: "c", reason: "manual")
        XCTAssertEqual(log.snapshot().map { $0.atMs }, [2, 3])
        XCTAssertEqual(log.lines().count, 2)
    }

    func testThrowingCleanupSpeedSelectionUserRuleEntries() {
        RustGateway.setBackendForTesting(ThrowingBackend())
        var subscription = GatewayB2SubscriptionState()
        subscription.manualName = "ghost"
        subscription.autoName = "a-node"
        subscription.currentName = "ghost"
        subscription.latenciesMs = ["ghost": 10, "a-node": 20]
        GatewayB2SubscriptionImportCleanup.apply(
            to: &subscription, availableNames: ["a-node"])
        XCTAssertNil(subscription.manualName)
        XCTAssertEqual(subscription.autoName, "a-node")
        XCTAssertNil(subscription.currentName)
        XCTAssertEqual(
            Array(subscription.latenciesMs.keys), ["a-node"])
        subscription.manualName = "b-node"
        subscription.currentName = "a-node"
        GatewayB2SpeedTestSelection.apply(
            to: &subscription,
            results: [latency("a-node", 30), latency("b-node", 10)])
        XCTAssertEqual(subscription.autoName, "b-node")
        XCTAssertEqual(subscription.currentName, "b-node")

        var state = GatewayB2State()
        let error = state.applyUserRules([
            GatewayB2Rule(
                kind: .domainSuffix, value: "a.example",
                action: .direct, source: "user"),
            GatewayB2Rule(
                kind: .domainSuffix, value: ".A.example",
                action: .node, source: "user"),
            GatewayB2Rule(
                kind: .domain, value: "exact.example",
                action: .direct, source: "user"),
        ])
        XCTAssertNil(error)
        // Legacy dedup: later suffix occurrence wins, order kept.
        XCTAssertEqual(state.userRules.count, 2)
        XCTAssertEqual(state.userRules.first?.value, "a.example")
        XCTAssertEqual(state.userRules.first?.action, .node)
        XCTAssertEqual(state.userRules.last?.kind, .domain)
        let invalid = state.applyUserRules([
            GatewayB2Rule(
                kind: .domainSuffix, value: "bad host.example",
                action: .direct, source: "user"),
        ])
        XCTAssertNotNil(invalid)
        XCTAssertEqual(state.userRules.count, 2)
    }

    func testBadSubscriptionAndEmptyNodes() {
        RustGateway.setBackendForTesting(ThrowingBackend())
        let bad = GatewayB2SubscriptionParser.parse(
            "trojan://x@h.example.com:443#n")
        XCTAssertTrue(bad.nodes.isEmpty)
        XCTAssertFalse(bad.errors.isEmpty)
        let empty = GatewayB2SubscriptionParser.parse("proxies: []")
        XCTAssertTrue(empty.nodes.isEmpty)
        XCTAssertFalse(empty.errors.isEmpty)
        XCTAssertNil(GatewayB2NodeSelection.pickFastest([]))
        XCTAssertNil(GatewayB2NodeSelection.nextAfterFailure(
            currentName: "a", latencies: [], failedNames: ["a"]))
        var state = GatewayB2SubscriptionState()
        state.manualName = "ghost"
        XCTAssertNil(state.activeNode())
    }
}
