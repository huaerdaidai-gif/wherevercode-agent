// WhereverCode Agent — iOS v1.5 Build 6
//
// Combines PR #13's FeatureError + CapabilityGate with BrainEngine's
// ApprovalGate + DenyApprovalGate and Build 6's InteractiveApprovalStore.

import Foundation
import Combine

public enum FeatureError: Error, LocalizedError, Equatable {
    case notImplemented(ReservedFeature)

    public var message: String {
        switch self {
        case .notImplemented(let feature):
            return "\(feature.label)未实现。\(feature.note)"
        }
    }

    public var errorDescription: String? { message }
}

public enum CapabilityGate {
    public static func require(_ feature: ReservedFeature) throws -> Never {
        throw FeatureError.notImplemented(feature)
    }
}

public protocol ApprovalGate {
    func requestApproval(action: BrainAction) async -> Bool
    func isApprovalStillValid(action: BrainAction) -> Bool
}

extension ApprovalGate {
    public func isApprovalStillValid(action: BrainAction) -> Bool { true }
}

public struct DenyApprovalGate: ApprovalGate {
    public init() {}
    public func requestApproval(action: BrainAction) async -> Bool {
        // Rust persistent hand emergency-stop gates production
        // approval; a failed check falls back to legacy policy and
        // is recorded, never treated as "not stopped" silently.
        if let hook = RustRuntimeBridge.handIsStoppedHook {
            switch hook() {
            case .rust(true):
                recordAudit("[HAND-STOPPED denied] \(action.tool) (key=\(action.idempotencyKey))")
                return false
            case .rust(false), .unavailable:
                break
            case .failed(let code):
                RustRuntimeBridge.recordFallback(code: code)
            }
        } false }
}

public struct PendingApprovalItem: Identifiable, Equatable, Sendable {
    public let id: String
    public let action: BrainAction
    public let requestedAt: Date
    public var decision: Bool?

    public init(id: String = UUID().uuidString, action: BrainAction, requestedAt: Date = Date(), decision: Bool? = nil) {
        self.id = id
        self.action = action
        self.requestedAt = requestedAt
        self.decision = decision
    }
}

public final class InteractiveApprovalStore: ObservableObject, ApprovalGate, @unchecked Sendable {
    private let lock = NSLock()
    private var _items: [PendingApprovalItem] = []
    private var _auditTrail: [String] = []

    public var items: [PendingApprovalItem] {
        lock.lock()
        defer { lock.unlock() }
        return _items
    }

    public var auditTrail: [String] {
        lock.lock()
        defer { lock.unlock() }
        return _auditTrail
    }

    public init() {}

    public func enqueue(_ action: BrainAction) {
        let item = PendingApprovalItem(id: action.id, action: action)
        let entry = "[PENDING] \(action.tool) (key=\(action.idempotencyKey))"
        lock.lock()
        _items.insert(item, at: 0)
        _auditTrail.insert(entry, at: 0)
        lock.unlock()
        notifyObservers()
    }

    public func decide(actionId: String, approve: Bool) {
        lock.lock()
        guard let idx = _items.firstIndex(where: { $0.id == actionId }) else {
            lock.unlock()
            return
        }
        _items[idx].decision = approve
        let verb = approve ? "APPROVED" : "REJECTED"
        let tool = _items[idx].action.tool
        _auditTrail.insert("[\(verb)] \(tool) (id=\(actionId))", at: 0)
        lock.unlock()
        notifyObservers()
    }

    public func recordAudit(_ entry: String) {
        lock.lock()
        _auditTrail.insert(entry, at: 0)
        lock.unlock()
        // Mirror into the Rust persistent audit when active; legacy
        // trail above stays authoritative on unavailable/failed.
        if let hook = RustRuntimeBridge.auditAppendHook {
            if case .failed(let code) = hook(entry) {
                RustRuntimeBridge.recordFallback(code: code)
            }
        }
        notifyObservers()
    }

    private func notifyObservers() {
        if Thread.isMainThread {
            objectWillChange.send()
        } else {
            DispatchQueue.main.async { [weak self] in
                self?.objectWillChange.send()
            }
        }
    }

    public func requestApproval(action: BrainAction) async -> Bool {
        if let hook = RustRuntimeBridge.handIsStoppedHook {
            switch hook() {
            case .rust(true):
                recordAudit("[HAND-STOPPED denied] \(action.tool) (key=\(action.idempotencyKey))")
                return false
            case .rust(false), .unavailable:
                break
            case .failed(let code):
                RustRuntimeBridge.recordFallback(code: code)
            }
        }

        // 自主度策略进入执行决策：全权模式下白名单是实际执行门禁，
        // 必须先于调用方的 requiresApproval 标记判定。白名单外工具
        // 即使被标记 requiresApproval=false，也一律入队等用户确认，
        // 不得绕过白名单；高风险操作同样不可绕过并记审计。
        if AutonomyPolicy.shouldAutoApprove() {
            if AutonomyPolicy.isAutoApprovable(tool: action.tool) {
                recordAudit("[AUTO-APPROVED autonomyFull] \(action.tool) (key=\(action.idempotencyKey))")
                return true
            }
            let reason = AutonomyPolicy.isHighRisk(tool: action.tool) ? "HIGH-RISK" : "NOT-ALLOWLISTED"
            recordAudit("[\(reason) manual-approval-required] \(action.tool) (key=\(action.idempotencyKey))")
            enqueue(action)
            return false
        }
        // 监督模式保持原语义：调用方标记无需审批的动作直接放行，
        // 需审批的动作入队等用户确认，不自动批准。
        guard action.requiresApproval else { return true }
        enqueue(action)
        return false
    }
}

/// 自主度策略真源：执行路径读此值决定是否自动批准；默认监督。
enum AutonomyPolicy {
    static var fullEnabled: Bool { UserDefaults.standard.bool(forKey: "settings.autonomyFull") }
    static func shouldAutoApprove() -> Bool { fullEnabled }
    /// 自动批准白名单：明确登记的完整工具 ID 集合，只做精确匹配。
    /// 禁止前缀/通配匹配（read.*/get.*/query.* 之类一律不认）：
    /// 未登记工具——包括相似名、伪装名、大小写/空白变体——默认
    /// 人工审批。新增工具须在此逐个登记完整 ID 并确认只读无副作用。
    static let autoApproveToolIds: Set<String> = [
        // 工作区只读（ToolRegistry 注册表内的只读工具）
        "read_file", "list_files", "search_text",
        // 任务只读（TaskDispatchService 工具表）
        "list_tasks", "get_task", "list_my_tasks", "get_delivery_diff",
        // 频道只读（LocalPlatform 工具表）
        "agent_channel_list", "agent_channel_messages",
        "agent_channel_readers", "agent_channel_list_webhooks",
        "supervision_card", "supervision_snapshot",
    ]
    /// 高风险关键词：命中即不可绕过，全权模式也必须人工确认。
    /// 这是白名单之外的第二道闸：即使某工具被误登记进白名单，
    /// 名字含高风险词仍不自动批准。
    static let highRiskKeywords = ["delete", "remove", "pay", "transfer", "credential", "token", "secret", "deploy", "release", "merge", "push", "exec", "shell", "write", "install", "approve", "dispatch"]
    static func isHighRisk(tool: String) -> Bool {
        let t = tool.lowercased()
        return highRiskKeywords.contains { t.contains($0) }
    }
    static func isAutoApprovable(tool: String) -> Bool {
        // 精确匹配完整 ID：不做大小写折叠、不去空白、不认前缀，
        // 相似名/伪装名（如 read_files、read_file_backup、
        // READ_FILE、" read_file"）全部落人工审批。
        guard autoApproveToolIds.contains(tool) else { return false }
        guard !isHighRisk(tool: tool) else { return false }
        return true
    }
}