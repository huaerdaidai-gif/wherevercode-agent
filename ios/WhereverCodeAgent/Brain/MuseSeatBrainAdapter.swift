import Foundation

/// Minimal channel surface used by the seat brain, isolated for deterministic tests.
public protocol MuseSeatChannelPort {
    func postForMuseSeat(channelID: String, text: String, agentID: String) async throws -> String
    func pollForMuseSeat(channelID: String, afterID: String?) async throws -> [ChannelMessage]
}

extension ChannelTransport: MuseSeatChannelPort {
    public func postForMuseSeat(channelID: String, text: String, agentID: String) async throws -> String {
        try await postMessage(channelID: channelID, text: text, mentions: [agentID])
    }

    public func pollForMuseSeat(channelID: String, afterID: String?) async throws -> [ChannelMessage] {
        try await pollMessages(channelID: channelID, afterID: afterID, limit: 50)
    }
}

/// Brain adapter that dispatches each inference request to a configured Muse
/// platform seat via the user's selected platform channel, then waits for that
/// seat's reply. The platform credential remains in the app's existing Keychain.
public final class MuseSeatBrainAdapter: BrainAdapter {
    public static let adapterId = "muse-seat"
    public static let legacyBrainId = "muse-spark"
    public static let extraSeatAgentID = "muse_seat_agent_id"
    public static let defaultTimeoutSeconds: TimeInterval = 180

    private let seatAgentIDProvider: () -> String?
    private let channelIDProvider: () -> String?
    private let channelProvider: () -> MuseSeatChannelPort?
    private let timeoutSeconds: TimeInterval
    private let pollIntervalNanoseconds: UInt64

    public init(
        seatAgentIDProvider: @escaping () -> String?,
        channelIDProvider: @escaping () -> String?,
        channelProvider: @escaping () -> MuseSeatChannelPort?,
        timeoutSeconds: TimeInterval = defaultTimeoutSeconds,
        pollIntervalNanoseconds: UInt64 = 1_500_000_000
    ) {
        self.seatAgentIDProvider = seatAgentIDProvider
        self.channelIDProvider = channelIDProvider
        self.channelProvider = channelProvider
        self.timeoutSeconds = timeoutSeconds
        self.pollIntervalNanoseconds = pollIntervalNanoseconds
    }

    public var adapterId: String { Self.adapterId }
    public var kind: BrainKind { .platformAgent }
    public var label: String { "Muse 席位" }

    public func capabilities() -> BrainCapabilities {
        BrainCapabilities(
            streaming: false,
            toolCalling: true,
            vision: false,
            maxContextTokens: nil,
            notes: "推理经当前平台频道以结构化 mentions 定向派给 Muse 席位；轮询等待席位回复（最长 180 秒）。工具调用由 BrainEngine 在本机执行，受现有工具注册表与审批策略约束。平台凭证沿用本机 Keychain。")
    }

    public func validateCredentials() async -> Result<Void, Error> {
        guard let seat = Self.nonBlank(seatAgentIDProvider()) else {
            return .failure(Self.configError("未配置 Muse 席位 Agent ID：请在大脑设置中填写席位 ID。"))
        }
        guard let channel = Self.nonBlank(channelIDProvider()) else {
            return .failure(Self.configError("尚未选择平台频道：请先在平台设置中选择频道。"))
        }
        guard let transport = channelProvider() else {
            return .failure(Self.configError("平台频道未就绪：请先配置平台地址与凭证。"))
        }
        do {
            _ = try await transport.pollForMuseSeat(channelID: channel, afterID: nil)
            _ = seat
            return .success(())
        } catch {
            return .failure(error)
        }
    }

    public func listModels() async -> Result<[ModelInfo], Error> {
        guard let seat = Self.nonBlank(seatAgentIDProvider()) else {
            return .failure(Self.configError("未配置 Muse 席位 Agent ID。"))
        }
        return .success([ModelInfo(id: seat, displayName: "Muse 席位 · \(seat)")])
    }

    public func chatStream(request: ChatRequest) -> AsyncThrowingStream<BrainEvent, Error> {
        let seatProvider = seatAgentIDProvider
        let channelIDProvider = self.channelIDProvider
        let transportProvider = self.channelProvider
        let timeout = timeoutSeconds
        let pollInterval = pollIntervalNanoseconds

        return AsyncThrowingStream { continuation in
            let task = Task {
                do {
                    guard let seat = Self.nonBlank(seatProvider()) else {
                        throw Self.configError("未配置 Muse 席位 Agent ID。")
                    }
                    guard let channel = Self.nonBlank(channelIDProvider()) else {
                        throw Self.configError("尚未选择平台频道。")
                    }
                    guard let transport = transportProvider() else {
                        throw Self.configError("平台频道未就绪：请检查平台地址与本机凭证。")
                    }
                    let requestID = UUID().uuidString
                    let prompt = try Self.renderPrompt(request, seatAgentID: seat, requestID: requestID)
                    guard prompt.count <= ChannelTransport.maxPostLength else {
                        throw Self.configError("本轮上下文过长（\(prompt.count) 字）；平台频道单条消息上限为 \(ChannelTransport.maxPostLength) 字，请缩短对话后重试。")
                    }

                    // Establish a cursor before posting, so an unrelated earlier
                    // message from the same seat cannot be mistaken for this turn.
                    let baseline = try await transport.pollForMuseSeat(channelID: channel, afterID: nil)
                    let cursor = baseline.last?.id
                    let postedID = try await transport.postForMuseSeat(
                        channelID: channel, text: prompt, agentID: seat)
                    let afterID = postedID.isEmpty ? cursor : postedID

                    let deadline = Date().addingTimeInterval(timeout)
                    while Date() < deadline {
                        try Task.checkCancellation()
                        let messages = try await transport.pollForMuseSeat(
                            channelID: channel, afterID: afterID)
                        if let reply = messages.first(where: { message in
                            Self.isFromSeat(message, seatAgentID: seat)
                                && Self.isCorrelatedReply(
                                    message.replyTo, postedID: postedID, text: message.text, requestID: requestID)
                        }) {
                            try Self.emitReply(reply.text, request: request, continuation: continuation)
                            continuation.finish()
                            return
                        }
                        try await Task.sleep(nanoseconds: pollInterval)
                    }
                    continuation.yield(.error(
                        code: "muse_seat_timeout",
                        message: "Muse 席位在 \(Int(timeout)) 秒内没有回复；请检查席位在线状态、频道成员关系与 mentions 路由。",
                        retryable: true))
                    continuation.yield(.done(finishReason: "error"))
                    continuation.finish()
                } catch is CancellationError {
                    continuation.finish(throwing: CancellationError())
                } catch {
                    let brainError = error as? BrainErrorInfo
                    continuation.yield(.error(
                        code: brainError?.code ?? "muse_seat_dispatch_failed",
                        message: brainError?.message ?? "Muse 席位派发失败：\(error.localizedDescription)",
                        retryable: brainError?.retryable ?? true))
                    continuation.yield(.done(finishReason: "error"))
                    continuation.finish()
                }
            }
            continuation.onTermination = { _ in task.cancel() }
        }
    }

    /// Compact channel-safe packet; tool names are bounded by the platform's
    /// 4,000-character post limit, while the engine remains the authority for
    /// validation, approvals, and execution of all registered tools.
    public static func renderPrompt(
        _ request: ChatRequest,
        seatAgentID: String,
        requestID: String = UUID().uuidString
    ) throws -> String {
        var lines = [
            "[MuseSeatBrain v1] request_id=\(requestID)",
            "You are Muse seat \(seatAgentID). Answer this app inference request.",
            "Return exactly one JSON object with top-level request_id equal to the request_id above in every response: final: {\"type\":\"final\",\"content\":\"...\"}; tool: {\"type\":\"tool_call\",\"id\":\"call-id\",\"name\":\"tool_name\",\"arguments\":{...}}.",
            "Use only listed tool names. Request one tool at a time; after each tool result, continue or return final. Tool calls execute locally under the app's existing approvals.",
        ]

        if !request.tools.isEmpty {
            let compactTools = request.tools.map { tool in
                let description = tool.description
                    .replacingOccurrences(of: "\n", with: " ")
                    .prefix(36)
                return "\(tool.name): \(description)"
            }
            lines.append("TOOLS (name: short purpose): \(compactTools.joined(separator: "; "))")
        }

        let messages = request.messages
        let systemText = messages.filter { $0.role == "system" }
            .map { $0.content.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
            .joined(separator: "\n")
        if !systemText.isEmpty {
            lines.append("SYSTEM: \(systemText)")
        }

        // Keep the most recent exchange and all tool-result pairs. Older
        // history is added only when the request remains under the channel cap.
        let nonSystem = messages.filter { $0.role != "system" }
        let context = nonSystem.suffix(10).map { message -> String in
            var entry = "\(message.role): \(message.content)"
            if let id = message.toolCallId { entry += " [tool_call_id=\(id)]" }
            if let name = message.name { entry += " [name=\(name)]" }
            if !message.toolCalls.isEmpty {
                let calls = message.toolCalls.map {
                    "{\"id\":\"\($0.id)\",\"name\":\"\($0.name)\",\"arguments\":\($0.argumentsJson)}"
                }.joined(separator: ",")
                entry += " [tool_calls=\(calls)]"
            }
            return entry
        }
        lines.append("CONVERSATION:\n" + context.joined(separator: "\n"))
        let prompt = lines.joined(separator: "\n")
        return prompt
    }

    private static func isCorrelatedReply(
        _ replyTo: String?,
        postedID: String,
        text: String,
        requestID: String
    ) -> Bool {
        let echoedRequestID = echoedRequestID(in: text)
        if let echoedRequestID, echoedRequestID != requestID { return false }
        let hasPostedID = !postedID.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        if hasPostedID {
            return replyTo == postedID || (replyTo == nil && echoedRequestID == requestID)
        }
        return replyTo == nil && echoedRequestID == requestID
    }

    private static func echoedRequestID(in raw: String) -> String? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        let body = trimmed.hasPrefix("```")
            ? trimmed
                .replacingOccurrences(of: #"^```(?:json)?\s*"#, with: "", options: .regularExpression)
                .replacingOccurrences(of: #"\s*```$"#, with: "", options: .regularExpression)
                .trimmingCharacters(in: .whitespacesAndNewlines)
            : trimmed
        guard let data = body.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let requestID = object["request_id"] as? String,
              !requestID.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        return requestID
    }

    private static func emitReply(
        _ raw: String,
        request: ChatRequest,
        continuation: AsyncThrowingStream<BrainEvent, Error>.Continuation
    ) throws {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        let body: String
        if trimmed.hasPrefix("```") {
            body = trimmed
                .replacingOccurrences(of: #"^```(?:json)?\s*"#, with: "", options: .regularExpression)
                .replacingOccurrences(of: #"\s*```$"#, with: "", options: .regularExpression)
                .trimmingCharacters(in: .whitespacesAndNewlines)
        } else {
            body = trimmed
        }
        guard let data = body.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let type = object["type"] as? String else {
            continuation.yield(.textDelta(raw))
            continuation.yield(.done(finishReason: "stop"))
            return
        }
        if type == "tool_call" || type == "tool_use" {
            guard let name = object["name"] as? String,
                  request.tools.contains(where: { $0.name == name }) else {
                throw BrainErrorInfo(
                    code: "muse_seat_tool_not_allowed",
                    message: "Muse 席位返回了未注册的工具名，已由本机工具注册表拒绝。",
                    retryable: false)
            }
            let args = (object["arguments"] as? [String: Any])
                ?? (object["input"] as? [String: Any]) ?? [:]
            let jsonArgs = args.mapValues { JSONValue(anyObject: $0) }
            let id = (object["id"] as? String).flatMap { $0.isEmpty ? nil : $0 }
                ?? "muse-seat-\(UUID().uuidString)"
            continuation.yield(.toolCall(BrainToolCall(id: id, name: name, args: jsonArgs)))
            continuation.yield(.done(finishReason: "tool_calls"))
            return
        }
        let text = (object["content"] as? String) ?? (object["text"] as? String) ?? raw
        continuation.yield(.textDelta(text))
        continuation.yield(.done(finishReason: "stop"))
    }

    private static func isFromSeat(_ message: ChannelMessage, seatAgentID: String) -> Bool {
        message.agentId == seatAgentID
            || message.agentName.compare(seatAgentID, options: [.caseInsensitive, .diacriticInsensitive]) == .orderedSame
    }

    private static func configError(_ message: String) -> BrainErrorInfo {
        BrainErrorInfo(code: "muse_seat_not_configured", message: message, retryable: false)
    }

    private static func nonBlank(_ value: String?) -> String? {
        guard let value else { return nil }
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? nil : trimmed
    }
}
