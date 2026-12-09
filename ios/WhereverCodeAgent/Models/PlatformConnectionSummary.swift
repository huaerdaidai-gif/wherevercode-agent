// WhereverCode Agent — iOS
// Single source of truth for how platform connection state is
// presented: three human lines derived from (address, hasToken, status).
import Foundation

public enum PlatformConnectionStatus: Equatable {
    case unknown
    case notConfigured(String)
    case checking
    case connected(String)
    case failed(String)

    public var displayText: String {
        switch self {
        case .unknown: return "尚未检查"
        case .notConfigured(let msg): return msg
        case .checking: return "正在检查连接…"
        case .connected(let msg): return msg
        case .failed(let msg): return "连接失败：\(msg)"
        }
    }
}

public struct PlatformConnectionSummary: Equatable {
    public let whereLine: String
    public let reachLine: String
    public let credentialLine: String

    public init(address: String, hasToken: Bool, status: PlatformConnectionStatus) {
        let trimmed = address.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty {
            self.whereLine = "未连接平台"
        } else if let url = AppSettings(platformBaseURLString: trimmed).validatedBaseURL, let host = url.host {
            self.whereLine = "平台：\(host)"
        } else if let comp = URLComponents(string: trimmed), let host = comp.host, !host.isEmpty {
            self.whereLine = "平台：\(host)"
        } else {
            self.whereLine = "平台：\(trimmed)"
        }
        switch status {
        case .unknown:
            self.reachLine = "尚未检查连接"
        case .notConfigured(let msg):
            self.reachLine = msg
        case .checking:
            self.reachLine = "正在检查连接…"
        case .connected:
            self.reachLine = "已连接，平台可用"
        case .failed(let msg):
            self.reachLine = "连接失败：\(msg)"
        }
        self.credentialLine = hasToken ? "凭证：已保存在本机" : "凭证：未保存"
    }
}
