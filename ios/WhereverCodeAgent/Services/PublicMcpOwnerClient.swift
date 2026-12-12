// WhereverCode Agent — iOS
//
// 公开 MCP「已连接应用」owner API 客户端：接服务端
// /api/open/v1/public-mcp/*（handle_owner_api），用 App 既有平台
// 连接（settings.validatedBaseURL + Keychain 里的 owner 令牌），
// 不新造连接方式、不让用户填地址或 Token。
//
// 诚实口径：服务端错误原样透出（error code + message），不把
// 失败说成成功；未配置远程平台时明确报错，不回落本地账本冒充。

import Foundation

// MARK: - 模型

/// 公开范围（与服务端 PUBLIC_SCOPES 同名）。
public enum PublicMcpScope {
    public static let read = "wherevercode.read"
    public static let messagesRead = "wherevercode.messages.read"

    public static func label(for scope: String) -> String {
        switch scope {
        case read: return "只读（项目 / Agent / 频道 / 任务）"
        case messagesRead: return "读取频道消息"
        default: return scope
        }
    }
}

public struct PublicMcpPendingRequest: Decodable, Identifiable, Equatable, Sendable {
    public let id: String
    public let clientID: String
    public let clientName: String
    public let clientVerified: Bool
    public let callbackHost: String
    public let requestedScopes: [String]
    public let createdAt: Double
    public let expiresAt: Double

    enum CodingKeys: String, CodingKey {
        case id
        case clientID = "client_id"
        case clientName = "client_name"
        case clientVerified = "client_verified"
        case callbackHost = "callback_host"
        case requestedScopes = "requested_scopes"
        case createdAt = "created_at"
        case expiresAt = "expires_at"
    }

    /// 客户端显示名：服务端没给名字时退回 client_id，不编名字。
    public var displayName: String {
        clientName.isEmpty ? clientID : clientName
    }

    public var requestsMessagesRead: Bool {
        requestedScopes.contains(PublicMcpScope.messagesRead)
    }
}

public struct PublicMcpAuthorization: Decodable, Identifiable, Equatable, Sendable {
    public let id: String
    public let clientID: String
    public let clientName: String
    public let clientVerified: Bool
    public let callbackHost: String
    public let grantedScopes: [String]
    public let channelIDs: [String]
    public let status: String
    public let createdAt: Double
    public let decidedAt: Double?
    public let lastUsedAt: Double?
    public let revokedAt: Double?

    enum CodingKeys: String, CodingKey {
        case id
        case clientID = "client_id"
        case clientName = "client_name"
        case clientVerified = "client_verified"
        case callbackHost = "callback_host"
        case grantedScopes = "granted_scopes"
        case channelIDs = "channel_ids"
        case status
        case createdAt = "created_at"
        case decidedAt = "decided_at"
        case lastUsedAt = "last_used_at"
        case revokedAt = "revoked_at"
    }

    public var displayName: String {
        clientName.isEmpty ? clientID : clientName
    }

    /// 状态中文映射；未知状态原样显示，不猜。
    public var statusLabel: String {
        switch status {
        case "approved": return "已批准，等待客户端完成连接"
        case "code_issued": return "已批准，等待客户端完成连接"
        case "active": return "已连接"
        case "revoked": return "已撤销"
        default: return status
        }
    }

    public var isRevoked: Bool { status == "revoked" }
}

// MARK: - 错误

public struct PublicMcpOwnerError: Error, Equatable, Sendable {
    public let message: String
    public init(message: String) { self.message = message }
}

// MARK: - 客户端

public struct PublicMcpOwnerClient {
    public let baseURL: URL
    private let tokenProvider: () -> String?
    private let session: URLSession

    public init(
        baseURL: URL,
        tokenProvider: @escaping () -> String?,
        session: URLSession = .shared
    ) {
        self.baseURL = baseURL
        self.tokenProvider = tokenProvider
        self.session = session
    }

    // 请求构造（纯函数，单测覆盖）。

    public func makeRequest(
        method: String, path: String, jsonBody: [String: Any]? = nil
    ) throws -> URLRequest {
        var url = baseURL
        for component in path.split(separator: "/") {
            url = url.appendingPathComponent(String(component))
        }
        var request = URLRequest(url: url)
        request.httpMethod = method
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        if let credential = tokenProvider()?
            .trimmingCharacters(in: .whitespacesAndNewlines),
           !credential.isEmpty {
            request.setValue(
                "Bearer " + credential, forHTTPHeaderField: "Authorization")
        }
        if let jsonBody {
            request.setValue(
                "application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = try JSONSerialization.data(
                withJSONObject: jsonBody)
        }
        return request
    }

    /// 批准请求体：默认只给 read；机主勾选且客户端确实申请了
    /// messages.read 时才带上。匹配码原样发送（服务端做哈希比对）。
    public static func approveBody(
        matchingCode: String,
        requestedScopes: [String],
        grantMessagesRead: Bool
    ) -> [String: Any] {
        var scopes: [String] = []
        if requestedScopes.contains(PublicMcpScope.read) {
            scopes.append(PublicMcpScope.read)
        }
        if grantMessagesRead,
           requestedScopes.contains(PublicMcpScope.messagesRead) {
            scopes.append(PublicMcpScope.messagesRead)
        }
        if scopes.isEmpty { scopes = requestedScopes }
        return [
            "matching_code": matchingCode
                .trimmingCharacters(in: .whitespacesAndNewlines),
            "scopes": scopes,
        ]
    }

    // 响应解析（纯函数，单测覆盖）。

    private struct Envelope<T: Decodable>: Decodable {
        let ok: Bool
        let requests: T?
        let authorizations: T?
        let expiresAt: Double?
        enum CodingKeys: String, CodingKey {
            case ok, requests, authorizations
            case expiresAt = "expires_at"
        }
    }

    private struct ErrorEnvelope: Decodable {
        let ok: Bool?
        let error: String?
        let message: String?
    }

    /// 非 2xx 或 ok=false 时把服务端 error/message 原样抛出。
    public static func checkOK(data: Data, statusCode: Int) throws {
        if (200..<300).contains(statusCode) {
            if let envelope = try? JSONDecoder().decode(
                ErrorEnvelope.self, from: data), envelope.ok == false {
                throw PublicMcpOwnerError(
                    message: envelope.message ?? envelope.error
                        ?? "服务端返回失败（HTTP \(statusCode)）。")
            }
            return
        }
        if let envelope = try? JSONDecoder().decode(
            ErrorEnvelope.self, from: data),
           envelope.message != nil || envelope.error != nil {
            let detail = [envelope.error, envelope.message]
                .compactMap { $0 }.joined(separator: "：")
            throw PublicMcpOwnerError(
                message: "服务端拒绝（HTTP \(statusCode)）：\(detail)")
        }
        throw PublicMcpOwnerError(
            message: "服务端返回 HTTP \(statusCode)，未完成。")
    }

    public static func parsePendingRequests(
        data: Data, statusCode: Int
    ) throws -> [PublicMcpPendingRequest] {
        try checkOK(data: data, statusCode: statusCode)
        let envelope = try JSONDecoder().decode(
            Envelope<[PublicMcpPendingRequest]>.self, from: data)
        return envelope.requests ?? []
    }

    public static func parseAuthorizations(
        data: Data, statusCode: Int
    ) throws -> [PublicMcpAuthorization] {
        try checkOK(data: data, statusCode: statusCode)
        let envelope = try JSONDecoder().decode(
            Envelope<[PublicMcpAuthorization]>.self, from: data)
        return envelope.authorizations ?? []
    }

    public static func parsePairingWindowExpiry(
        data: Data, statusCode: Int
    ) throws -> Double {
        try checkOK(data: data, statusCode: statusCode)
        let envelope = try JSONDecoder().decode(
            Envelope<[String]>.self, from: data)
        guard let expiresAt = envelope.expiresAt else {
            throw PublicMcpOwnerError(message: "服务端未返回配对窗口到期时间。")
        }
        return expiresAt
    }

    // 网络调用。

    private func perform(
        _ request: URLRequest
    ) async throws -> (Data, Int) {
        do {
            let (data, response) = try await session.data(for: request)
            let status = (response as? HTTPURLResponse)?.statusCode ?? 0
            return (data, status)
        } catch let error as PublicMcpOwnerError {
            throw error
        } catch {
            throw PublicMcpOwnerError(
                message: "连不上平台：\(error.localizedDescription)")
        }
    }

    /// 开启限时配对窗口，返回到期时间（epoch 秒）。
    public func openPairingWindow(seconds: Int = 300) async throws -> Double {
        let request = try makeRequest(
            method: "POST",
            path: "api/open/v1/public-mcp/pairing-window",
            jsonBody: ["seconds": seconds])
        let (data, status) = try await perform(request)
        return try Self.parsePairingWindowExpiry(data: data, statusCode: status)
    }

    public func pairingWindowExpiry() async throws -> Double {
        let request = try makeRequest(
            method: "GET",
            path: "api/open/v1/public-mcp/pairing-window")
        let (data, status) = try await perform(request)
        return try Self.parsePairingWindowExpiry(data: data, statusCode: status)
    }

    public func pendingRequests() async throws -> [PublicMcpPendingRequest] {
        let request = try makeRequest(
            method: "GET",
            path: "api/open/v1/public-mcp/authorization-requests")
        let (data, status) = try await perform(request)
        return try Self.parsePendingRequests(data: data, statusCode: status)
    }

    public func approve(
        request pending: PublicMcpPendingRequest,
        matchingCode: String,
        grantMessagesRead: Bool
    ) async throws {
        let body = Self.approveBody(
            matchingCode: matchingCode,
            requestedScopes: pending.requestedScopes,
            grantMessagesRead: grantMessagesRead)
        let request = try makeRequest(
            method: "POST",
            path: "api/open/v1/public-mcp/authorization-requests/"
                + pending.id + "/approve",
            jsonBody: body)
        let (data, status) = try await perform(request)
        try Self.checkOK(data: data, statusCode: status)
    }

    public func deny(requestID: String) async throws {
        let request = try makeRequest(
            method: "POST",
            path: "api/open/v1/public-mcp/authorization-requests/"
                + requestID + "/deny",
            jsonBody: [:])
        let (data, status) = try await perform(request)
        try Self.checkOK(data: data, statusCode: status)
    }

    public func authorizations() async throws -> [PublicMcpAuthorization] {
        let request = try makeRequest(
            method: "GET",
            path: "api/open/v1/public-mcp/authorizations")
        let (data, status) = try await perform(request)
        return try Self.parseAuthorizations(data: data, statusCode: status)
    }

    public func cleanupAuthorizations() async throws {
        let request = try makeRequest(
            method: "POST",
            path: "api/open/v1/public-mcp/authorizations/cleanup",
            jsonBody: [:])
        let (data, status) = try await perform(request)
        try Self.checkOK(data: data, statusCode: status)
    }

    public func revoke(authorizationID: String) async throws {
        let request = try makeRequest(
            method: "POST",
            path: "api/open/v1/public-mcp/authorizations/"
                + authorizationID + "/revoke",
            jsonBody: [:])
        let (data, status) = try await perform(request)
        try Self.checkOK(data: data, statusCode: status)
    }
}
