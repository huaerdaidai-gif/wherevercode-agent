import Foundation

/// 通用模型切换（ACP session/set_model）模型选择键归一纯函数。
/// 从 Data/LocalData.swift 的 LocalChatModel.acpModelKey 移出，
/// 使其进入 SPM 纯逻辑目标（LocalData.swift 被 Package.swift exclude）；
/// LocalChatModel 保留同名转发，调用方不变，行为不变。
public enum AcpModelKey {
    /// 只归一合法设备复合 ID——agentId 恰为
    /// "<deviceId>:<adapterId>" 且与记录的 deviceId/adapterId
    /// 对得上时按纯 adapterId 记，同类 Agent 跨设备共用选择。
    /// 其余带冒号的 ID（其他命名空间）原样保留，防止不同
    /// Agent 意外共享；纯 ID 原样。与 Android 同一套规则。
    public static func normalize(_ agentId: String,
                                 deviceId: String? = nil,
                                 adapterId: String? = nil) -> String {
        let dev = (deviceId ?? "").trimmingCharacters(in: .whitespaces)
        guard !dev.isEmpty, agentId.hasPrefix(dev + ":") else { return agentId }
        let tail = String(agentId.dropFirst(dev.count + 1))
        guard !tail.isEmpty, !tail.contains(":") else { return agentId }
        let adapter = (adapterId ?? "").trimmingCharacters(in: .whitespaces)
        // adapterId 缺失（nil/空）时身份不完整，不归一，
        // 防止与纯 adapterId 的选择状态碰撞共享。
        if adapter.isEmpty || tail != adapter { return agentId }
        return tail
    }
}
