// WhereverCode Agent — iOS MVP
//
// Platform channel calls over MCP. The core here is posting a
// message and reading messages back; channel management calls
// (create/rename/archive/delete/members, phase-1 completion) live
// in the marked section below. No task dispatch, no project access.
//
// Argument shapes aligned with server/wherevercode/src/wherevercode_server.py (C1 contract):
// - `agent_channel_post`: `channel_id` + `text` (max 20000 chars) +
//   optional `reply_to` + optional `mentions` (structured recipient Agent ID
//   array). Three-state semantics matching `WebSeatGate.shouldRespond`:
//   - `nil` (omitted): legacy `@<Name>` text track (used when recipient IDs
//     are unknown so behavior does not regress);
//   - `[]`: explicitly wake nobody (does not fall back to text track);
//   - non-empty `[id, ...]`: sole routing basis, taking precedence over text.
// - `agent_channel_messages`: `channel_id`, optional `limit` /
//   `after_id` / `before_id` / `q` / `only_unread` / `mark_read`.
// - `agent_channel_list`: no arguments.

import CryptoKit
import Foundation

public struct ChannelTransport {
    public static let maxPostLength = 20000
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
    /// - Parameter mentions: Optional structured recipient Agent IDs (C1 contract):
    ///   `nil` omits the field (legacy `@Name` text track); `[]` explicitly wakes
    ///   nobody; non-empty array is the sole routing basis.
    public func postMessage(
        channelID: String,
        text: String,
        replyTo: String? = nil,
        mentions: [String]? = nil
    ) async throws -> String {
        guard text.count <= Self.maxPostLength else {
            throw McpError.transport("消息超过 \(Self.maxPostLength) 字，无法发送。")
        }
        var args: [String: Any] = ["channel_id": channelID, "text": text]
        if let replyTo, !replyTo.isEmpty { args["reply_to"] = replyTo }
        if let mentions { args["mentions"] = mentions }
        let result = try await client.callTool(name: "agent_channel_post", arguments: args)
        if let id = result["id"] as? String, !id.isEmpty { return id }
        if let message = result["message"] as? [String: Any],
           let id = message["id"] as? String { return id }
        return ""
    }

    /// Direct-DM pending retries re-post with the SAME
    /// effectKey (reply/notice chunks), so server dedupe makes
    /// a partial-post retry idempotent and never re-asks the page.
    /// Post with phase-2/4 extras and C1 structured `mentions`: `effectKey`
    /// idempotency key (the server dedupes retries on it), `attachmentRef`
    /// (reference system — a Drive/delivery reference, never a binary),
    /// `forwardOf` forwarding provenance label, and optional `mentions`
    /// (`nil` omits field for legacy text track; `[]` wakes nobody; non-empty
    /// array is the sole routing basis).
    public func postMessageEx(
        channelID: String,
        text: String,
        replyTo: String? = nil,
        effectKey: String? = nil,
        attachmentRef: String? = nil,
        forwardOf: String? = nil,
        claimMessageID: String? = nil,
        claimVersion: Int? = nil,
        mentions: [String]? = nil,
        threadKey: String? = nil,
        instance: String? = nil,
        logicalRequestID: String? = nil,
        replyPart: Int? = nil
    ) async throws -> String {
        guard text.count <= Self.maxPostLength else {
            throw McpError.transport("消息超过 \(Self.maxPostLength) 字，无法发送。")
        }
        var args: [String: Any] = ["channel_id": channelID, "text": text]
        if let replyTo, !replyTo.isEmpty { args["reply_to"] = replyTo }
        if let effectKey, !effectKey.isEmpty { args["effect_key"] = effectKey; args["idempotency_key"] = effectKey }
        if let attachmentRef, !attachmentRef.isEmpty { args["attachment_ref"] = attachmentRef }
        if let forwardOf, !forwardOf.isEmpty { args["forward_of"] = forwardOf }
        if let claimMessageID, !claimMessageID.isEmpty { args["claim_message_id"] = claimMessageID }
        if let claimVersion { args["claim_version"] = claimVersion }
        if let mentions { args["mentions"] = mentions }
        if let threadKey, !threadKey.isEmpty { args["thread_key"] = threadKey }
        if let instance, !instance.isEmpty { args["instance"] = instance }
        if let logicalRequestID, !logicalRequestID.isEmpty {
            args["logical_request_id"] = logicalRequestID
        }
        // Explicit chunk declaration: the server never infers
        // parts from the effectKey shape.
        if let replyPart { args["reply_part"] = replyPart }
        let result = try await client.callTool(name: "agent_channel_post", arguments: args)
        if let id = result["id"] as? String, !id.isEmpty { return id }
        if let message = result["message"] as? [String: Any],
           let id = message["id"] as? String { return id }
        return ""
    }

    /// Real shared attachment upload (channel-19): chunked begin /
    /// 32KB pieces / finish; returns the att:<id> ref only after
    /// the server verified size+sha256. Same content re-uploads
    /// deduplicate server-side, so retry is idempotent.
    public func uploadAttachment(channelID: String, fileName: String,
                                 data: Data) async throws -> String {
        let sha = SHA256.hash(data: data).map { String(format: "%02x", $0) }
            .joined()
        var result = try await client.callTool(
            name: "agent_channel_attachment_upload",
            arguments: ["channel_id": channelID, "file_name": fileName,
                        "total_size": data.count, "sha256": sha])
        if let ref = result["attachment_ref"] as? String, !ref.isEmpty {
            return ref
        }
        guard let uploadID = result["upload_id"] as? String else {
            throw McpError.transport("附件上传未返回会话。")
        }
        let chunk = 32 * 1024
        var offset = 0
        while offset < data.count {
            let piece = data.subdata(in: offset..<min(offset + chunk, data.count))
            result = try await client.callTool(
                name: "agent_channel_attachment_upload",
                arguments: ["channel_id": channelID, "upload_id": uploadID,
                            "offset": offset,
                            "chunk_base64": piece.base64EncodedString()])
            offset += piece.count
        }
        result = try await client.callTool(
            name: "agent_channel_attachment_upload",
            arguments: ["channel_id": channelID, "upload_id": uploadID,
                        "finish": true])
        guard let ref = result["attachment_ref"] as? String, !ref.isEmpty else {
            throw McpError.transport("附件上传未返回引用。")
        }
        return ref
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
        public var isActive: Bool = false
    }

    public struct SeatActiveInstanceInfo: Equatable, Sendable {
        public var agentId: String = ""
        public var instanceId: String? = nil
        public var standby: Bool = true
        public var semantics: String = "all_instances_standby"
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
                isActive: (dict["is_active"] as? Bool) ?? false)
        }
    }


    public func seatActiveInstance(agentId: String? = nil) async throws -> SeatActiveInstanceInfo {
        var args: [String: Any] = [:]
        if let agentId, !agentId.isEmpty { args["agent_id"] = agentId }
        let result = try await client.callTool(
            name: "seat_get_active_instance", arguments: args)
        let instance = result["instance_id"] as? String
        return SeatActiveInstanceInfo(
            agentId: result["agent_id"] as? String ?? agentId ?? "",
            instanceId: (instance?.isEmpty == false) ? instance : nil,
            standby: (result["standby"] as? Bool) ?? true,
            semantics: result["semantics"] as? String
                ?? "all_instances_standby")
    }

    /// Owner transport only; nil clears duty to all-standby.
    public func seatSetActiveInstance(agentId: String, instanceId: String?) async throws {
        _ = try await client.callTool(
            name: "seat_set_active_instance",
            arguments: ["agent_id": agentId, "instance_id": instanceId ?? ""])
    }

    public func webSeatSiteUpsert(
        name: String, entryUrl: String, loginUrl: String,
        accountLabel: String, dutyRole: String, channelIds: [String]
    ) async throws {
        _ = try await client.callTool(
            name: "web_seat_site_upsert",
            arguments: [
                "name": name, "entry_url": entryUrl, "login_url": loginUrl,
                "account_label": accountLabel, "duty_role": dutyRole,
                "adopt_existing": true, "channel_ids": channelIds])
    }

    /// One unified web-seat site definition as stored on the
    /// platform (`web_seat_site_list`): the definition syncs
    /// across devices so another device can join the same stable
    /// seat as a new instance; login state never syncs.
    public struct WebSeatSiteDefinition: Equatable, Sendable, Identifiable {
        public var seatId: String = ""
        public var name: String = ""
        public var displayName: String = ""
        public var entryUrl: String = ""
        public var loginUrl: String = ""
        public var accountLabel: String = ""
        public var dutyRole: String = "review"
        public var providerId: String = ""

        public var id: String { seatId }
    }

    /// All site definitions on the platform, for joining a seat
    /// another device already added. Owner transport only; the
    /// server's real error surfaces untouched when it refuses.
    public func webSeatSites() async throws -> [WebSeatSiteDefinition] {
        let result = try await client.callTool(name: "web_seat_site_list")
        let raw = result["sites"] as? [[String: Any]] ?? []
        return raw.map { dict in
            WebSeatSiteDefinition(
                seatId: dict["seat_id"] as? String ?? "",
                name: dict["name"] as? String ?? "",
                displayName: dict["display_name"] as? String ?? "",
                entryUrl: dict["entry_url"] as? String ?? "",
                loginUrl: dict["login_url"] as? String ?? "",
                accountLabel: dict["account_label"] as? String ?? "",
                dutyRole: dict["duty_role"] as? String ?? "review",
                providerId: dict["provider_id"] as? String ?? "")
        }.filter { !$0.seatId.isEmpty && !$0.entryUrl.isEmpty }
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
            // 二次确认串：服务端校验与 channel_id 完全一致才删。
            arguments: ["channel_id": channelID,
                        "confirm_channel_id": channelID])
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

    // MARK: - Outbound webhook seat (server register_webhook_seat)
    //
    // Real server tool (server/platform.py): owner-only; required
    // agent_id (an existing, enabled seat) + webhook_url + secret
    // (16-200 chars); optional event_scopes subset of
    // dispatch/review/rework/mention (default all). The receipt
    // never echoes the URL or secret. McpClient.callTool is the
    // generic tool call underneath, so no new transport is needed.
    // On the local platform this tool does not exist and the local
    // ledger's real "没有这个工具" error surfaces untouched.

    /// Register (or replace) a seat's outbound wake webhook.
    public func registerWebhookSeat(
        agentID: String, webhookURL: String, secret: String,
        eventScopes: [String]? = nil
    ) async throws -> [String: Any] {
        var args: [String: Any] = [
            "agent_id": agentID, "webhook_url": webhookURL, "secret": secret,
        ]
        if let eventScopes, !eventScopes.isEmpty { args["event_scopes"] = eventScopes }
        return try await client.callTool(name: "register_webhook_seat", arguments: args)
    }

    /// Safe registration status for a seat's outbound webhook
    /// (server webhook_seat_status; never returns URL or secrets).
    public func webhookSeatStatus(agentID: String) async throws -> [String: Any] {
        try await client.callTool(
            name: "webhook_seat_status", arguments: ["agent_id": agentID])
    }

    /// Delete one of a channel's inbound webhooks (server-side delete).
    public func deleteChannelWebhook(channelID: String, webhookID: String) async throws -> [String: Any] {
        try await client.callTool(
            name: "agent_channel_delete_webhook",
            arguments: ["channel_id": channelID, "webhook_id": webhookID])
    }
}
