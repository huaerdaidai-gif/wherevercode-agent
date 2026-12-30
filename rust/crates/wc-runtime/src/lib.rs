//! wc-runtime: the real-IO layer above the pure crates.
//!
//! The pure crates (`wc-protocol`, `wc-audit`, `wc-channel`,
//! `wc-storage`) deliberately perform no IO or only abstract it. This
//! crate wires them to real byte streams and durable storage:
//!
//! - [`FrameReader`] / [`FrameWriter`]: `wc-protocol` frames over any
//!   [`std::io::Read`] / [`std::io::Write`] (TCP socket, pipe, file).
//!   Partial reads are reassembled, `Interrupted` is retried, a clean
//!   EOF at a frame boundary reads as `Ok(None)`, a truncated final
//!   frame is an error, and corrupt bytes (garbage, bad CRC, unknown
//!   version/type, oversized length) are skipped by resynchronising
//!   on the next frame magic instead of killing the stream. Skipped
//!   bytes are counted in [`FrameReader::skipped_bytes`], never
//!   silently hidden.
//! - [`PersistentAudit`]: an [`wc_audit::AuditLog`] stored through a
//!   [`wc_storage::Store`] in two slots (primary + backup). Every
//!   append writes the new bytes to the backup slot first, then the
//!   primary, and only then updates memory, so a failed write never
//!   leaves memory ahead of disk. On open, a corrupt or unverifiable
//!   primary falls back to a verified backup and repairs the
//!   primary; if both slots are corrupt it fails closed and
//!   overwrites nothing.
//! - [`PersistentTaskService`]: the [`wc_task_server::TaskService`]
//!   dispatch ledger persisted through a [`wc_storage::Store`] in
//!   two slots as `WCT1` snapshots. Mutations persist
//!   backup-then-primary before they are visible in memory; on
//!   open the higher snapshot generation wins, a corrupt or stale
//!   slot is repaired, and equal-generation slot divergence
//!   fails closed instead of picking a winner (single-writer
//!   host still required; see [`PersistentTaskService`]).
//! - [`ChannelInbox`]: a persistent [`wc_channel::DedupLedger`] so a mention
//!   re-delivered after a process restart is still a duplicate.
//!   Stored as checksummed `WCD2` records in two
//!   generation-arbitrated slots (legacy single-slot `WCD1`
//!   records migrate on open; diverged writers fail closed). A
//!   failed persist rolls the in-memory insert back and poisons
//!   the instance until reopen, so a possibly-landed write is
//!   arbitrated instead of overwritten.
//! - [`PersistentHand`]: the [`wc_hand::HandEngine`] decision
//!   core with its audit log, tail anchor and emergency-stop
//!   latch persisted as one checksummed `WCH1` record in two
//!   generation-arbitrated slots. Every audit append is durable
//!   before the operation proceeds (`hand_allowed` before the
//!   executor runs), so a restart keeps the stop latched and
//!   executed commands denied; diverged or corrupt slots fail
//!   closed, and a partial write poisons the instance until
//!   reopen (emergency stop still latches).
//! - [`PersistentGateway`]: the [`wc_gateway`] decision state
//!   (config switches, validated user rules, subscription
//!   group with health / round-robin cursor / last-selected)
//!   as one checksummed `WCG1` record in two
//!   generation-arbitrated slots. Every mutation is durable
//!   before it is visible, so a restart keeps user `Reject`
//!   rules and circuit-broken nodes; diverged or corrupt
//!   slots fail closed, and a partial write poisons the
//!   instance (deciding included) until reopen.
//! - [`ExecutorHost`]: the real executor host over a durable
//!   two-slot `WCE1` job ledger — submit persists intent before
//!   acknowledging, dispatch persists `Running` before the
//!   executor callback and the outcome before the receipt,
//!   crash-left `Running` jobs re-queue and replay on open
//!   (at-least-once, deduped by idempotency key), duplicates
//!   never re-execute, and deadline timeout, cooperative
//!   cancellation, bounded-queue backpressure and one unified
//!   [`RuntimeError`] surface close the loop.
//! - [`encode_mention`] / [`decode_mention`]: the frozen `WCM1`
//!   byte layout for a [`wc_channel::MentionSignal`], pinned by golden vectors
//!   in `tests/golden.rs` for storage/wire migration.
//! - [`encode_mention_frame`] / [`decode_mention_frame`]: channel
//!   signaling over the wire — a mention plus its per-channel
//!   sequence position in one `Signal` protocol frame, so a
//!   receiver can order it with a
//!   [`wc_channel::SequenceTracker`] and dedup it through
//!   [`ChannelInbox`] (replay and re-delivery both fail closed).
//!
//! - [`AsyncExecutorHost`]: the [`ExecutorHost`] ledger behind a
//!   bounded channel, one dispatcher thread owning the ledger
//!   and a worker pool executing concurrently; crash-left
//!   `Running` jobs re-queue and dispatch again on open.
//! - [`TcpFrameListener`] / [`TcpFrameConnection`] /
//!   [`TcpFrameServer`]: real TCP frame transport with resync,
//!   bounded-channel backpressure and non-hanging shutdown.
//!
//! No clock is read here: callers supply timestamps. Network
//! addresses are supplied by the caller to the TCP types.

mod async_runtime;
mod audit_store;
mod error;
mod gateway_store;
mod hand_store;
mod host;
mod inbox;
mod mention_codec;
mod signal_frame;
mod stream;
mod task_store;

pub use async_runtime::{
    AsyncExecutorHost, AsyncHostHandle, TcpFrameConnection, TcpFrameListener, TcpFrameServer,
};
pub use audit_store::PersistentAudit;
pub use error::RuntimeError;
pub use gateway_store::{
    PersistentGateway, MAX_GATEWAY_NAME_LEN, MAX_GATEWAY_NODES, MAX_GATEWAY_RULES,
};
pub use hand_store::PersistentHand;
pub use host::{
    ExecutorHost, HostCancelToken, HostClaim, HostDispatch, HostExecutor, HostJob, HostJobView,
    HostOutcome, HostReceipt, HostState, MAX_HOST_KEY_LEN, MAX_HOST_OUTPUT_LEN,
    MAX_HOST_PAYLOAD_LEN,
};
pub use inbox::ChannelInbox;
pub use mention_codec::{decode_mention, encode_mention, MENTION_MAGIC};
pub use signal_frame::{
    decode_mention_frame, decode_mention_frame_bytes, encode_mention_frame, MentionFrame,
};
pub use stream::{FrameReader, FrameWriter};
pub use task_store::PersistentTaskService;
