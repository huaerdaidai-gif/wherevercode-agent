import XCTest
@testable import WhereverCodeAgent

final class GrokMuseAdapterTests: XCTestCase {

    private final class GrokStore: GrokCredentialStore {
        var key: String?
        func saveApiKey(_ apiKey: String) { key = apiKey }
        func loadApiKey() -> String? { key }
        func clearApiKey() { key = nil }
    }

    private final class FakeConnection: DeepSeekConnection {
        let statusCode: Int = 200
        let lines: [String]
        init(lines: [String]) { self.lines = lines }
        func bodyLines() -> AsyncThrowingStream<String, Error> {
            let lines = self.lines
            return AsyncThrowingStream { continuation in
                for line in lines { continuation.yield(line) }
                continuation.finish()
            }
        }
        func readBodyText() async throws -> String { "{\"data\":[{\"id\":\"m1\"}]}" }
        func readErrorBody() async -> String? { nil }
    }

    private final class FakeTransport: GenericOpenAiTransport {
        var connection: DeepSeekConnection?
        var lastUrl: String?
        func post(url: String, apiKey: String, requestBody: String) async throws -> DeepSeekConnection {
            lastUrl = url
            return connection ?? FakeConnection(lines: [])
        }
        func get(url: String, apiKey: String) async throws -> DeepSeekConnection {
            lastUrl = url
            return FakeConnection(lines: [])
        }
    }
    private final class FakeMuseChannel: MuseSeatChannelPort {
        var postedAgentID: String?
        var postedChannelID: String?
        var postedText: String?
        var replyText: String
        var replyAgentID: String
        var polls: [(String, String?)] = []
        private let replyTo: String?
        private let postedID: String
        private let earlierReplies: [(String, String?)]

        init(
            replyText: String,
            replyAgentID: String,
            replyTo: String? = "request-message",
            postedID: String = "request-message",
            earlierReplies: [(String, String?)] = []
        ) {
            self.replyText = replyText
            self.replyAgentID = replyAgentID
            self.replyTo = replyTo
            self.postedID = postedID
            self.earlierReplies = earlierReplies
        }

        func postForMuseSeat(channelID: String, text: String, agentID: String) async throws -> String {
            postedChannelID = channelID
            postedText = text
            postedAgentID = agentID
            return postedID
        }

        func pollForMuseSeat(channelID: String, afterID: String?) async throws -> [ChannelMessage] {
            polls.append((channelID, afterID))
            guard afterID != nil else {
                return [ChannelMessage(id: "baseline", agentId: "", agentName: "", text: "", replyTo: nil)]
            }
            let requestID: String = {
                guard let postedText, let marker = postedText.range(of: "request_id=") else { return "" }
                let remainder = postedText[marker.upperBound...]
                return String(remainder.prefix { $0.isLetter || $0.isNumber || $0 == "-" })
            }()
            let earlier = earlierReplies.enumerated().map { index, item in
                ChannelMessage(
                    id: "interleaved-\(index)", agentId: replyAgentID, agentName: replyAgentID,
                    text: item.0.replacingOccurrences(of: "__REQUEST_ID__", with: requestID), replyTo: item.1)
            }
            let reply = ChannelMessage(
                id: "reply-message", agentId: replyAgentID, agentName: replyAgentID,
                text: replyText.replacingOccurrences(of: "__REQUEST_ID__", with: requestID), replyTo: replyTo)
            return earlier + [reply]
        }
    }

    private func collect(_ stream: AsyncThrowingStream<BrainEvent, Error>) async -> [BrainEvent] {
        var events: [BrainEvent] = []
        do {
            for try await event in stream { events.append(event) }
        } catch {
            XCTFail("adapter stream should not throw: \(error)")
        }
        return events
    }

    private var sseLines: [String] {
        [
            "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"},\"finish_reason\":null}]}",
            "",
            "data: [DONE]",
        ]
    }

    func testGrokAdapter() async {
        let store = GrokStore()
        let transport = FakeTransport()
        let adapter = GrokBrainAdapter(
            credentialStore: store,
            configuredModelProvider: { "grok-4.7" },
            apiClient: GenericOpenAiApiClient(transport: transport))
        XCTAssertEqual(adapter.adapterId, "model-api-grok")
        XCTAssertEqual(adapter.label, "Grok")
        XCTAssertEqual(adapter.capabilities().vision, true)
        XCTAssertTrue(adapter.capabilities().notes.contains("不是 Grok Bot 本人"))
        XCTAssertTrue(adapter.capabilities().notes.contains("代码不许下到 Grok Bot"))

        var events = await collect(adapter.chatStream(request: ChatRequest(
            messages: [ChatMessage(role: "user", content: "在吗")], model: "")))
        XCTAssertEqual(events, [
            .error(code: "not_configured",
                   message: "未配置 Grok API Key：请在设置里填写你自己的 xAI API Key（只存本机 Keystore，绝不发给任何人）。",
                   retryable: false),
            .done(finishReason: "error"),
        ])

        store.key = "xai-test"
        transport.connection = FakeConnection(lines: sseLines)
        events = await collect(adapter.chatStream(request: ChatRequest(
            messages: [ChatMessage(role: "user", content: "在吗")], model: "")))
        XCTAssertEqual(events, [.textDelta("你好"), .done(finishReason: "stop")])
        XCTAssertEqual(transport.lastUrl, "https://api.x.ai/v1/chat/completions")
    }

    func testMuseSeatTransportUsesStructuredMentionForRequestedSeat() async throws {
        var capturedToolName: String?
        var capturedArguments: [String: Any] = [:]
        let client = McpClient(
            endpoint: URL(string: "https://platform.example/mcp")!,
            tokenProvider: { "local-test-token" },
            localHandler: { data, _ in
                let body = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
                let params = try XCTUnwrap(body["params"] as? [String: Any])
                capturedToolName = params["name"] as? String
                capturedArguments = params["arguments"] as? [String: Any] ?? [:]
                return try JSONSerialization.data(withJSONObject: [
                    "jsonrpc": "2.0", "id": body["id"] ?? "test",
                    "result": ["structuredContent": ["id": "posted-message"]],
                ])
            })
        let channel = ChannelTransport(client: client)
        let id = try await channel.postForMuseSeat(
            channelID: "channel-42", text: "dispatch", agentID: "muse-seat-7")

        XCTAssertEqual(id, "posted-message")
        XCTAssertEqual(capturedToolName, "agent_channel_post")
        XCTAssertEqual(capturedArguments["channel_id"] as? String, "channel-42")
        XCTAssertEqual(capturedArguments["mentions"] as? [String], ["muse-seat-7"])
    }

    func testMuseSeatAdapterDispatchesToConfiguredSeatAndParsesWhitelistedToolCall() async {
        let seatID = "muse-seat-7"
        let toolReply = #"{"type":"tool_call","id":"call-1","name":"read_file","arguments":{"path":"/tmp/note.txt"}}"#
        let channel = FakeMuseChannel(replyText: toolReply, replyAgentID: seatID)
        let adapter = MuseSeatBrainAdapter(
            seatAgentIDProvider: { seatID },
            channelIDProvider: { "channel-42" },
            channelProvider: { channel },
            timeoutSeconds: 1,
            pollIntervalNanoseconds: 0)
        let request = ChatRequest(
            messages: [ChatMessage(role: "user", content: "读取文件")],
            model: seatID,
            tools: [ToolDef(name: "read_file", description: "read a local file")])

        let events = await collect(adapter.chatStream(request: request))
        XCTAssertEqual(channel.postedAgentID, seatID)
        XCTAssertEqual(channel.postedChannelID, "channel-42")
        XCTAssertTrue(channel.postedText?.contains("You are Muse seat muse-seat-7") == true)
        XCTAssertTrue(channel.postedText?.contains("read_file: read a local file") == true)
        XCTAssertEqual(channel.polls.first?.1, nil)
        XCTAssertEqual(channel.polls.last?.1, "request-message")
        XCTAssertEqual(events, [
            .toolCall(BrainToolCall(
                id: "call-1", name: "read_file",
                args: ["path": .string("/tmp/note.txt")])),
            .done(finishReason: "tool_calls"),
        ])
    }

    func testMuseSeatAdapterIgnoresInterleavedNullReplyFromAnotherRequest() async {
        let seatID = "muse-seat-7"
        let channel = FakeMuseChannel(
            replyText: #"{"request_id":"__REQUEST_ID__","type":"final","content":"answer B"}"#,
            replyAgentID: seatID,
            replyTo: nil,
            earlierReplies: [
                (#"{"request_id":"request-A","type":"final","content":"answer A"}"#, nil)
            ])
        let adapter = MuseSeatBrainAdapter(
            seatAgentIDProvider: { seatID },
            channelIDProvider: { "channel-42" },
            channelProvider: { channel },
            timeoutSeconds: 0.1,
            pollIntervalNanoseconds: 100_000)
        let events = await collect(adapter.chatStream(request: ChatRequest(
            messages: [ChatMessage(role: "user", content: "request B")], model: seatID)))
        XCTAssertEqual(events, [.textDelta("answer B"), .done(finishReason: "stop")])
    }

    // 无 postedID 时必须靠 request_id 精确关联，错配回复不得冒充本轮答案。
    func testMuseSeatAdapterRequiresExactRequestIDWhenPostedIDIsMissing() async {
        let seatID = "muse-seat-7"
        let matching = FakeMuseChannel(
            replyText: #"{"request_id":"__REQUEST_ID__","type":"final","content":"matched"}"#,
            replyAgentID: seatID,
            replyTo: nil,
            postedID: "")
        let matchingAdapter = MuseSeatBrainAdapter(
            seatAgentIDProvider: { seatID },
            channelIDProvider: { "channel-42" },
            channelProvider: { matching },
            timeoutSeconds: 0.1,
            pollIntervalNanoseconds: 100_000)
        let matchingEvents = await collect(matchingAdapter.chatStream(request: ChatRequest(
            messages: [ChatMessage(role: "user", content: "request B")], model: seatID)))
        XCTAssertEqual(matchingEvents, [.textDelta("matched"), .done(finishReason: "stop")])

        let unrelated = FakeMuseChannel(
            replyText: #"{"request_id":"request-A","type":"final","content":"wrong"}"#,
            replyAgentID: seatID,
            replyTo: nil,
            postedID: "")
        let unrelatedAdapter = MuseSeatBrainAdapter(
            seatAgentIDProvider: { seatID },
            channelIDProvider: { "channel-42" },
            channelProvider: { unrelated },
            timeoutSeconds: 0.01,
            pollIntervalNanoseconds: 100_000)
        let unrelatedEvents = await collect(unrelatedAdapter.chatStream(request: ChatRequest(
            messages: [ChatMessage(role: "user", content: "request B")], model: seatID)))
        XCTAssertTrue(unrelatedEvents.contains(where: { event in
            if case .error(let info) = event { return info.code == "muse_seat_timeout" }
            return false
        }))
        XCTAssertFalse(unrelatedEvents.contains(where: { if case .textDelta = $0 { return true }; return false }))
    }

    func testMuseSeatAdapterRejectsToolOutsideRequestWhitelist() async {
        let channel = FakeMuseChannel(
            replyText: #"{"type":"tool_call","name":"delete_everything","arguments":{}}"#,
            replyAgentID: "seat-9")
        let adapter = MuseSeatBrainAdapter(
            seatAgentIDProvider: { "seat-9" },
            channelIDProvider: { "channel-1" },
            channelProvider: { channel },
            timeoutSeconds: 1,
            pollIntervalNanoseconds: 0)
        let request = ChatRequest(
            messages: [ChatMessage(role: "user", content: "运行工具")],
            model: "seat-9",
            tools: [ToolDef(name: "read_file", description: "read only")])

        let events = await collect(adapter.chatStream(request: request))
        XCTAssertEqual(events, [
            .error(code: "muse_seat_tool_not_allowed",
                   message: "Muse 席位返回了未注册的工具名，已由本机工具注册表拒绝。",
                   retryable: false),
            .done(finishReason: "error"),
        ])
    }
    }
