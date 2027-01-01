import Foundation

/// Rust `wc-gateway` whole-block backend behind the iOS gateway.
///
/// New/old coexistence contract: every pure gateway judgment
/// (subscription parsing, node validation/region, rule engine and
/// text import, route/load-gate fail-closed, latency selection,
/// failover health gate, subscription scheduling, switch log,
/// import cleanup, core group selection/health) is tried on the
/// Rust core first via `wc-bindings`/XCFramework; any binding
/// failure — bindings not linked (SPM pure-logic build), handle
/// failure, invalid-argument caps — returns `nil` from the facade
/// and the caller runs the legacy Swift judgment unchanged.
/// Ordinary bad input (bad subscription, empty nodes, health
/// failure) is a structured Rust result, not a binding failure, so
/// it never silently re-decides on the legacy path. Network,
/// Keychain, kernel and UI I/O stay in Swift.
public protocol RustGatewayBackend: AnyObject {
    func parseSubscription(_ text: String) throws -> GatewayB2SubscriptionParseResult
    func validateNode(_ config: GatewayB2NodeConfig) throws -> String?
    func region(of name: String) throws -> String
    func parseRuleText(_ text: String) throws -> GatewayB2RuleTextParser.Result
    func ruleClashLine(_ rule: GatewayB2Rule) throws -> String
    func routeResolve(
        host: String, userRules: [GatewayB2Rule], adBlockEnabled: Bool,
        kernelAvailable: Bool, selectedNodeName: String?
    ) throws -> GatewayB2RouteDecision
    func loadGateDecision(
        enabled: Bool, proxyPort: UInt16?, proxyApplied: Bool,
        route: GatewayB2Route, kernelAvailable: Bool,
        selectedNodeName: String?
    ) throws -> GatewayB2LoadGate.Decision
    func storeApplySucceeded(
        applied: Bool, needsConfirm: Bool, confirmed: Bool
    ) throws -> Bool
    func sortLatencies(
        _ latencies: [GatewayB2NodeLatency]
    ) throws -> [GatewayB2NodeLatency]
    func pickFastest(_ latencies: [GatewayB2NodeLatency]) throws -> String?
    func nextAfterFailure(
        currentName: String?, latencies: [GatewayB2NodeLatency],
        failedNames: [String]
    ) throws -> String?
    func activeNodeName(
        currentName: String?, manualName: String?, autoName: String?,
        availableNames: [String]
    ) throws -> String?
    func failoverRecordFailure(
        gate: RustGatewayFailoverState, nowMs: Int64
    ) throws -> RustGatewayFailoverOutcome
    func failoverRecordSuccess(
        gate: RustGatewayFailoverState
    ) throws -> RustGatewayFailoverState
    func subscriptionShouldUpdate(
        url: String, lastUpdatedAtMs: Int64, intervalHours: Int,
        nowMs: Int64
    ) throws -> Bool
    func subscriptionIsDue(
        lastUpdatedAtMs: Int64, intervalHours: Int, nowMs: Int64
    ) throws -> Bool
    func clampIntervalHours(text: String, fallback: Int) throws -> Int
    func speedTestPrecheck(
        server: String, port: Int, timeoutMs: Int
    ) throws -> String?
    func speedTestResult(
        nodeName: String, latencyMs: Int64?, error: String?
    ) throws -> GatewayB2NodeLatency
    func switchLogAppend(
        records: [GatewayB2SwitchRecord], record: GatewayB2SwitchRecord,
        capacity: Int
    ) throws -> [GatewayB2SwitchRecord]
    func switchLogLines(
        records: [GatewayB2SwitchRecord]
    ) throws -> [String]
    func subscriptionCleanup(
        manualName: String?, autoName: String?, currentName: String?,
        latencyNames: [String], availableNames: [String]
    ) throws -> RustGatewaySubscriptionCleanup
    func speedSelection(
        manualName: String?, currentName: String?,
        latencies: [GatewayB2NodeLatency]
    ) throws -> RustGatewaySpeedSelection
    func coreGroupApply(
        groupName: String, nodes: [RustGatewayCoreNode],
        strategy: RustGatewaySelectorStrategy, maxLatencyMs: UInt32,
        health: [RustGatewayCoreHealth], rrCursor: UInt32,
        lastSelected: UInt32?, operation: RustGatewayCoreGroupOperation,
        operationIndex: UInt32?
    ) throws -> RustGatewayCoreGroupResult
    func validateUserRules(
        _ rules: [(suffix: String, action: GatewayB2RuleAction)]
    ) throws -> String?
    func dedupUserRules(
        _ rules: [(suffix: String, action: GatewayB2RuleAction)]
    ) throws -> [(suffix: String, action: GatewayB2RuleAction)]
}

public struct RustGatewayFailoverState: Equatable, Sendable {
    public var threshold: Int
    public var windowMs: Int64
    public var cooldownMs: Int64
    public var failureTimesMs: [Int64]
    public var lastTriggeredMs: Int64?
    public init(
        threshold: Int, windowMs: Int64, cooldownMs: Int64,
        failureTimesMs: [Int64], lastTriggeredMs: Int64?
    ) {
        self.threshold = threshold
        self.windowMs = windowMs
        self.cooldownMs = cooldownMs
        self.failureTimesMs = failureTimesMs
        self.lastTriggeredMs = lastTriggeredMs
    }
}

public struct RustGatewayFailoverOutcome: Equatable, Sendable {
    public var gate: RustGatewayFailoverState
    public var shouldFailover: Bool
    public init(gate: RustGatewayFailoverState, shouldFailover: Bool) {
        self.gate = gate
        self.shouldFailover = shouldFailover
    }
}

public struct RustGatewaySubscriptionCleanup: Equatable, Sendable {
    public var manualName: String?
    public var autoName: String?
    public var currentName: String?
    public var latencyNames: [String]
    public init(
        manualName: String?, autoName: String?, currentName: String?,
        latencyNames: [String]
    ) {
        self.manualName = manualName
        self.autoName = autoName
        self.currentName = currentName
        self.latencyNames = latencyNames
    }
}

public struct RustGatewaySpeedSelection: Equatable, Sendable {
    public var autoName: String?
    public var currentName: String?
    public init(autoName: String?, currentName: String?) {
        self.autoName = autoName
        self.currentName = currentName
    }
}

public enum RustGatewaySelectorStrategy: Equatable, Sendable {
    case ordered
    case lowestLatency
    case roundRobin
}

public enum RustGatewayCoreGroupOperation: Equatable, Sendable {
    case select
    case failover
    case markSuccess
    case markFailure
    case validateOnly
}

public struct RustGatewayCoreNode: Equatable, Sendable {
    public var name: String
    public var latencyMs: UInt32?
    public init(name: String, latencyMs: UInt32?) {
        self.name = name
        self.latencyMs = latencyMs
    }
}

public struct RustGatewayCoreHealth: Equatable, Sendable {
    public var consecutiveFailures: UInt32
    public var failureThreshold: UInt32
    public init(consecutiveFailures: UInt32, failureThreshold: UInt32) {
        self.consecutiveFailures = consecutiveFailures
        self.failureThreshold = failureThreshold
    }
}

public struct RustGatewayCoreGroupResult: Equatable, Sendable {
    public var selectedIndex: UInt32?
    public var health: [RustGatewayCoreHealth]
    public var rrCursor: UInt32
    public var lastSelected: UInt32?
    public var validationError: String?
    public init(
        selectedIndex: UInt32?, health: [RustGatewayCoreHealth],
        rrCursor: UInt32, lastSelected: UInt32?,
        validationError: String?
    ) {
        self.selectedIndex = selectedIndex
        self.health = health
        self.rrCursor = rrCursor
        self.lastSelected = lastSelected
        self.validationError = validationError
    }
}

public enum RustGatewayError: Error, Equatable {
    case unavailable
}

/// Facade: `nil` means "Rust unavailable, run legacy Swift".
/// Double optionals distinguish a Rust `nil` verdict (valid node,
/// no fastest node) from unavailability.
public enum RustGateway {
    private static let lock = NSLock()
    private static var overrideBackend: RustGatewayBackend?
    private static var cachedBackend: RustGatewayBackend?
    private static var cacheResolved = false

    /// Test seam: inject a fake/throwing backend to pin fallback.
    public static func setBackendForTesting(_ backend: RustGatewayBackend?) {
        lock.lock()
        defer { lock.unlock() }
        overrideBackend = backend
    }

    private static func backend() -> RustGatewayBackend? {
        lock.lock()
        defer { lock.unlock() }
        if let overrideBackend { return overrideBackend }
        if !cacheResolved {
            cacheResolved = true
            cachedBackend = RustGatewayNativeBackend.makeDefault()
        }
        return cachedBackend
    }

    private static func attempt<T>(
        _ body: (RustGatewayBackend) throws -> T
    ) -> T? {
        guard let backend = backend() else { return nil }
        return try? body(backend)
    }

    public static func parseSubscription(
        _ text: String
    ) -> GatewayB2SubscriptionParseResult? {
        attempt { try $0.parseSubscription(text) }
    }

    public static func validateNode(
        _ config: GatewayB2NodeConfig
    ) -> String?? {
        attempt { try $0.validateNode(config) }
    }

    public static func region(of name: String) -> String? {
        attempt { try $0.region(of: name) }
    }

    public static func parseRuleText(
        _ text: String
    ) -> GatewayB2RuleTextParser.Result? {
        attempt { try $0.parseRuleText(text) }
    }

    public static func ruleClashLine(_ rule: GatewayB2Rule) -> String? {
        attempt { try $0.ruleClashLine(rule) }
    }

    public static func routeResolve(
        host: String, userRules: [GatewayB2Rule], adBlockEnabled: Bool,
        kernelAvailable: Bool, selectedNodeName: String?
    ) -> GatewayB2RouteDecision? {
        attempt {
            try $0.routeResolve(
                host: host, userRules: userRules,
                adBlockEnabled: adBlockEnabled,
                kernelAvailable: kernelAvailable,
                selectedNodeName: selectedNodeName)
        }
    }

    public static func loadGateDecision(
        enabled: Bool, proxyPort: UInt16?, proxyApplied: Bool,
        route: GatewayB2Route, kernelAvailable: Bool,
        selectedNodeName: String?
    ) -> GatewayB2LoadGate.Decision? {
        attempt {
            try $0.loadGateDecision(
                enabled: enabled, proxyPort: proxyPort,
                proxyApplied: proxyApplied, route: route,
                kernelAvailable: kernelAvailable,
                selectedNodeName: selectedNodeName)
        }
    }

    public static func storeApplySucceeded(
        applied: Bool, needsConfirm: Bool, confirmed: Bool
    ) -> Bool? {
        attempt {
            try $0.storeApplySucceeded(
                applied: applied, needsConfirm: needsConfirm,
                confirmed: confirmed)
        }
    }

    public static func sortLatencies(
        _ latencies: [GatewayB2NodeLatency]
    ) -> [GatewayB2NodeLatency]? {
        attempt { try $0.sortLatencies(latencies) }
    }

    public static func pickFastest(
        _ latencies: [GatewayB2NodeLatency]
    ) -> String?? {
        attempt { try $0.pickFastest(latencies) }
    }

    public static func nextAfterFailure(
        currentName: String?, latencies: [GatewayB2NodeLatency],
        failedNames: [String]
    ) -> String?? {
        attempt {
            try $0.nextAfterFailure(
                currentName: currentName, latencies: latencies,
                failedNames: failedNames)
        }
    }

    public static func activeNodeName(
        currentName: String?, manualName: String?, autoName: String?,
        availableNames: [String]
    ) -> String?? {
        attempt {
            try $0.activeNodeName(
                currentName: currentName, manualName: manualName,
                autoName: autoName, availableNames: availableNames)
        }
    }

    public static func failoverRecordFailure(
        gate: RustGatewayFailoverState, nowMs: Int64
    ) -> RustGatewayFailoverOutcome? {
        attempt { try $0.failoverRecordFailure(gate: gate, nowMs: nowMs) }
    }

    public static func failoverRecordSuccess(
        gate: RustGatewayFailoverState
    ) -> RustGatewayFailoverState? {
        attempt { try $0.failoverRecordSuccess(gate: gate) }
    }

    public static func subscriptionShouldUpdate(
        url: String, lastUpdatedAtMs: Int64, intervalHours: Int,
        nowMs: Int64
    ) -> Bool? {
        attempt {
            try $0.subscriptionShouldUpdate(
                url: url, lastUpdatedAtMs: lastUpdatedAtMs,
                intervalHours: intervalHours, nowMs: nowMs)
        }
    }

    public static func subscriptionIsDue(
        lastUpdatedAtMs: Int64, intervalHours: Int, nowMs: Int64
    ) -> Bool? {
        attempt {
            try $0.subscriptionIsDue(
                lastUpdatedAtMs: lastUpdatedAtMs,
                intervalHours: intervalHours, nowMs: nowMs)
        }
    }

    public static func clampIntervalHours(
        text: String, fallback: Int
    ) -> Int? {
        attempt { try $0.clampIntervalHours(text: text, fallback: fallback) }
    }

    public static func speedTestPrecheck(
        server: String, port: Int, timeoutMs: Int
    ) -> String?? {
        attempt {
            try $0.speedTestPrecheck(
                server: server, port: port, timeoutMs: timeoutMs)
        }
    }

    public static func speedTestResult(
        nodeName: String, latencyMs: Int64?, error: String?
    ) -> GatewayB2NodeLatency? {
        attempt {
            try $0.speedTestResult(
                nodeName: nodeName, latencyMs: latencyMs, error: error)
        }
    }

    public static func switchLogAppend(
        records: [GatewayB2SwitchRecord], record: GatewayB2SwitchRecord,
        capacity: Int
    ) -> [GatewayB2SwitchRecord]? {
        attempt {
            try $0.switchLogAppend(
                records: records, record: record, capacity: capacity)
        }
    }

    public static func switchLogLines(
        records: [GatewayB2SwitchRecord]
    ) -> [String]? {
        attempt { try $0.switchLogLines(records: records) }
    }

    public static func subscriptionCleanup(
        manualName: String?, autoName: String?, currentName: String?,
        latencyNames: [String], availableNames: [String]
    ) -> RustGatewaySubscriptionCleanup? {
        attempt {
            try $0.subscriptionCleanup(
                manualName: manualName, autoName: autoName,
                currentName: currentName, latencyNames: latencyNames,
                availableNames: availableNames)
        }
    }

    public static func speedSelection(
        manualName: String?, currentName: String?,
        latencies: [GatewayB2NodeLatency]
    ) -> RustGatewaySpeedSelection? {
        attempt {
            try $0.speedSelection(
                manualName: manualName, currentName: currentName,
                latencies: latencies)
        }
    }

    public static func coreGroupApply(
        groupName: String, nodes: [RustGatewayCoreNode],
        strategy: RustGatewaySelectorStrategy, maxLatencyMs: UInt32,
        health: [RustGatewayCoreHealth], rrCursor: UInt32,
        lastSelected: UInt32?, operation: RustGatewayCoreGroupOperation,
        operationIndex: UInt32?
    ) -> RustGatewayCoreGroupResult? {
        attempt {
            try $0.coreGroupApply(
                groupName: groupName, nodes: nodes, strategy: strategy,
                maxLatencyMs: maxLatencyMs, health: health,
                rrCursor: rrCursor, lastSelected: lastSelected,
                operation: operation, operationIndex: operationIndex)
        }
    }

    /// Double optional: outer `nil` = Rust unavailable (legacy
    /// fallback), inner `nil` = Rust verdict "valid".
    public static func validateUserRules(
        _ rules: [(suffix: String, action: GatewayB2RuleAction)]
    ) -> String?? {
        attempt { try $0.validateUserRules(rules) }
    }

    public static func dedupUserRules(
        _ rules: [(suffix: String, action: GatewayB2RuleAction)]
    ) -> [(suffix: String, action: GatewayB2RuleAction)]? {
        attempt { try $0.dedupUserRules(rules) }
    }
}

#if canImport(WhereverCodeBindingsFFI)
/// Real backend over the generated UniFFI bindings. The generated
/// `WhereverCodeBindings.swift` is compiled into the app target, so
/// `CoreHandle` and the `GatewayIos*` records live in this module;
/// the FFI modulemap gate keeps the SPM pure-logic build (no
/// generated bindings) on the legacy Swift path.
public final class RustGatewayNativeBackend: RustGatewayBackend {
    private let handle: CoreHandle

    public init() throws {
        handle = try CoreHandle()
    }

    public static func makeDefault() -> RustGatewayBackend? {
        try? RustGatewayNativeBackend()
    }

    private func ffiConfig(
        _ config: GatewayB2NodeConfig
    ) -> GatewayIosNodeConfig {
        GatewayIosNodeConfig(
            server: config.server, port: Int64(config.port),
            uuid: config.uuid, realityPublicKey: config.realityPublicKey,
            shortId: config.shortId, sni: config.sni, flow: config.flow,
            coreSocksPort: Int64(config.coreSocksPort),
            nodeType: config.type == .anyTLS ? .anyTls : .vlessReality,
            password: config.password, tlsVerify: config.tlsVerify)
    }

    private func swiftConfig(
        _ config: GatewayIosNodeConfig
    ) -> GatewayB2NodeConfig {
        GatewayB2NodeConfig(
            server: config.server, port: Int(config.port),
            uuid: config.uuid, realityPublicKey: config.realityPublicKey,
            shortId: config.shortId, sni: config.sni, flow: config.flow,
            coreSocksPort: Int(config.coreSocksPort),
            type: config.nodeType == .anyTls ? .anyTLS : .vlessReality,
            password: config.password, tlsVerify: config.tlsVerify)
    }

    private func ffiRule(_ rule: GatewayB2Rule) -> GatewayIosRule {
        let kind: GatewayIosRuleKind
        switch rule.kind {
        case .domain: kind = .domain
        case .domainSuffix: kind = .domainSuffix
        case .domainKeyword: kind = .domainKeyword
        case .ipCIDR: kind = .ipCidr
        }
        let action: GatewayAction
        switch rule.action {
        case .direct: action = .direct
        case .node: action = .node
        case .reject: action = .reject
        }
        return GatewayIosRule(
            kind: kind, value: rule.value, action: action,
            source: rule.source)
    }

    private func swiftRule(_ rule: GatewayIosRule) -> GatewayB2Rule {
        let kind: GatewayB2RuleKind
        switch rule.kind {
        case .domain: kind = .domain
        case .domainSuffix: kind = .domainSuffix
        case .domainKeyword: kind = .domainKeyword
        case .ipCidr: kind = .ipCIDR
        }
        let action: GatewayB2RuleAction
        switch rule.action {
        case .direct: action = .direct
        case .node: action = .node
        case .reject: action = .reject
        }
        return GatewayB2Rule(
            kind: kind, value: rule.value, action: action,
            source: rule.source)
    }

    private func ffiLatency(
        _ latency: GatewayB2NodeLatency
    ) -> GatewayIosNodeLatency {
        GatewayIosNodeLatency(
            nodeName: latency.nodeName, latencyMs: latency.latencyMs,
            error: latency.error)
    }

    private func swiftLatency(
        _ latency: GatewayIosNodeLatency
    ) -> GatewayB2NodeLatency {
        GatewayB2NodeLatency(
            nodeName: latency.nodeName, latencyMs: latency.latencyMs,
            error: latency.error)
    }

    private func ffiGate(
        _ gate: RustGatewayFailoverState
    ) -> GatewayIosFailoverGate {
        GatewayIosFailoverGate(
            threshold: Int64(gate.threshold), windowMs: gate.windowMs,
            cooldownMs: gate.cooldownMs,
            failureTimesMs: gate.failureTimesMs,
            lastTriggeredMs: gate.lastTriggeredMs)
    }

    private func swiftGate(
        _ gate: GatewayIosFailoverGate
    ) -> RustGatewayFailoverState {
        RustGatewayFailoverState(
            threshold: Int(gate.threshold), windowMs: gate.windowMs,
            cooldownMs: gate.cooldownMs,
            failureTimesMs: gate.failureTimesMs,
            lastTriggeredMs: gate.lastTriggeredMs)
    }

    public func parseSubscription(
        _ text: String
    ) throws -> GatewayB2SubscriptionParseResult {
        let result = try handle.gatewayIosParseSubscription(text: text)
        return GatewayB2SubscriptionParseResult(
            nodes: result.nodes.map {
                GatewayB2SubscriptionNode(
                    name: $0.name, config: swiftConfig($0.config))
            },
            errors: result.errors)
    }

    public func validateNode(
        _ config: GatewayB2NodeConfig
    ) throws -> String? {
        try handle.gatewayIosValidateNode(config: ffiConfig(config))
    }

    public func region(of name: String) throws -> String {
        try handle.gatewayIosRegion(name: name)
    }

    public func parseRuleText(
        _ text: String
    ) throws -> GatewayB2RuleTextParser.Result {
        let result = try handle.gatewayIosParseRuleText(text: text)
        return GatewayB2RuleTextParser.Result(
            rules: result.rules.map(swiftRule), errors: result.errors)
    }

    public func ruleClashLine(_ rule: GatewayB2Rule) throws -> String {
        try handle.gatewayIosRuleClashLine(rule: ffiRule(rule))
    }

    public func routeResolve(
        host: String, userRules: [GatewayB2Rule], adBlockEnabled: Bool,
        kernelAvailable: Bool, selectedNodeName: String?
    ) throws -> GatewayB2RouteDecision {
        let decision = try handle.gatewayIosRouteResolve(
            host: host, userRules: userRules.map(ffiRule),
            adBlockEnabled: adBlockEnabled,
            kernelAvailable: kernelAvailable,
            selectedNodeName: selectedNodeName)
        let route: GatewayB2Route
        switch decision.route {
        case .bypass: route = .bypass
        case .direct: route = .direct
        case .node: route = .node
        case .reject: route = .reject
        }
        return GatewayB2RouteDecision(
            route: route,
            hitRule: decision.hitRule.map(swiftRule),
            failClosedReason: decision.failClosedReason)
    }

    public func loadGateDecision(
        enabled: Bool, proxyPort: UInt16?, proxyApplied: Bool,
        route: GatewayB2Route, kernelAvailable: Bool,
        selectedNodeName: String?
    ) throws -> GatewayB2LoadGate.Decision {
        let ffiRoute: GatewayIosRoute
        switch route {
        case .bypass: ffiRoute = .bypass
        case .direct: ffiRoute = .direct
        case .node: ffiRoute = .node
        case .reject: ffiRoute = .reject
        }
        let decision = try handle.gatewayIosLoadGate(
            enabled: enabled, proxyPort: proxyPort,
            proxyApplied: proxyApplied, route: ffiRoute,
            kernelAvailable: kernelAvailable,
            selectedNodeName: selectedNodeName)
        switch decision.kind {
        case .directAllowed:
            return .directAllowed
        case .viaProxy:
            guard let port = decision.port else {
                throw RustGatewayError.unavailable
            }
            return .viaProxy(port: port)
        case .failClosed:
            return .failClosed(
                reason: decision.reason ?? "fail-closed")
        }
    }

    public func storeApplySucceeded(
        applied: Bool, needsConfirm: Bool, confirmed: Bool
    ) throws -> Bool {
        try handle.gatewayIosStoreApplySucceeded(
            applied: applied, needsConfirm: needsConfirm,
            confirmed: confirmed)
    }

    public func sortLatencies(
        _ latencies: [GatewayB2NodeLatency]
    ) throws -> [GatewayB2NodeLatency] {
        try handle.gatewayIosSortLatencies(
            latencies: latencies.map(ffiLatency)).map(swiftLatency)
    }

    public func pickFastest(
        _ latencies: [GatewayB2NodeLatency]
    ) throws -> String? {
        try handle.gatewayIosPickFastest(
            latencies: latencies.map(ffiLatency))
    }

    public func nextAfterFailure(
        currentName: String?, latencies: [GatewayB2NodeLatency],
        failedNames: [String]
    ) throws -> String? {
        try handle.gatewayIosNextAfterFailure(
            currentName: currentName,
            latencies: latencies.map(ffiLatency),
            failedNames: failedNames)
    }

    public func activeNodeName(
        currentName: String?, manualName: String?, autoName: String?,
        availableNames: [String]
    ) throws -> String? {
        try handle.gatewayIosActiveNodeName(
            currentName: currentName, manualName: manualName,
            autoName: autoName, availableNames: availableNames)
    }

    public func failoverRecordFailure(
        gate: RustGatewayFailoverState, nowMs: Int64
    ) throws -> RustGatewayFailoverOutcome {
        let outcome = try handle.gatewayIosFailoverRecordFailure(
            gate: ffiGate(gate), nowMs: nowMs)
        return RustGatewayFailoverOutcome(
            gate: swiftGate(outcome.gate),
            shouldFailover: outcome.shouldFailover)
    }

    public func failoverRecordSuccess(
        gate: RustGatewayFailoverState
    ) throws -> RustGatewayFailoverState {
        swiftGate(
            try handle.gatewayIosFailoverRecordSuccess(gate: ffiGate(gate)))
    }

    public func subscriptionShouldUpdate(
        url: String, lastUpdatedAtMs: Int64, intervalHours: Int,
        nowMs: Int64
    ) throws -> Bool {
        try handle.gatewayIosSubscriptionShouldUpdate(
            url: url, lastUpdatedAtMs: lastUpdatedAtMs,
            intervalHours: Int64(intervalHours), nowMs: nowMs)
    }

    public func subscriptionIsDue(
        lastUpdatedAtMs: Int64, intervalHours: Int, nowMs: Int64
    ) throws -> Bool {
        try handle.gatewayIosSubscriptionIsDue(
            lastUpdatedAtMs: lastUpdatedAtMs,
            intervalHours: Int64(intervalHours), nowMs: nowMs)
    }

    public func clampIntervalHours(
        text: String, fallback: Int
    ) throws -> Int {
        Int(
            try handle.gatewayIosClampIntervalHours(
                text: text, fallback: Int64(fallback)))
    }

    public func speedTestPrecheck(
        server: String, port: Int, timeoutMs: Int
    ) throws -> String? {
        try handle.gatewayIosSpeedTestPrecheck(
            server: server, port: Int64(port),
            timeoutMs: Int64(timeoutMs))
    }

    public func speedTestResult(
        nodeName: String, latencyMs: Int64?, error: String?
    ) throws -> GatewayB2NodeLatency {
        swiftLatency(
            try handle.gatewayIosSpeedTestResult(
                nodeName: nodeName, latencyMs: latencyMs, error: error))
    }

    public func switchLogAppend(
        records: [GatewayB2SwitchRecord], record: GatewayB2SwitchRecord,
        capacity: Int
    ) throws -> [GatewayB2SwitchRecord] {
        func ffi(_ r: GatewayB2SwitchRecord) -> GatewayIosSwitchRecord {
            GatewayIosSwitchRecord(
                atMs: r.atMs, fromName: r.fromName, toName: r.toName,
                reason: r.reason)
        }
        return try handle.gatewayIosSwitchLogAppend(
            records: records.map(ffi), record: ffi(record),
            capacity: Int64(capacity)
        ).map {
            GatewayB2SwitchRecord(
                atMs: $0.atMs, fromName: $0.fromName,
                toName: $0.toName, reason: $0.reason)
        }
    }

    public func switchLogLines(
        records: [GatewayB2SwitchRecord]
    ) throws -> [String] {
        try handle.gatewayIosSwitchLogLines(
            records: records.map {
                GatewayIosSwitchRecord(
                    atMs: $0.atMs, fromName: $0.fromName,
                    toName: $0.toName, reason: $0.reason)
            })
    }

    public func subscriptionCleanup(
        manualName: String?, autoName: String?, currentName: String?,
        latencyNames: [String], availableNames: [String]
    ) throws -> RustGatewaySubscriptionCleanup {
        let cleanup = try handle.gatewayIosSubscriptionCleanup(
            manualName: manualName, autoName: autoName,
            currentName: currentName, latencyNames: latencyNames,
            availableNames: availableNames)
        return RustGatewaySubscriptionCleanup(
            manualName: cleanup.manualName, autoName: cleanup.autoName,
            currentName: cleanup.currentName,
            latencyNames: cleanup.latencyNames)
    }

    public func speedSelection(
        manualName: String?, currentName: String?,
        latencies: [GatewayB2NodeLatency]
    ) throws -> RustGatewaySpeedSelection {
        let selection = try handle.gatewayIosSpeedSelection(
            manualName: manualName, currentName: currentName,
            latencies: latencies.map(ffiLatency))
        return RustGatewaySpeedSelection(
            autoName: selection.autoName,
            currentName: selection.currentName)
    }

    public func coreGroupApply(
        groupName: String, nodes: [RustGatewayCoreNode],
        strategy: RustGatewaySelectorStrategy, maxLatencyMs: UInt32,
        health: [RustGatewayCoreHealth], rrCursor: UInt32,
        lastSelected: UInt32?, operation: RustGatewayCoreGroupOperation,
        operationIndex: UInt32?
    ) throws -> RustGatewayCoreGroupResult {
        let ffiStrategy: GatewaySelectorStrategy
        switch strategy {
        case .ordered: ffiStrategy = .ordered
        case .lowestLatency: ffiStrategy = .lowestLatency
        case .roundRobin: ffiStrategy = .roundRobin
        }
        let ffiOperation: GatewayCoreGroupOperation
        switch operation {
        case .select: ffiOperation = .select
        case .failover: ffiOperation = .failover
        case .markSuccess: ffiOperation = .markSuccess
        case .markFailure: ffiOperation = .markFailure
        case .validateOnly: ffiOperation = .validateOnly
        }
        let result = try handle.gatewayCoreGroupApply(
            groupName: groupName,
            nodes: nodes.map {
                GatewayCoreNode(name: $0.name, latencyMs: $0.latencyMs)
            },
            strategy: ffiStrategy, maxLatencyMs: maxLatencyMs,
            health: health.map {
                GatewayCoreHealth(
                    consecutiveFailures: $0.consecutiveFailures,
                    failureThreshold: $0.failureThreshold)
            },
            rrCursor: rrCursor, lastSelected: lastSelected,
            operation: ffiOperation, operationIndex: operationIndex)
        return RustGatewayCoreGroupResult(
            selectedIndex: result.selectedIndex,
            health: result.health.map {
                RustGatewayCoreHealth(
                    consecutiveFailures: $0.consecutiveFailures,
                    failureThreshold: $0.failureThreshold)
            },
            rrCursor: result.rrCursor,
            lastSelected: result.lastSelected,
            validationError: result.validationError)
    }

    public func validateUserRules(
        _ rules: [(suffix: String, action: GatewayB2RuleAction)]
    ) throws -> String? {
        try handle.gatewayValidateUserRules(rules: rules.map(ffiUserRule))
    }

    public func dedupUserRules(
        _ rules: [(suffix: String, action: GatewayB2RuleAction)]
    ) throws -> [(suffix: String, action: GatewayB2RuleAction)] {
        try handle.gatewayDedupUserRules(rules: rules.map(ffiUserRule))
            .map { rule in
                let action: GatewayB2RuleAction
                switch rule.action {
                case .direct: action = .direct
                case .node: action = .node
                case .reject: action = .reject
                }
                return (suffix: rule.suffix, action: action)
            }
    }

    private func ffiUserRule(
        _ rule: (suffix: String, action: GatewayB2RuleAction)
    ) -> GatewayUserRule {
        let action: GatewayAction
        switch rule.action {
        case .direct: action = .direct
        case .node: action = .node
        case .reject: action = .reject
        }
        return GatewayUserRule(suffix: rule.suffix, action: action)
    }
}
#else
/// SPM pure-logic build: generated bindings are not linked, so the
/// native backend is unavailable and gateway judgments stay on the
/// legacy Swift path.
public final class RustGatewayNativeBackend: RustGatewayBackend {
    public init() throws {
        throw RustGatewayError.unavailable
    }

    public static func makeDefault() -> RustGatewayBackend? {
        nil
    }

    public func parseSubscription(
        _ text: String
    ) throws -> GatewayB2SubscriptionParseResult {
        throw RustGatewayError.unavailable
    }
    public func validateNode(
        _ config: GatewayB2NodeConfig
    ) throws -> String? { throw RustGatewayError.unavailable }
    public func region(of name: String) throws -> String {
        throw RustGatewayError.unavailable
    }
    public func parseRuleText(
        _ text: String
    ) throws -> GatewayB2RuleTextParser.Result {
        throw RustGatewayError.unavailable
    }
    public func ruleClashLine(_ rule: GatewayB2Rule) throws -> String {
        throw RustGatewayError.unavailable
    }
    public func routeResolve(
        host: String, userRules: [GatewayB2Rule], adBlockEnabled: Bool,
        kernelAvailable: Bool, selectedNodeName: String?
    ) throws -> GatewayB2RouteDecision {
        throw RustGatewayError.unavailable
    }
    public func loadGateDecision(
        enabled: Bool, proxyPort: UInt16?, proxyApplied: Bool,
        route: GatewayB2Route, kernelAvailable: Bool,
        selectedNodeName: String?
    ) throws -> GatewayB2LoadGate.Decision {
        throw RustGatewayError.unavailable
    }
    public func storeApplySucceeded(
        applied: Bool, needsConfirm: Bool, confirmed: Bool
    ) throws -> Bool { throw RustGatewayError.unavailable }
    public func sortLatencies(
        _ latencies: [GatewayB2NodeLatency]
    ) throws -> [GatewayB2NodeLatency] {
        throw RustGatewayError.unavailable
    }
    public func pickFastest(
        _ latencies: [GatewayB2NodeLatency]
    ) throws -> String? { throw RustGatewayError.unavailable }
    public func nextAfterFailure(
        currentName: String?, latencies: [GatewayB2NodeLatency],
        failedNames: [String]
    ) throws -> String? { throw RustGatewayError.unavailable }
    public func activeNodeName(
        currentName: String?, manualName: String?, autoName: String?,
        availableNames: [String]
    ) throws -> String? { throw RustGatewayError.unavailable }
    public func failoverRecordFailure(
        gate: RustGatewayFailoverState, nowMs: Int64
    ) throws -> RustGatewayFailoverOutcome {
        throw RustGatewayError.unavailable
    }
    public func failoverRecordSuccess(
        gate: RustGatewayFailoverState
    ) throws -> RustGatewayFailoverState {
        throw RustGatewayError.unavailable
    }
    public func subscriptionShouldUpdate(
        url: String, lastUpdatedAtMs: Int64, intervalHours: Int,
        nowMs: Int64
    ) throws -> Bool { throw RustGatewayError.unavailable }
    public func subscriptionIsDue(
        lastUpdatedAtMs: Int64, intervalHours: Int, nowMs: Int64
    ) throws -> Bool { throw RustGatewayError.unavailable }
    public func clampIntervalHours(
        text: String, fallback: Int
    ) throws -> Int { throw RustGatewayError.unavailable }
    public func speedTestPrecheck(
        server: String, port: Int, timeoutMs: Int
    ) throws -> String? { throw RustGatewayError.unavailable }
    public func speedTestResult(
        nodeName: String, latencyMs: Int64?, error: String?
    ) throws -> GatewayB2NodeLatency {
        throw RustGatewayError.unavailable
    }
    public func switchLogAppend(
        records: [GatewayB2SwitchRecord], record: GatewayB2SwitchRecord,
        capacity: Int
    ) throws -> [GatewayB2SwitchRecord] {
        throw RustGatewayError.unavailable
    }
    public func switchLogLines(
        records: [GatewayB2SwitchRecord]
    ) throws -> [String] { throw RustGatewayError.unavailable }
    public func subscriptionCleanup(
        manualName: String?, autoName: String?, currentName: String?,
        latencyNames: [String], availableNames: [String]
    ) throws -> RustGatewaySubscriptionCleanup {
        throw RustGatewayError.unavailable
    }
    public func speedSelection(
        manualName: String?, currentName: String?,
        latencies: [GatewayB2NodeLatency]
    ) throws -> RustGatewaySpeedSelection {
        throw RustGatewayError.unavailable
    }
    public func coreGroupApply(
        groupName: String, nodes: [RustGatewayCoreNode],
        strategy: RustGatewaySelectorStrategy, maxLatencyMs: UInt32,
        health: [RustGatewayCoreHealth], rrCursor: UInt32,
        lastSelected: UInt32?, operation: RustGatewayCoreGroupOperation,
        operationIndex: UInt32?
    ) throws -> RustGatewayCoreGroupResult {
        throw RustGatewayError.unavailable
    }
    public func validateUserRules(
        _ rules: [(suffix: String, action: GatewayB2RuleAction)]
    ) throws -> String? { throw RustGatewayError.unavailable }
    public func dedupUserRules(
        _ rules: [(suffix: String, action: GatewayB2RuleAction)]
    ) throws -> [(suffix: String, action: GatewayB2RuleAction)] {
        throw RustGatewayError.unavailable
    }
}
#endif
