// WhereverCode Agent — iOS MVP
//
// Platform channel calls over MCP. The core here is posting a
// message and reading messages back; channel management calls
// (create/rename/archive/delete/members, phase-1 completion) live
// in the marked section below. No task dispatch, no project access.
//
// Argument shapes verified against the live server, 2026-11-13:
// - `agent_channel_post`: `channel_id` + `text` (max 4000 chars) +
//   optional `reply_to`. There is NO recipient field; addressing an
//   agent is done with an `@<Name> ` prefix inside the text.
// - `agent_channel_messages`: `channel_id`, optional `limit` /
//   `after_id` / `before_id` / `q` / `only_unread` / `mark_read`.
// - `agent_channel_list`: no arguments.

import Foundation

public struct ChannelTransport {
    public static let maxPostLength = 4000
    public static let defaultPollLimit = 20

    private let client: McpClient

    public init(client: McpClient) {
        self.client = client
    }

    /// Channels visible to this token.
    public func listChannels() async throws -> [ChannelInfo] {
        let result = try await client.callTool(name: "agent_channel_list")
        return ChannelInfo.list(from: result)
    }

    /// Join a channel so its messages appear for this token.
    public func joinChannel(channelID: String) async throws {
        _ = try await client.callTool(name: "agent_channel_join", arguments: ["channel_id": channelID])
    }

    /// Post one message. Returns the posted message id (""
    /// when the server does not return one).
    public func postMessage(channelID: String, text: String, replyTo: String? = nil) async throws -> String {
        guard text.count <= Self.maxPostLength else {
            throw McpError.transport("消息超过 \(Self.maxPostLength) 字，无法发送。")
        }
        var args: [String: Any] = ["channel_id": channelID, "text": text]
        if let replyTo, !replyTo.isEmpty { args["reply_to"] = replyTo }
        let result = try await client.callTool(name: "agent_channel_post", arguments: args)
        if let id = result["id"] as? String, !id.isEmpty { return id }
        if let message = result["message"] as? [String: Any],
           let id = message["id"] as? String { return id }
        return ""
    }

    /// Post with phase-2/4 extras: `effectKey` idempotency key (the
    /// server dedupes retries on it), `attachmentRef` (reference
    /// system — a Drive/delivery reference, never a binary) and
    /// `forwardOf` forwarding provenance label.
    public func postMessageEx(
        channelID: String,
        text: String,
        replyTo: String? = nil,
        effectKey: String? = nil,
        attachmentRef: String? = nil,
        forwardOf: String? = nil,
        claimMessageID: String? = nil,
        claimVersion: Int? = nil,
        mentions: [String]? = nil
    ) async throws -> String {
        guard text.count <= Self.maxPostLength else {
            throw McpError.transport("消息超过 \(Self.maxPostLength) 字，无法发送。")
        }
        var args: [String: Any] = ["channel_id": channelID, "text": text]
        // S1 mentions 三态（平台 S0 契约，与安卓同口径）：nil 不带字段
        // （平台按正文解析兜底）；空数组显式「无提及」；非空为结构化
        // 提及名单（平台校验成员资格，上限 32）。
        if let mentions { args["mentions"] = Array(mentions.prefix(32)) }
        if let replyTo, !replyTo.isEmpty { args["reply_to"] = replyTo }
        if let effectKey, !effectKey.isEmpty { args["effect_key"] = effectKey }
        if let attachmentRef, !attachmentRef.isEmpty { args["attachment_ref"] = attachmentRef }
        if let forwardOf, !forwardOf.isEmpty { args["forward_of"] = forwardOf }
        if let claimMessageID, !claimMessageID.isEmpty { args["claim_message_id"] = claimMessageID }
        if let claimVersion { args["claim_version"] = claimVersion }
        let result = try await client.callTool(name: "agent_channel_post", arguments: args)
        if let id = result["id"] as? String, !id.isEmpty { return id }
        if let message = result["message"] as? [String: Any],
           let id = message["id"] as? String { return id }
        return ""
    }

    /// Platform claim result (agent_channel_claim family): the
    /// platform arbitrates atomically, so one seat identity is
    /// answered by exactly one device at a time.
    public struct ClaimResult {
        public var state: String = ""
        public var claimVersion: Int = 0
        public var expiresIn: Int = 0
        public var attempts: Int = 0
        public var retryAfter: Int = 0
    }

    private static func parseClaim(_ result: [String: Any]) -> ClaimResult {
        func int(_ key: String) -> Int { (result[key] as? NSNumber)?.intValue ?? 0 }
        return ClaimResult(
            state: result["state"] as? String ?? "",
            claimVersion: int("claim_version"),
            expiresIn: int("expires_in"),
            attempts: int("attempts"),
            retryAfter: int("retry_after"))
    }

    /// Claim a trigger message for this seat identity.
    /// `probeOnly` only registers a health-gate skip and reads the
    /// state back — it never takes the claim.
    public func claimMessage(
        channelID: String, messageID: String, instance: String? = nil,
        origin: Bool = false, probeOnly: Bool = false
    ) async throws -> ClaimResult {
        var args: [String: Any] = ["channel_id": channelID, "message_id": messageID]
        if let instance, !instance.isEmpty { args["instance"] = instance }
        if origin { args["origin"] = true }
        if probeOnly { args["probe_only"] = true }
        return Self.parseClaim(try await client.callTool(name: "agent_channel_claim", arguments: args))
    }

    /// Renew a live claim (every 15 s while generating; the
    /// platform caps the total at 180 s per holder). With
    /// `submitted` the claim is also marked submitted: after that,
    /// an expired lease no longer hands the message over (no
    /// duplicate question) — only a late result may still post.
    public func renewClaim(
        channelID: String, messageID: String, claimVersion: Int,
        submitted: Bool = false
    ) async throws -> ClaimResult {
        var args: [String: Any] = ["channel_id": channelID, "message_id": messageID,
                                   "claim_version": claimVersion]
        if submitted { args["submitted"] = true }
        return Self.parseClaim(try await client.callTool(
            name: "agent_channel_claim_renew", arguments: args))
    }

    /// Release a claim: not_submitted (hand over) /
    /// submitted_unknown (no handover) / failed_final (platform
    /// posts the single aggregate failure notice).
    public func releaseClaim(
        channelID: String, messageID: String, claimVersion: Int, outcome: String
    ) async throws -> ClaimResult {
        Self.parseClaim(try await client.callTool(
            name: "agent_channel_claim_release",
            arguments: ["channel_id": channelID, "message_id": messageID,
                        "claim_version": claimVersion, "outcome": outcome]))
    }

    /// Messages in `channelID` after `afterID` (nil = latest page).
    /// `onlyUnread` / `markRead` are passed through to the server
    /// exactly as documented for `agent_channel_messages`.
    /// `query` (phase-1: in-channel search) is passed through as the
    /// server's `q` argument; results are whatever the server returns.
    /// №12 filters pass through untouched: `beforeID` pages older
    /// history, `sender` matches one member (id or display name),
    /// `fromTs`/`toTs` bound a Unix-second window (from inclusive,
    /// to exclusive), `kind` is image / file / link.
    // MARK: - Seat presence (instance registration)

    /// One registered device instance of a seat identity, as the
    /// platform reports it to the identity itself (detail is
    /// self-only on the server).
    public struct SeatInstanceInfo: Equatable, Sendable {
        public var instanceId: String = ""
        public var alias: String = ""
        public var platform: String = ""
        public var state: String = "offline"
        public var healthy: Bool = false
        public var accepting: Bool = false
        public var lastSeen: Double = 0
        public var answering: Bool = false
        /// S1: server-side freshness from S0 (`age_seconds` / `fresh`);
        /// nil when the server does not provide them (older platform),
        /// in which case the UI falls back to lastSeen arithmetic.
        public var ageSeconds: Int? = nil
        public var fresh: Bool? = nil
    }

    public func seatRegister(instance: String, alias: String, platform: String,
                             state: String = "online", healthy: Bool, accepting: Bool) async throws {
        _ = try await client.callTool(name: "agent_channel_seat_register", arguments: [
            "instance": instance, "alias": alias, "platform": platform,
            "state": state, "healthy": healthy, "accepting": accepting])
    }

    public func seatHeartbeat(instance: String, state: String = "online",
                              healthy: Bool, accepting: Bool) async throws {
        _ = try await client.callTool(name: "agent_channel_seat_heartbeat", arguments: [
            "instance": instance, "state": state,
            "healthy": healthy, "accepting": accepting])
    }

    public func seatUnregister(instance: String) async throws {
        _ = try await client.callTool(name: "agent_channel_seat_unregister",
                                      arguments: ["instance": instance])
    }

    public func seatInstances() async throws -> [SeatInstanceInfo] {
        let result = try await client.callTool(name: "agent_channel_seat_instances")
        let raw = result["instances"] as? [[String: Any]] ?? []
        return raw.map { dict in
            SeatInstanceInfo(
                instanceId: dict["instance_id"] as? String ?? "",
                alias: dict["alias"] as? String ?? "",
                platform: dict["platform"] as? String ?? "",
                state: dict["state"] as? String ?? "offline",
                healthy: (dict["healthy"] as? Bool) ?? false,
                accepting: (dict["accepting"] as? Bool) ?? false,
                lastSeen: (dict["last_seen"] as? NSNumber)?.doubleValue ?? 0,
                answering: (dict["answering"] as? Bool) ?? false,
                ageSeconds: (dict["age_seconds"] as? NSNumber)?.intValue,
                fresh: dict["fresh"] as? Bool)
        }
    }

    public func pollMessages(
        channelID: String,
        afterID: String? = nil,
        beforeID: String? = nil,
        limit: Int = defaultPollLimit,
        onlyUnread: Bool = false,
        markRead: Bool = false,
        query: String? = nil,
        sender: String? = nil,
        fromTs: Int? = nil,
        toTs: Int? = nil,
        kind: String? = nil
    ) async throws -> [ChannelMessage] {
        var args: [String: Any] = ["channel_id": channelID, "limit": limit]
        if let afterID, !afterID.isEmpty { args["after_id"] = afterID }
        if let beforeID, !beforeID.isEmpty { args["before_id"] = beforeID }
        if onlyUnread { args["only_unread"] = true }
        if markRead { args["mark_read"] = true }
        if let query, !query.isEmpty { args["q"] = query }
        if let sender, !sender.isEmpty { args["sender"] = sender }
        if let fromTs { args["from_ts"] = fromTs }
        if let toTs { args["to_ts"] = toTs }
        if let kind, !kind.isEmpty { args["kind"] = kind }
        let result = try await client.callTool(name: "agent_channel_messages", arguments: args)
        return ChannelMessage.list(from: result)
    }

    /// New-member history visibility switch (№12). Only the channel
    /// owner / a coordinator may flip it; the server's real error
    /// surfaces untouched when it refuses.
    /// Set a member's channel role (owner / coordinator / member);
    /// only the channel owner may call this — enforced server-side,
    /// including the last-owner demotion guard.
    public func setMemberRole(channelID: String, memberID: String, role: String) async throws -> [String: Any] {
        try await client.callTool(
            name: "agent_channel_set_member_role",
            arguments: ["channel_id": channelID, "member_id": memberID, "role": role])
    }

    public func setHistoryVisible(channelID: String, visible: Bool) async throws -> [String: Any] {
        try await client.callTool(
            name: "agent_channel_set_history_visible",
            arguments: ["channel_id": channelID, "visible": visible])
    }

    // MARK: - Channel management (phase-1 completion)
    //
    // Tool names follow the existing agent_channel_* convention, with
    // the same argument shapes as the Android transport. NOTE: the
    // platform server does not expose these tools yet (the server is
    // not part of this repo); calls surface the server's real error
    // and callers must show it — never fake success. Once the server
    // adds the tools, this layer works unchanged.

    /// Create a channel; returns the server's raw result dictionary.
    public func createChannel(name: String) async throws -> [String: Any] {
        try await client.callTool(name: "agent_channel_create", arguments: ["name": name])
    }

    /// Rename a channel.
    public func renameChannel(channelID: String, name: String) async throws -> [String: Any] {
        try await client.callTool(
            name: "agent_channel_rename",
            arguments: ["channel_id": channelID, "name": name])
    }

    /// Archive or unarchive a channel.
    public func setChannelArchived(channelID: String, archived: Bool) async throws -> [String: Any] {
        try await client.callTool(
            name: "agent_channel_set_archived",
            arguments: ["channel_id": channelID, "archived": archived])
    }

    /// Delete a channel. Destructive: callers must confirm first.
    public func deleteChannel(channelID: String) async throws -> [String: Any] {
        try await client.callTool(
            name: "agent_channel_delete",
            arguments: ["channel_id": channelID])
    }

    /// Invite one agent into a channel.
    public func addChannelMember(channelID: String, agentID: String) async throws -> [String: Any] {
        try await client.callTool(
            name: "agent_channel_add_member",
            arguments: ["channel_id": channelID, "agent_id": agentID])
    }

    /// Remove one agent from a channel.
    public func removeChannelMember(channelID: String, agentID: String) async throws -> [String: Any] {
        try await client.callTool(
            name: "agent_channel_remove_member",
            arguments: ["channel_id": channelID, "agent_id": agentID])
    }

    // MARK: - Message actions & phase-3 services
    //
    // Same honesty rule as the management section: when the server
    // does not expose a tool yet, the call surfaces its real error.

    /// Recall one of my own messages (server blanks the text and
    /// leaves a placeholder; the action is audit-logged server-side).
    public func recallMessage(channelID: String, messageID: String) async throws -> [String: Any] {
        try await client.callTool(
            name: "agent_channel_recall",
            arguments: ["channel_id": channelID, "message_id": messageID])
    }

    /// Delete a message (sender, or channel admin for governance).
    public func deleteMessage(channelID: String, messageID: String) async throws -> [String: Any] {
        try await client.callTool(
            name: "agent_channel_delete_message",
            arguments: ["channel_id": channelID, "message_id": messageID])
    }

    /// Pin or unpin a message.
    public func setMessagePinned(channelID: String, messageID: String, pinned: Bool) async throws -> [String: Any] {
        try await client.callTool(
            name: "agent_channel_pin",
            arguments: ["channel_id": channelID, "message_id": messageID, "pinned": pinned])
    }

    /// Toggle one of my emoji reactions on a message.
    public func reactMessage(channelID: String, messageID: String, emoji: String, on: Bool) async throws -> [String: Any] {
        try await client.callTool(
            name: "agent_channel_react",
            arguments: ["channel_id": channelID, "message_id": messageID, "emoji": emoji, "on": on])
    }

    /// Who has read up to a message (phase-3 read receipts).
    public func channelReaders(channelID: String, messageID: String) async throws -> [ChannelReader] {
        let result = try await client.callTool(
            name: "agent_channel_readers",
            arguments: ["channel_id": channelID, "message_id": messageID])
        return ChannelReader.list(from: result)
    }

    /// Pinned messages only (server `pinned_only`).
    public func pollPinnedMessages(channelID: String) async throws -> [ChannelMessage] {
        let result = try await client.callTool(
            name: "agent_channel_messages",
            arguments: ["channel_id": channelID, "limit": 100, "pinned_only": true])
        return ChannelMessage.list(from: result)
    }

    /// Open (or fetch) the DM channel with one channel member
    /// (phase-3 DM; entry is the in-page 频道/私聊 segment, scheme A).
    public func openDm(agentID: String) async throws -> [String: Any] {
        try await client.callTool(
            name: "agent_channel_open_dm",
            arguments: ["agent_id": agentID])
    }

    /// S1: open a DM and return only the platform's canonical channel
    /// id (S0 DM uniqueness: one DM per member pair; the platform may
    /// return an existing or adopted legacy DM id). Callers must
    /// navigate to the returned id, never to a locally assumed one.
    /// Throws when the platform returns no id — never fabricates one.
    public func openDmChannelId(agentID: String) async throws -> String {
        let result = try await openDm(agentID: agentID)
        let id = (result["id"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        guard !id.isEmpty else {
            throw McpError.transport("平台没有返回私聊频道。")
        }
        return id
    }

    /// Create an inbound webhook for a channel; the secret is returned
    /// exactly once and is user-managed. The server requires a name.
    public func createChannelWebhook(channelID: String, name: String = "WhereverCode App") async throws -> [String: Any] {
        try await client.callTool(
            name: "agent_channel_create_webhook",
            arguments: ["channel_id": channelID, "name": name])
    }

    /// List a channel's inbound webhooks (metadata only, no secrets).
    public func listChannelWebhooks(channelID: String) async throws -> [String: Any] {
        try await client.callTool(
            name: "agent_channel_list_webhooks",
            arguments: ["channel_id": channelID])
    }

    /// Delete one of a channel's inbound webhooks (server-side delete).
    public func deleteChannelWebhook(channelID: String, webhookID: String) async throws -> [String: Any] {
        try await client.callTool(
            name: "agent_channel_delete_webhook",
            arguments: ["channel_id": channelID, "webhook_id": webhookID])
    }
}

/// S1 platform error classification (same contract as Android's
/// PlatformToolErrors). MCP error bodies carry only the user-facing
/// message — the machine code (claim_stale) is not on the wire — so
/// the client recognises the S0 stale-claim texts verbatim. A match
/// means the claim is terminally dead: the caller must NOT release
/// it for handover (lease semantics belong to the platform); it
/// just stops. Unmatched errors are never guessed at.
public enum PlatformToolError {
    private static let claimStaleTexts = ["认领已失效", "认领版本已失效", "认领已过期"]
    private static let claimCompletedTexts = ["已被本席位回复"]

    public static func isClaimStale(_ error: Error) -> Bool {
        let message = (error as? McpError)?.message ?? error.localizedDescription
        return claimStaleTexts.contains { message.contains($0) }
    }

    public static func isClaimCompleted(_ error: Error) -> Bool {
        let message = (error as? McpError)?.message ?? error.localizedDescription
        return claimCompletedTexts.contains { message.contains($0) }
    }
}
