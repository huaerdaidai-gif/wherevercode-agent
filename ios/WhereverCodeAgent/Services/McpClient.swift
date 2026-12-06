// WhereverCode Agent — iOS MVP
//
// Minimal MCP client for the V5 platform endpoint.
//
// Protocol (verified against the live server, 2026-11-13):
// - POST `{base}/api/open/v1/mcp`, JSON-RPC 2.0 `tools/call`.
// - Request: `{"jsonrpc":"2.0","id":"<uuid>","method":"tools/call",
//   "params":{"name":<tool>,"arguments":{...}}}`.
// - Response envelope: `{"jsonrpc":"2.0","result":{"content":
//   [{"type":"text","text":"{...tool JSON...}"}],"isError":false}}`.
//   A tool-level failure arrives as `result.isError == true` with the
//   reason in `content[0].text`; an unknown tool is NOT a JSON-RPC
//   error, it is `isError:true`.
// - `tools/list` returns the tool list the same way.
//
// Security rules enforced here:
// - The Bearer token goes ONLY in the `Authorization` header, never in
//   the URL, the body or any error/log string.
// - TLS uses the system trust store with hostname validation
//   (URLSession default). No custom trust evaluation, no ATS bypass,
//   no self-signed certificates.
// - A `User-Agent` identifying this app is sent: the platform sits
//   behind Cloudflare, which blocks requests without one.

import Foundation

public enum McpError: Error, LocalizedError, Equatable {
    case notConfigured(String)
    case transport(String)
    case serverError(String)
    case unparsableResponse

    public var message: String {
        switch self {
        case .notConfigured(let detail): return detail
        case .transport(let detail): return detail
        case .serverError(let detail): return detail
        case .unparsableResponse: return "平台返回了无法解析的响应。"
        }
    }

    public var errorDescription: String? { message }
}

/// Builds and executes MCP `tools/call` requests. The token is supplied
/// per call by `tokenProvider` and is never retained or logged.
public struct McpClient {
    public static let userAgent = "WhereverCode-iOS/1.2 (WhereverCodeAgent)"

    private let endpoint: URL
    private let tokenProvider: () -> String?
    private let session: URLSession
    /// 本地优先路由（频道三层一期·本地层）：非空时请求不走网络，
    /// 请求体在进程内直交本地平台处理（见 LocalPlatform），响应体
    /// 仍走与远程完全相同的解信封路径。远程客户端恒为 nil。
    private let localHandler: ((Data, String) throws -> Data)?

    public init(
        endpoint: URL,
        tokenProvider: @escaping () -> String?,
        session: URLSession = .shared,
        localHandler: ((Data, String) throws -> Data)? = nil
    ) {
        self.endpoint = endpoint
        self.tokenProvider = tokenProvider
        self.session = session
        self.localHandler = localHandler
    }

    /// Build the JSON-RPC request body for one `tools/call`.
    /// Public and pure so tests can assert its shape without networking.
    public static func toolsCallBody(id: String, name: String, arguments: [String: Any]) -> [String: Any] {
        [
            "jsonrpc": "2.0",
            "id": id,
            "method": "tools/call",
            "params": ["name": name, "arguments": arguments] as [String: Any],
        ]
    }

    /// Call one tool and return its decoded result dictionary.
    public func callTool(name: String, arguments: [String: Any] = [:]) async throws -> [String: Any] {
        guard let token = tokenProvider(), !token.isEmpty else {
            throw McpError.notConfigured("未配置平台 Agent 凭证：请先在设置里保存 Token。")
        }
        let body = Self.toolsCallBody(id: UUID().uuidString, name: name, arguments: arguments)
        let bodyData: Data
        do {
            bodyData = try JSONSerialization.data(withJSONObject: body)
        } catch {
            throw McpError.transport("无法构造请求。")
        }
        if let localHandler {
            let responseData = try localHandler(bodyData, token)
            return try Self.unwrapToolResult(data: responseData)
        }
        var request = URLRequest(url: endpoint)
        request.httpMethod = "POST"
        request.httpBody = bodyData
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        request.setValue(Self.userAgent, forHTTPHeaderField: "User-Agent")
        request.timeoutInterval = 60

        let data: Data
        let response: URLResponse
        do {
            (data, response) = try await session.data(for: request)
        } catch {
            // Never include the token or the request in the message.
            throw McpError.transport("网络请求失败：\(shortError(error))")
        }
        if let http = response as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
            throw Self.httpError(statusCode: http.statusCode, body: data)
        }
        return try Self.unwrapToolResult(data: data)
    }

    /// 打开平台监督事件流（`GET /api/open/v1/supervision/events`，SSE）。
    /// 本地平台或无效端点返回 nil，由监督页自动回退现行快照轮询。
    public func openSupervisionEventStream(
        afterSeq: Int64 = 0,
        projectID: String? = nil
    ) -> AsyncStream<SupervisionStreamSignal>? {
        if localHandler != nil || SupervisionEventStreamURL.isLocalOnlyEndpoint(endpoint) {
            return nil
        }
        guard let streamURL = SupervisionEventStreamURL.build(
            fromMCPEndpoint: endpoint,
            afterSeq: afterSeq,
            projectID: projectID
        ) else {
            return nil
        }
        let session = self.session
        let tokenProvider = self.tokenProvider
        return AsyncStream { continuation in
            let task = Task {
                guard let token = tokenProvider(), !token.isEmpty else {
                    continuation.yield(.closed(.unauthorized))
                    continuation.finish()
                    return
                }
                var request = URLRequest(url: streamURL)
                request.httpMethod = "GET"
                request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
                request.setValue("text/event-stream", forHTTPHeaderField: "Accept")
                request.setValue("no-cache", forHTTPHeaderField: "Cache-Control")
                request.setValue(Self.userAgent, forHTTPHeaderField: "User-Agent")
                request.timeoutInterval = 45

                do {
                    let (bytes, response) = try await session.bytes(for: request)
                    guard let http = response as? HTTPURLResponse else {
                        continuation.yield(.closed(.disconnected))
                        continuation.finish()
                        return
                    }
                    switch http.statusCode {
                    case 404, 405, 501:
                        continuation.yield(.closed(.unsupported))
                        continuation.finish()
                        return
                    case 401, 403:
                        continuation.yield(.closed(.unauthorized))
                        continuation.finish()
                        return
                    case 200:
                        break
                    default:
                        continuation.yield(.closed(.disconnected))
                        continuation.finish()
                        return
                    }
                    let contentType = (http.value(forHTTPHeaderField: "Content-Type") ?? "").lowercased()
                    if !contentType.isEmpty && !contentType.contains("text/event-stream") {
                        continuation.yield(.closed(.unsupported))
                        continuation.finish()
                        return
                    }

                    // 逐字节切行（保留空行以触发 SSE 帧边界；AsyncBytes.lines 会吞掉空行）。
                    var parser = SupervisionSseParser()
                    var lineBuffer: [UInt8] = []
                    lineBuffer.reserveCapacity(256)
                    for try await byte in bytes {
                        if Task.isCancelled { break }
                        if byte == 0x0A { // '\n'
                            let line = String(decoding: lineBuffer, as: UTF8.self)
                            lineBuffer.removeAll(keepingCapacity: true)
                            if let event = parser.feedLine(line) {
                                continuation.yield(.event(event))
                            }
                        } else {
                            lineBuffer.append(byte)
                        }
                    }
                    if !Task.isCancelled {
                        if !lineBuffer.isEmpty {
                            let tail = String(decoding: lineBuffer, as: UTF8.self)
                            if let event = parser.feedLine(tail) {
                                continuation.yield(.event(event))
                            }
                        }
                        if let event = parser.flush() {
                            continuation.yield(.event(event))
                        }
                        continuation.yield(.closed(.disconnected))
                    }
                } catch is CancellationError {
                    // 页面不可见或主动取消，不发出断线信号。
                } catch {
                    if !Task.isCancelled {
                        continuation.yield(.closed(.disconnected))
                    }
                }
                continuation.finish()
            }
            continuation.onTermination = { _ in
                task.cancel()
            }
        }
    }

    /// List the tools the server exposes (`tools/list`). Used by the
    /// Settings connection test; returns the tool names.
    public func listToolNames() async throws -> [String] {
        guard let token = tokenProvider(), !token.isEmpty else {
            throw McpError.notConfigured("未配置平台 Agent 凭证：请先在设置里保存 Token。")
        }
        let body: [String: Any] = [
            "jsonrpc": "2.0",
            "id": UUID().uuidString,
            "method": "tools/list",
            "params": [String: Any](),
        ]
        let bodyData = try JSONSerialization.data(withJSONObject: body)
        let data: Data
        if let localHandler {
            data = try localHandler(bodyData, token)
        } else {
            var request = URLRequest(url: endpoint)
            request.httpMethod = "POST"
            request.httpBody = bodyData
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.setValue("application/json", forHTTPHeaderField: "Accept")
            request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
            request.setValue(Self.userAgent, forHTTPHeaderField: "User-Agent")
            request.timeoutInterval = 30
            let response: URLResponse
            do {
                (data, response) = try await session.data(for: request)
            } catch {
                throw McpError.transport("网络请求失败：\(shortError(error))")
            }
            if let http = response as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
                throw Self.httpError(statusCode: http.statusCode, body: data)
            }
        }
        let json = try Self.decodeJSON(data)
        guard let result = json["result"] as? [String: Any],
              let tools = result["tools"] as? [[String: Any]] else {
            throw McpError.unparsableResponse
        }
        return tools.compactMap { $0["name"] as? String }
    }

    /// Unwrap one MCP envelope into the tool's result dictionary.
    /// Public and pure so tests can cover it without networking.
    public static func unwrapToolResult(data: Data) throws -> [String: Any] {
        let json = try decodeJSON(data)
        if let error = json["error"] as? [String: Any] {
            let detail = (error["message"] as? String ?? "平台调用失败")
            throw McpError.serverError(String(detail.prefix(300)))
        }
        let result = (json["result"] as? [String: Any]) ?? json
        if result["isError"] as? Bool == true {
            let detail = firstContentText(result) ?? "平台调用失败"
            throw McpError.serverError(String(detail.prefix(300)))
        }
        guard let text = firstContentText(result), !text.isEmpty else {
            throw McpError.unparsableResponse
        }
        guard let toolJSON = try? JSONSerialization.jsonObject(with: Data(text.utf8)),
              let dict = toolJSON as? [String: Any] else {
            throw McpError.unparsableResponse
        }
        return dict
    }

    /// Build the error for a non-2xx HTTP response, including the
    /// platform's own response body when it sent one (truncated).
    /// Showing only "HTTP 401" hides the server's real reason; the
    /// body is the platform's error text, never our token (the
    /// server does not echo request headers back).
    public static func httpError(statusCode: Int, body: Data) -> McpError {
        let text = String(data: body, encoding: .utf8)?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        guard !text.isEmpty else {
            return .transport("平台返回 HTTP \(statusCode)")
        }
        // 平台的错误体常是整段 JSON-RPC 信封：只取里面的人话
        // （result.content 的 text 或 error.message），不把协议
        // 报文整段糊到用户界面上（2026-11-28 Funk 真机反馈）。
        if let human = humanErrorText(fromBody: text) {
            return .transport("平台返回 HTTP \(statusCode)：\(human)")
        }
        return .transport("平台返回 HTTP \(statusCode)：\(String(text.prefix(200)))")
    }

    /// Extract the human sentence from a platform error body, when
    /// the body is a JSON envelope. Returns nil for plain-text
    /// bodies (the caller then shows the text itself, truncated).
    public static func humanErrorText(fromBody text: String) -> String? {
        guard let data = text.data(using: .utf8),
              let json = try? JSONSerialization.jsonObject(with: data),
              let dict = json as? [String: Any] else {
            return nil
        }
        if let error = dict["error"] as? [String: Any],
           let message = error["message"] as? String, !message.isEmpty {
            return String(message.prefix(200))
        }
        if let result = dict["result"] as? [String: Any],
           let content = result["content"] as? [[String: Any]] {
            for item in content where item["type"] as? String == "text" {
                if let value = item["text"] as? String, !value.isEmpty {
                    return String(value.prefix(200))
                }
            }
        }
        return nil
    }

    // MARK: - Private helpers

    private static func decodeJSON(_ data: Data) throws -> [String: Any] {
        guard let json = try? JSONSerialization.jsonObject(with: data),
              let dict = json as? [String: Any] else {
            throw McpError.unparsableResponse
        }
        return dict
    }

    private static func firstContentText(_ result: [String: Any]) -> String? {
        guard let content = result["content"] as? [[String: Any]],
              let first = content.first else { return nil }
        return first["text"] as? String
    }

    /// Short, token-free description of a transport error.
    private func shortError(_ error: Error) -> String {
        let description = (error as NSError).localizedDescription
        return String(description.prefix(200))
    }
}

// MARK: - Platform token issuance (`issue_agent_token`)

/// Outcome of one issuance attempt, mirroring Android's
/// `IssueTokenResult`. On success the token value exists ONLY in
/// this value, in memory: the caller (AppState) writes it straight
/// to the Keychain as the app's own platform credential and drops
/// it. It is never shown in the UI, never logged, never stored
/// anywhere else.
public enum IssueTokenResult: Equatable {
    case issued(token: String, tokenId: String, agentId: String, name: String)
    case failed(String)
}

/// Issues a platform token through the platform's owner tool
/// `issue_agent_token` — the same tool name, parameters and error
/// semantics as the Android app's `PlatformTokenIssuer`:
///
/// - The call is authorized by the app's EXISTING platform
///   credential (fetched fresh from the Keychain per call by
///   `McpClient`). The tool is owner-only: the server answers a
///   non-owner call with "未知工具", exactly like a missing tool,
///   so the error mapping below never claims which of the two it
///   was.
/// - The target agent must already exist and be enabled on the
///   platform; the issued token inherits that agent's scope.
/// - The server stores only a hash; the plaintext exists once, in
///   this call's response.
public struct PlatformTokenIssuer {
    /// Server-side owner tool name.
    public static let toolName = "issue_agent_token"
    /// Default issuance target (same default as Android).
    public static let defaultAgentID = "chatgpt"
    /// Default token label (same default as Android).
    public static let defaultName = "App 生成"
    /// Server-side name limit for `create_agent_token`.
    public static let maxNameChars = 100

    private let callTool: (String, [String: Any]) async throws -> [String: Any]

    public init(callTool: @escaping (String, [String: Any]) async throws -> [String: Any]) {
        self.callTool = callTool
    }

    /// Issue a token for `agentId` labelled `name`. Input problems
    /// are rejected locally with Android's exact messages and never
    /// reach the network.
    public func issueToken(agentId: String, name: String) async -> IssueTokenResult {
        let target = agentId.trimmingCharacters(in: .whitespacesAndNewlines)
        let label = name.trimmingCharacters(in: .whitespacesAndNewlines)
        if target.isEmpty {
            return .failed("Agent ID 不能为空（如 chatgpt）。")
        }
        if target.range(of: "^[A-Za-z0-9_-]{1,120}$", options: .regularExpression) == nil {
            return .failed("Agent ID 只能用字母、数字、横杠和下划线。")
        }
        if label.isEmpty {
            return .failed("令牌名称不能为空。")
        }
        if label.count > Self.maxNameChars {
            return .failed("令牌名称不能超过 \(Self.maxNameChars) 字。")
        }
        let result: [String: Any]
        do {
            result = try await callTool(Self.toolName, ["agent_id": target, "name": label])
        } catch {
            return .failed(Self.mapError(error))
        }
        let token = stringField(result, keys: ["token"]) ?? ""
        if token.isEmpty {
            return .failed("平台没有返回令牌（签发失败）。")
        }
        return .issued(
            token: token,
            tokenId: stringField(result, keys: ["token_id"]) ?? "",
            agentId: stringField(result, keys: ["agent_id"]) ?? target,
            name: stringField(result, keys: ["name"]) ?? label
        )
    }

    /// Translate a transport/platform error into user-readable text,
    /// mirroring Android's `PlatformTokenIssuer.mapError`. The
    /// not-configured wording names the credential field of the
    /// Settings 「平台连接」 section — the iOS counterpart of
    /// Android's platform-agent form, whose credential field is
    /// where a platform-issued credential is entered; every other
    /// message is Android's. Failure text never contains a token
    /// value.
    public static func mapError(_ error: Error) -> String {
        let raw = ((error as? McpError)?.message ?? (error as NSError).localizedDescription)
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let message = raw.isEmpty ? "签发失败" : raw
        if message.contains("未配置平台 Agent 凭证") || message.contains("未配置平台凭证") {
            return "未连接平台：本 App 还没有平台凭证。请先在设置的「平台连接」里填入 App 的平台凭证（由平台管理员签发），之后即可在这里生成新令牌。"
        }
        if message.contains("未知工具") {
            return "签发失败：平台端点不支持签发令牌，或当前平台凭证没有 owner 权限。" +
                "请确认服务端已更新（issue_agent_token 工具）且 App 的平台凭证是 owner 权限。"
        }
        if message.contains("不存在") {
            return "签发失败：\(message)"
        }
        return "签发失败：\(String(message.prefix(200)))"
    }
}
