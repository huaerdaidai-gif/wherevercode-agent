// WhereverCode Agent — iOS
//
// 网关形态一设置页（App 内网关，不做 TUN）：开关 / 订阅导入 /
// 节点列表测速选择 / 规则管理 / 广告开关 / 诊断。
//
// 接线（D 返修）：开关开即启动 GatewayB2Runtime loopback 代理，
// 网页腿数据仓应用 proxyConfigurations（allowFailover=false），
// 加载门 GatewayB2LoadGate 在代理就绪+配置应用前 fail-closed
// 不许 load；关开关停代理、清配置并重建所有 WebView。
// 如实标注：iOS 出站内核缺失（无 libshoes 打包），节点路由
// 经代理明确 502 拒绝，测速通不等于节点流量能走；豆包字节系/
// 国内直连经代理直连出口、广告拒绝。订阅链接与节点凭据只进
// Keychain，不进日志。入口：连接管理与设置「网关（App 内）」
// 均可达本页（E round2 返修）；内核缺失时页面内明说阻塞，
// 节点路由 fail-closed，不直连兜底。

import Foundation
import Network
import SwiftUI

@MainActor
final class GatewayB2Model: ObservableObject {
    @Published private(set) var state = GatewayB2State()
    @Published var subscriptionURLText = ""
    @Published var subscriptionPasteText = ""
    @Published var intervalHoursText = "24"
    @Published var ruleImportText = ""
    @Published var newRuleValue = ""
    @Published var newRuleKind: GatewayB2RuleKind = .domainSuffix
    @Published var newRuleAction: GatewayB2RuleAction = .direct
    @Published var diagnosticHost = "chatgpt.com"
    @Published private(set) var statusLines: [String] = []
    @Published private(set) var diagnosticLines: [String] = []
    @Published private(set) var isBusy = false

    let kernel: GatewayB2OutboundKernel = GatewayShoesKernel()
    private let switchLog = GatewayB2SwitchLog()
    private var isFailingOver = false

    init() {
        do {
            if let loaded = try GatewayB2KeychainStore.loadState() {
                state = loaded
                intervalHoursText = String(loaded.subscription.intervalHours)
                appendStatus(
                    "已从 Keychain 读回网关状态：节点 "
                        + "\(loaded.subscription.nodes.count) 个，开关"
                        + (loaded.enabled ? "开" : "关"))
            } else {
                appendStatus("尚无存量网关状态（默认关、无节点）")
            }
        } catch {
            // fail-closed：存量读不出就明说，不猜默认节点。
            appendStatus("Keychain 状态读取失败：\(error)。按无节点处理，拒绝猜测配置。")
        }
        appendStatus(kernel.unavailableReason)
        // 存量开关为开：恢复运行时（起代理+应用配置），
        // 加载门在就绪前 fail-closed，不静默直连。
        GatewayB2Runtime.shared.configure(state: state, kernel: kernel)
        // 运行时故障切换接线：代理节点路由故障过触发门后回调，
        // 本模型测速备选、切 currentName 并重启内核。
        GatewayB2Runtime.shared.setNodeFailureHandler { [weak self] reason in
            Task { @MainActor in
                self?.handleRuntimeNodeFailure(reason: reason)
            }
        }
        if state.enabled {
            Task { await applyRuntime(enabled: true) }
        }
        // 订阅自动更新接线（E 单）：已存链接到期即自动拉取，
        // 失败保留旧节点（importFromURL 失败路径不清空）。
        // 链接输入框为空时 importFromURL 回退已存链接。
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        if GatewayB2SubscriptionAutoUpdate.shouldUpdate(
            subscription: state.subscription, nowMs: nowMs) {
            appendStatus("订阅已到期，自动更新中（失败保留旧节点）。")
            importFromURL()
        }
    }

    /// 启停运行时并把真实结果写进状态（代理端口/应用确认/错误）。
    private func applyRuntime(enabled on: Bool) async {
        let error = await GatewayB2Runtime.shared.setEnabled(on, state: state)
        let snap = GatewayB2Runtime.shared.snapshot
        if let error {
            appendStatus(error)
        } else if on {
            appendStatus(
                "loopback 代理 127.0.0.1:\(snap.proxyPort ?? 0)，"
                    + "proxyConfigurations 已应用=\(snap.proxyApplied)，"
                    + "内核 SOCKS=\(snap.kernelSocksPort.map(String.init) ?? "未就绪（节点路由 fail-closed）")，"
                    + "本地固定代理 HTTP 127.0.0.1:\(snap.localHttpPort ?? GatewayLocalProxy.httpPort)"
                    + "/SOCKS5 127.0.0.1:\(snap.localSocksPort ?? GatewayLocalProxy.socksPort)"
                    + (snap.localProxyError.map { "（启动失败：\($0)）" } ?? "（仅回环、无凭证）")
                    + "，当前节点=\(activeNodeName ?? "未选")。")
        } else {
            appendStatus(
                "网关已关：代理已停止，proxyConfigurations 已清除，"
                    + "WebView 已重建，四腿恢复正常直连口径。")
        }
    }

    var switchRecords: [GatewayB2SwitchRecord] { switchLog.snapshot() }

    var activeNodeName: String? { state.subscription.activeNode()?.name }

    func appendStatus(_ text: String) {
        guard !text.isEmpty else { return }
        let stamp = DateFormatter.localizedString(
            from: Date(), dateStyle: .none, timeStyle: .medium)
        statusLines.append("[\(stamp)] \(text)")
        if statusLines.count > 100 {
            statusLines.removeFirst(statusLines.count - 100)
        }
    }

    private func persist() {
        // 配置变更实时进运行时路由判定（规则/节点/广告开关）。
        GatewayB2Runtime.shared.configure(state: state, kernel: kernel)
        if state.enabled {
            let snapshot = state
            Task { await GatewayB2Runtime.shared.refreshKernel(state: snapshot) }
        }
        do {
            try GatewayB2KeychainStore.saveState(state)
        } catch {
            appendStatus("Keychain 保存失败：\(error)。本次修改未落盘。")
        }
    }

    // MARK: 开关与广告

    func setEnabled(_ on: Bool) {
        state.enabled = on
        persist()
        appendStatus(on
            ? "网关开关开：正在启动 loopback 代理并应用 proxyConfigurations，"
                + "就绪前加载门 fail-closed。"
            : "网关开关关：正在停止代理、清除配置并重建 WebView。")
        Task { await applyRuntime(enabled: on) }
    }

    func setAdBlock(_ on: Bool) {
        state.adBlockEnabled = on
        persist()
        appendStatus(on ? "广告拦截开（内置广告后缀 REJECT）"
                        : "广告拦截关")
    }

    // MARK: 订阅导入 / 更新

    func importFromURL() {
        guard !isBusy else { return }
        let text = subscriptionURLText.trimmingCharacters(
            in: .whitespacesAndNewlines)
        let fallback = state.subscription.url
        let target = text.isEmpty ? fallback : text
        guard let url = URL(string: target),
              let scheme = url.scheme?.lowercased(),
              scheme == "https" || scheme == "http",
              url.host != nil else {
            appendStatus("订阅链接无效：须为 http/https URL，未导入。")
            return
        }
        if scheme == "http" {
            appendStatus("警告：订阅链接是明文 http，节点凭据在传输中不加密。")
        }
        isBusy = true
        Task {
            defer { isBusy = false }
            do {
                // 订阅拉取是用户显式动作，直连拉取并明说；
                // 不冒充经节点拉取（内核缺失也走不了节点）。
                let (data, response) = try await URLSession.shared.data(
                    from: url)
                let status = (response as? HTTPURLResponse)?.statusCode ?? -1
                guard (200..<300).contains(status) else {
                    appendStatus("订阅拉取失败：HTTP \(status)，保留旧节点。")
                    state.subscription.lastError = "HTTP \(status)"
                    persist()
                    return
                }
                guard let body = String(data: data, encoding: .utf8) else {
                    appendStatus("订阅内容不是 UTF-8 文本，保留旧节点。")
                    return
                }
                applySubscription(body: body, sourceURL: target)
            } catch {
                appendStatus("订阅拉取失败：\(error.localizedDescription)，保留旧节点。")
                state.subscription.lastError = error.localizedDescription
                persist()
            }
        }
    }

    func importFromPaste() {
        let body = subscriptionPasteText.trimmingCharacters(
            in: .whitespacesAndNewlines)
        guard !body.isEmpty else {
            appendStatus("粘贴内容为空，未导入。")
            return
        }
        applySubscription(body: body, sourceURL: nil)
        subscriptionPasteText = ""
    }

    private func applySubscription(body: String, sourceURL: String?) {
        let result = GatewayB2SubscriptionParser.parse(body)
        for error in result.errors {
            appendStatus("订阅解析：\(error)")
        }
        guard !result.nodes.isEmpty else {
            appendStatus("订阅未解析出可用节点，保留旧节点（不清空）。")
            state.subscription.lastError = result.errors.first
            persist()
            return
        }
        let previousActive = activeNodeName
        var subscription = state.subscription
        if let sourceURL { subscription.url = sourceURL }
        subscription.nodes = result.nodes
        subscription.intervalHours =
            GatewayB2SubscriptionAutoUpdate.clampIntervalHours(
                text: intervalHoursText,
                fallback: subscription.intervalHours)
        subscription.lastUpdatedAtMs = Int64(
            Date().timeIntervalSince1970 * 1000)
        subscription.lastError = result.errors.isEmpty
            ? nil : result.errors.joined(separator: "；")
        // 手动名在新列表里不存在就清掉，避免指向幽灵节点。
        // 整块判定 Rust 优先，绑定失败回退旧 Swift 清理。
        let names = Set(result.nodes.map { $0.name })
        if let cleanup = RustGateway.subscriptionCleanup(
            manualName: subscription.manualName,
            autoName: subscription.autoName,
            currentName: subscription.currentName,
            latencyNames: Array(subscription.latenciesMs.keys),
            availableNames: Array(names)) {
            subscription.manualName = cleanup.manualName
            subscription.autoName = cleanup.autoName
            subscription.currentName = cleanup.currentName
            let keep = Set(cleanup.latencyNames)
            subscription.latenciesMs = subscription.latenciesMs.filter {
                keep.contains($0.key)
            }
        } else {
            if let manual = subscription.manualName,
               !names.contains(manual) {
                subscription.manualName = nil
            }
            if let auto = subscription.autoName, !names.contains(auto) {
                subscription.autoName = nil
            }
            if let current = subscription.currentName,
               !names.contains(current) {
                subscription.currentName = nil
            }
            subscription.latenciesMs = subscription.latenciesMs.filter {
                names.contains($0.key)
            }
        }
        state.subscription = subscription
        persist()
        appendStatus(
            "订阅导入完成：\(result.nodes.count) 个节点"
                + "（AnyTLS \(result.nodes.filter { $0.config.type == .anyTLS }.count)"
                + " / VLESS+REALITY "
                + "\(result.nodes.filter { $0.config.type == .vlessReality }.count)），"
                + "错误 \(result.errors.count) 条。测速后自动选最快。")
        if previousActive != activeNodeName {
            switchLog.record(
                atMs: subscription.lastUpdatedAtMs,
                fromName: previousActive, toName: activeNodeName,
                reason: "subscription_update")
            objectWillChange.send()
        }
        // 已启用时导入/更新自动重启内核到最新节点配置
        // （凭据轮换同名节点也生效），不沿用旧内核。
        if state.enabled {
            appendStatus("网关已启用：按导入后节点重启内核中。")
            Task { await applyRuntime(enabled: true) }
        }
    }

    func clearSubscription() {
        let previousActive = activeNodeName
        state.subscription = GatewayB2SubscriptionState()
        subscriptionURLText = ""
        persist()
        switchLog.record(
            atMs: Int64(Date().timeIntervalSince1970 * 1000),
            fromName: previousActive, toName: nil,
            reason: "subscription_update")
        objectWillChange.send()
        appendStatus("订阅与节点已清除（Keychain 状态已更新）。")
        if state.enabled {
            Task { await applyRuntime(enabled: true) }
        }
    }

    // MARK: 测速 / 选择 / 故障切换

    /// TCP connect 计时测速（不发密码/uuid）。
    /// 测速通只说明节点端口可达，不等于出站可用——内核缺失
    /// 期间节点流量仍 fail-closed，诊断区明说。
    func speedTestAll() {
        let nodes = state.subscription.nodes
        guard !nodes.isEmpty else {
            appendStatus("无节点可测速：先导入订阅。")
            return
        }
        isBusy = true
        Task {
            defer { isBusy = false }
            var results: [GatewayB2NodeLatency] = []
            for node in nodes {
                let latency = await Self.tcpLatencyMs(
                    host: node.config.server, port: node.config.port,
                    timeoutMs: GatewayB2NodeSpeedTest.defaultTimeoutMs)
                results.append(GatewayB2NodeLatency(
                    nodeName: node.name, latencyMs: latency,
                    error: latency == nil ? "connect_failed" : nil))
            }
            var subscription = state.subscription
            for result in results {
                if let latency = result.latencyMs {
                    subscription.latenciesMs[result.nodeName] = latency
                } else {
                    subscription.latenciesMs.removeValue(
                        forKey: result.nodeName)
                }
            }
            let previousActive = activeNodeName
            // 手动节点测速可达则恢复手动（故障切换保留的偏好）；
            // 无手动时当前跟随自动最快；手动不可达保持当前备选。
            // 整块判定 Rust 优先，绑定失败回退旧 Swift 选择。
            if let selection = RustGateway.speedSelection(
                manualName: subscription.manualName,
                currentName: subscription.currentName,
                latencies: results) {
                subscription.autoName = selection.autoName
                subscription.currentName = selection.currentName
            } else {
                subscription.autoName =
                    GatewayB2NodeSelection.pickFastest(results)
                let reachable = Set(
                    results.filter { $0.ok }.map { $0.nodeName })
                if let manual = subscription.manualName,
                   reachable.contains(manual) {
                    subscription.currentName = manual
                } else if subscription.manualName == nil {
                    subscription.currentName = subscription.autoName
                }
            }
            state.subscription = subscription
            persist()
            let okCount = results.filter { $0.ok }.count
            appendStatus(
                "测速完成：\(okCount)/\(results.count) 可达，自动最快="
                    + "\(subscription.autoName ?? "无（全部失败，fail-closed）")。"
                    + "测速通不等于节点出站可用（内核缺失）。")
            if previousActive != activeNodeName {
                switchLog.record(
                    atMs: Int64(Date().timeIntervalSince1970 * 1000),
                    fromName: previousActive, toName: activeNodeName,
                    reason: "auto_fastest")
                objectWillChange.send()
                if state.enabled {
                    Task { await applyRuntime(enabled: true) }
                }
            }
        }
    }

    func selectManually(_ name: String) {
        let previousActive = activeNodeName
        state.subscription.manualName = name
        state.subscription.currentName = name
        persist()
        switchLog.record(
            atMs: Int64(Date().timeIntervalSince1970 * 1000),
            fromName: previousActive, toName: activeNodeName,
            reason: "manual")
        objectWillChange.send()
        appendStatus("已手动选节点「\(name)」（手动优先于自动最快）。")
        if state.enabled {
            Task { await applyRuntime(enabled: true) }
        }
    }

    func selectAutomatically() {
        let previousActive = activeNodeName
        state.subscription.manualName = nil
        state.subscription.currentName = state.subscription.autoName
        persist()
        switchLog.record(
            atMs: Int64(Date().timeIntervalSince1970 * 1000),
            fromName: previousActive, toName: activeNodeName,
            reason: "auto_fastest")
        objectWillChange.send()
        appendStatus(
            "已切回自动选最快：当前=\(activeNodeName ?? "无可用节点")")
        if state.enabled {
            Task { await applyRuntime(enabled: true) }
        }
    }

    /// 运行时故障入口（代理上报过触发门后回调）：当前节点
    /// 视为失败，测速其余节点选最快可达备选，切 currentName
    /// （manualName 保留待测速恢复）并重启内核；无备选保持
    /// 当前 fail-closed，不直连。并发故障只处理一轮。
    func handleRuntimeNodeFailure(reason: String) {
        guard state.enabled, !isFailingOver else { return }
        let current = activeNodeName
        guard current != nil,
              state.subscription.nodes.count > 1 else {
            appendStatus(
                "节点故障（\(reason)）：无其他节点可切换，"
                    + "保持当前 fail-closed（不直连兜底）。")
            return
        }
        isFailingOver = true
        appendStatus(
            "节点故障（\(reason)）：测速备选节点并切换中，"
                + "手动偏好保留。")
        Task {
            defer { isFailingOver = false }
            var results: [GatewayB2NodeLatency] = []
            for node in state.subscription.nodes
            where node.name != current {
                let latency = await Self.tcpLatencyMs(
                    host: node.config.server, port: node.config.port,
                    timeoutMs: GatewayB2NodeSpeedTest.defaultTimeoutMs)
                results.append(GatewayB2NodeLatency(
                    nodeName: node.name, latencyMs: latency,
                    error: latency == nil ? "connect_failed" : nil))
            }
            // 测速期间用户已手动切换/关开关：不覆盖新选择。
            guard state.enabled, activeNodeName == current else {
                appendStatus("故障切换已取消：当前节点已被手动变更。")
                return
            }
            for result in results {
                if let latency = result.latencyMs {
                    state.subscription.latenciesMs[result.nodeName] = latency
                } else {
                    state.subscription.latenciesMs.removeValue(
                        forKey: result.nodeName)
                }
            }
            guard let next = GatewayB2NodeSelection.nextAfterFailure(
                currentName: current, latencies: results,
                failedNames: Set([current].compactMap { $0 }))
            else {
                persist()
                appendStatus(
                    "故障切换：备选全部不可达，保持当前 "
                        + "\(current ?? "-") fail-closed（不直连兜底）。")
                return
            }
            state.subscription.currentName = next
            if state.subscription.manualName == nil {
                state.subscription.autoName = next
            }
            persist()
            switchLog.record(
                atMs: Int64(Date().timeIntervalSince1970 * 1000),
                fromName: current, toName: next, reason: "failover")
            objectWillChange.send()
            appendStatus(
                "故障切换：\(current ?? "-") -> \(next)，重启内核中"
                    + "（手动偏好=\(state.subscription.manualName ?? "-") 保留）。")
            await applyRuntime(enabled: true)
        }
    }

    /// 手动触发同一故障切换路径（当前节点视为失败），
    /// 与运行时上报共用测速备选+重启内核逻辑，不再是演示。
    func simulateFailover() {
        guard state.enabled else {
            appendStatus("故障切换：网关未启用，先开开关再切换。")
            return
        }
        handleRuntimeNodeFailure(reason: "手动触发故障切换")
    }

    private static func tcpLatencyMs(
        host: String, port: Int, timeoutMs: Int
    ) async -> Int64? {
        guard (1...65535).contains(port),
              let endpointPort = NWEndpoint.Port(rawValue: UInt16(port))
        else { return nil }
        return await withCheckedContinuation { continuation in
            let connection = NWConnection(
                host: NWEndpoint.Host(host), port: endpointPort, using: .tcp)
            let once = GatewayB2ResumeOnce()
            let started = Date()
            func finish(_ value: Int64?) {
                guard once.claim() else { return }
                connection.cancel()
                continuation.resume(returning: value)
            }
            connection.stateUpdateHandler = { state in
                switch state {
                case .ready:
                    let elapsed = Int64(
                        Date().timeIntervalSince(started) * 1000)
                    finish(max(0, elapsed))
                case .failed, .cancelled:
                    finish(nil)
                default:
                    break
                }
            }
            connection.start(queue: .global(qos: .utility))
            DispatchQueue.global(qos: .utility).asyncAfter(
                deadline: .now() + .milliseconds(timeoutMs)
            ) {
                finish(nil)
            }
        }
    }

    // MARK: 规则管理

    func importRules() {
        let result = GatewayB2RuleTextParser.parse(ruleImportText)
        for error in result.errors {
            appendStatus("规则导入：\(error)")
        }
        guard !result.rules.isEmpty else {
            appendStatus("规则导入：无合法规则，现有用户规则不变。")
            return
        }
        state.userRules.append(contentsOf: result.rules)
        ruleImportText = ""
        persist()
        appendStatus(
            "规则导入完成：新增 \(result.rules.count) 条，"
                + "错误 \(result.errors.count) 条，用户规则共 "
                + "\(state.userRules.count) 条（优先级最高）。")
    }

    func addSingleRule() {
        let draft = GatewayB2Rule(
            kind: newRuleKind,
            value: newRuleValue.trimmingCharacters(in: .whitespaces),
            action: newRuleAction, source: "user")
        // 复用 Clash 文本校验口径，避免 UI 塞进畸形规则。
        let checked = GatewayB2RuleTextParser.parse(draft.clashLine)
        guard let rule = checked.rules.first, checked.errors.isEmpty else {
            appendStatus(
                "规则无效，未添加：\(checked.errors.first ?? "未知错误")")
            return
        }
        state.userRules.append(rule)
        newRuleValue = ""
        persist()
        appendStatus("已添加用户规则 \(rule.clashLine)")
    }

    func deleteRules(at offsets: IndexSet) {
        state.userRules.remove(atOffsets: offsets)
        persist()
        appendStatus("用户规则已删除，剩余 \(state.userRules.count) 条。")
    }

    func clearRules() {
        state.userRules.removeAll()
        persist()
        appendStatus("用户规则已清空（内置豆包/国内/广告规则不受影响）。")
    }

    // MARK: 诊断

    func runDiagnostic() {
        diagnosticLines = GatewayB2DiagnosticReport.lines(
            host: diagnosticHost, state: state,
            snapshot: GatewayB2Runtime.shared.snapshot,
            kernelAvailable: kernel.isAvailable,
            kernelUnavailableReason: kernel.unavailableReason)
    }

    var lastUpdatedText: String {
        let ms = state.subscription.lastUpdatedAtMs
        guard ms > 0 else { return "从未更新" }
        let date = Date(timeIntervalSince1970: Double(ms) / 1000)
        return DateFormatter.localizedString(
            from: date, dateStyle: .medium, timeStyle: .medium)
    }

    var updateDueText: String {
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        if state.subscription.url.isEmpty { return "无订阅链接" }
        return state.subscription.isUpdateDue(nowMs: nowMs)
            ? "已到期（打开本页自动更新，失败保留旧节点）"
            : "未到期（间隔 \(state.subscription.intervalHours) 小时）"
    }
}

/// continuation 只 resume 一次的闩（测速超时与状态回调竞态）。
private final class GatewayB2ResumeOnce: @unchecked Sendable {
    private let lock = NSLock()
    private var claimed = false
    func claim() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if claimed { return false }
        claimed = true
        return true
    }
}

struct GatewayB2View: View {
    @StateObject private var model = GatewayB2Model()

    var body: some View {
        Form {
            kernelSection
            switchSection
            subscriptionSection
            nodesSection
            rulesSection
            diagnosticSection
            statusSection
        }
        .navigationTitle("网关（形态一）")
    }

    private var kernelSection: some View {
        Section {
            if model.kernel.isAvailable {
                Label(
                    "shoes 内核已链入（v0.3.8）：节点路由经本地 SOCKS 出站",
                    systemImage: "checkmark.shield")
                    .foregroundStyle(.green)
                Text("AnyTLS/VLESS+REALITY 出站经进程内 shoes 内核；内核启动失败或节点未选时节点路由明说拒绝，绝不静默直连。真机/真实节点出口未验。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            } else {
                Label(
                    "iOS 出站内核不可用：节点路由 fail-closed",
                    systemImage: "exclamationmark.triangle")
                    .foregroundStyle(.orange)
                Text(model.kernel.unavailableReason
                    + "。订阅、测速、规则与直连/拒绝判定可用；走节点的域名会明说拒绝，绝不静默直连。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        } header: { Text("内核状态").textCase(nil) }
    }

    private var switchSection: some View {
        Section {
            Toggle("网关开关（默认关）", isOn: Binding(
                get: { model.state.enabled },
                set: { model.setEnabled($0) }))
            Toggle("广告拦截（内置广告后缀拒绝）", isOn: Binding(
                get: { model.state.adBlockEnabled },
                set: { model.setAdBlock($0) }))
            Text("优先级：用户规则 > 广告 > 豆包字节系直连 > 国内精选直连 > 默认走节点。开关开且代理/内核不满足时加载门 fail-closed。")
                .font(.caption)
                .foregroundStyle(.secondary)
        } header: { Text("开关").textCase(nil) }
    }

    private var subscriptionSection: some View {
        Section {
            TextField("订阅链接 https://…", text: $model.subscriptionURLText)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .keyboardType(.URL)
            HStack {
                Text("自动更新间隔（小时，0=关）")
                Spacer()
                TextField("24", text: $model.intervalHoursText)
                    .keyboardType(.numberPad)
                    .multilineTextAlignment(.trailing)
                    .frame(width: 64)
            }
            Button(model.state.subscription.nodes.isEmpty
                   ? "导入订阅" : "更新订阅") {
                model.importFromURL()
            }
            .disabled(model.isBusy)
            TextField(
                "或粘贴订阅内容（base64 / anytls:// / vless:// / Clash YAML）",
                text: $model.subscriptionPasteText, axis: .vertical)
                .lineLimit(3...6)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
            Button("导入粘贴内容") { model.importFromPaste() }
                .disabled(model.isBusy)
            LabeledContent(
                "节点数",
                value: "\(model.state.subscription.nodes.count)")
            LabeledContent("上次更新", value: model.lastUpdatedText)
            LabeledContent("自动更新", value: model.updateDueText)
            if let error = model.state.subscription.lastError {
                LabeledContent("上次错误", value: error)
            }
            if !model.state.subscription.nodes.isEmpty {
                Button("清除订阅与节点", role: .destructive) {
                    model.clearSubscription()
                }
            }
            Text("订阅链接与节点凭据只存 Keychain，不进日志。拉取订阅为直连显式动作，不冒充经节点。")
                .font(.caption)
                .foregroundStyle(.secondary)
        } header: { Text("订阅").textCase(nil) }
    }

    private var nodesSection: some View {
        Section {
            if model.state.subscription.nodes.isEmpty {
                Text("尚无节点。导入订阅后在此测速、手动选或自动选最快。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            ForEach(model.state.subscription.nodes, id: \.name) { node in
                Button {
                    model.selectManually(node.name)
                } label: {
                    HStack {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(node.name)
                                .foregroundStyle(.primary)
                            Text("\(node.region) · "
                                 + (node.config.type == .anyTLS
                                    ? "AnyTLS" : "VLESS+REALITY")
                                 + " · \(node.config.server):\(node.config.port)")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Spacer()
                        if let latency = model.state.subscription
                            .latenciesMs[node.name] {
                            Text("\(latency) ms")
                                .font(.caption.monospaced())
                                .foregroundStyle(.secondary)
                        }
                        if model.activeNodeName == node.name {
                            Image(systemName: "checkmark.circle.fill")
                                .foregroundStyle(.green)
                        }
                    }
                }
            }
            Button("全部测速（TCP 计时）") { model.speedTestAll() }
                .disabled(model.isBusy
                          || model.state.subscription.nodes.isEmpty)
            Button("自动选最快（清除手动）") {
                model.selectAutomatically()
            }
            .disabled(model.state.subscription.nodes.isEmpty)
            Button("故障切换（当前视为失败，测速备选并重启内核）") {
                model.simulateFailover()
            }
            .disabled(model.state.subscription.nodes.isEmpty)
            LabeledContent(
                "当前节点", value: model.activeNodeName ?? "未选")
            LabeledContent(
                "选择方式",
                value: model.state.subscription.manualName != nil
                    ? "手动（偏好 \(model.state.subscription.manualName ?? "-")）"
                    : "自动最快")
            Text("测速只连节点端口计时、不发凭据；测速通不等于出站可用（内核缺失）。")
                .font(.caption)
                .foregroundStyle(.secondary)
        } header: { Text("节点").textCase(nil) }
    }

    private var rulesSection: some View {
        Section {
            if model.state.userRules.isEmpty {
                Text("尚无用户规则。内置：豆包字节系直连、国内精选直连、广告后缀（开关控制）。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            ForEach(
                Array(model.state.userRules.enumerated()), id: \.offset
            ) { _, rule in
                Text(rule.clashLine)
                    .font(.caption.monospaced())
                    .textSelection(.enabled)
            }
            .onDelete { model.deleteRules(at: $0) }
            Picker("类型", selection: $model.newRuleKind) {
                Text("DOMAIN").tag(GatewayB2RuleKind.domain)
                Text("DOMAIN-SUFFIX").tag(GatewayB2RuleKind.domainSuffix)
                Text("DOMAIN-KEYWORD").tag(GatewayB2RuleKind.domainKeyword)
                Text("IP-CIDR").tag(GatewayB2RuleKind.ipCIDR)
            }
            TextField("值，如 example.com / 203.0.113.0/24",
                      text: $model.newRuleValue)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
            Picker("动作", selection: $model.newRuleAction) {
                Text("DIRECT 直连").tag(GatewayB2RuleAction.direct)
                Text("PROXY 走节点").tag(GatewayB2RuleAction.node)
                Text("REJECT 拒绝").tag(GatewayB2RuleAction.reject)
            }
            Button("添加用户规则") { model.addSingleRule() }
            TextField(
                "批量导入 Clash 规则文本（每行 TYPE,value,ACTION）",
                text: $model.ruleImportText, axis: .vertical)
                .lineLimit(3...6)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
            Button("导入规则文本") { model.importRules() }
            if !model.state.userRules.isEmpty {
                Button("清空用户规则", role: .destructive) {
                    model.clearRules()
                }
            }
        } header: { Text("自定义规则").textCase(nil) }
    }

    private var diagnosticSection: some View {
        Section {
            TextField("诊断域名，如 chatgpt.com / www.doubao.com",
                      text: $model.diagnosticHost)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .keyboardType(.URL)
            Button("判定路由") { model.runDiagnostic() }
            ForEach(
                Array(model.diagnosticLines.enumerated()), id: \.offset
            ) { _, line in
                Text(line)
                    .font(.caption.monospaced())
                    .textSelection(.enabled)
            }
            if model.switchRecords.isEmpty {
                Text("尚无切换记录。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            ForEach(
                Array(model.switchRecords.enumerated()), id: \.offset
            ) { _, record in
                Text("\(record.fromName ?? "-") -> "
                     + "\(record.toName ?? "-") : \(record.reason)")
                    .font(.caption.monospaced())
                    .textSelection(.enabled)
            }
        } header: { Text("诊断（命中规则 / 切换记录）").textCase(nil) }
    }

    private var statusSection: some View {
        Section {
            if model.statusLines.isEmpty {
                Text("尚无状态日志。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            ForEach(
                Array(model.statusLines.enumerated()), id: \.offset
            ) { _, line in
                Text(line)
                    .font(.caption.monospaced())
                    .textSelection(.enabled)
            }
        } header: { Text("状态").textCase(nil) }
    }
}
