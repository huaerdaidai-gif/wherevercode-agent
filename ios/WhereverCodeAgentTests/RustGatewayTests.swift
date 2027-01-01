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

    private final class SentinelBackend: ThrowingBackend {
        override func region(of name: String) throws -> String {
            "Rust地区"
        }
        override func parseSubscription(
            _ text: String
        ) throws -> GatewayB2SubscriptionParseResult {
            GatewayB2SubscriptionParseResult(
                nodes: [], errors: ["rust-sentinel"])
        }
        override func coreGroupApply(
            groupName: String, nodes: [RustGatewayCoreNode],
            strategy: RustGatewaySelectorStrategy, maxLatencyMs: UInt32,
            health: [RustGatewayCoreHealth], rrCursor: UInt32,
            lastSelected: UInt32?,
            operation: RustGatewayCoreGroupOperation,
            operationIndex: UInt32?
        ) throws -> RustGatewayCoreGroupResult {
            RustGatewayCoreGroupResult(
                selectedIndex: 1, health: health, rrCursor: rrCursor,
                lastSelected: 1, validationError: nil)
        }
    }

    func testRustFirstRouting() {
        RustGateway.setBackendForTesting(SentinelBackend())
        XCTAssertEqual(GatewayB2Region.region(of: "JP-01"), "Rust地区")
        XCTAssertEqual(
            GatewayB2SubscriptionParser.parse("anything").errors,
            ["rust-sentinel"])
        let group = RustGateway.coreGroupApply(
            groupName: "g",
            nodes: [
                RustGatewayCoreNode(name: "a", latencyMs: 10),
                RustGatewayCoreNode(name: "b", latencyMs: 20),
            ],
            strategy: .ordered, maxLatencyMs: 500,
            health: [
                RustGatewayCoreHealth(
                    consecutiveFailures: 3, failureThreshold: 3),
                RustGatewayCoreHealth(
                    consecutiveFailures: 0, failureThreshold: 3),
            ],
            rrCursor: 0, lastSelected: 0, operation: .failover,
            operationIndex: nil)
        XCTAssertEqual(group?.selectedIndex, 1)
    }

    func testBindingFailureFallsBackToLegacy() {
        RustGateway.setBackendForTesting(ThrowingBackend())
        XCTAssertEqual(GatewayB2Region.region(of: "JP-01"), "日本")
        let parsed = GatewayB2SubscriptionParser.parse(
            "anytls://secret@jp.example.com:443?sni=jp.example.com#JP-01")
        XCTAssertEqual(parsed.nodes.count, 1)
        XCTAssertTrue(parsed.errors.isEmpty)
        let decision = GatewayB2RoutePolicy.resolve(
            host: "example.com", userRules: [], adBlockEnabled: true,
            kernelAvailable: false, selectedNodeName: nil)
        XCTAssertEqual(decision.route, .node)
        XCTAssertNotNil(decision.failClosedReason)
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

    func testHealthFailureGate() {
        RustGateway.setBackendForTesting(ThrowingBackend())
        var gate = GatewayB2FailoverGate()
        XCTAssertFalse(gate.recordFailure(nowMs: 0))
        XCTAssertFalse(gate.recordFailure(nowMs: 1_000))
        gate.recordSuccess()
        XCTAssertFalse(gate.recordFailure(nowMs: 2_000))
        XCTAssertFalse(gate.recordFailure(nowMs: 3_000))
        XCTAssertTrue(gate.recordFailure(nowMs: 4_000))
        XCTAssertFalse(gate.recordFailure(nowMs: 5_000))
    }
}
