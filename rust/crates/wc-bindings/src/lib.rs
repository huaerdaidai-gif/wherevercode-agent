//! UniFFI FFI boundary for the Android and iOS shells.
//!
//! The public surface uses primitives, owned strings, and small enums so it
//! can be generated directly into Kotlin and Swift bindings. Handle methods
//! serialize lifecycle validation and use through one mutex-protected state.
//!
//! Task-state validation delegates to `wc-task-core`, which is the single
//! source of truth for the transition table; this crate only maps wire
//! values to and from the core types and never re-implements the rules.
//!
//! # Surface completeness
//!
//! Every `wc-task-core` capability is reachable from the shell:
//! `transition` via [`CoreHandle::validate_task_transition`] and
//! [`CoreHandle::apply_task_transition`], `is_terminal` via
//! [`CoreHandle::is_terminal_task_state`], `State::as_str`/`State::parse`
//! via [`CoreHandle::task_state_name`]/[`CoreHandle::parse_task_state`],
//! and the encapsulated `Task` value via the by-value [`TaskSnapshot`]
//! record (the core has no rehydration constructor, so snapshots apply
//! through the same transition table instead of a second stateful
//! object). Channel signaling delegates to `wc-channel`: mention
//! validation via [`CoreHandle::channel_mention_verdict`], dedup
//! idempotency via [`CoreHandle::channel_dedup_offer`],
//! per-channel sequence ordering via
//! [`CoreHandle::channel_sequence_observe`], and mention dedup via
//! [`CoreHandle::offer_mention`] (one ledger per handle, i.e. per
//! shell session), with dedup/sequence state held per handle
//! session. The `wc-runtime` frozen `WCM1` mention codec crosses via
//! [`CoreHandle::mention_codec_roundtrip`], and its signal frame
//! (mention + per-channel sequence) via
//! [`CoreHandle::encode_signal_frame`] /
//! [`CoreHandle::consume_signal_frame`] (same bounded per-handle
//! sequence state + dedup ledger). Gateway routing crosses whole: the pure
//! `wc-gateway` `decide` contract via
//! [`CoreHandle::gateway_decide`], the iOS app gateway block
//! (subscription parsing, node validation/region, rule engine and
//! text import, route/load-gate fail-closed, latency selection,
//! failover health gate, subscription scheduling) via the
//! `gateway_ios_*` methods, and the core subscription-group
//! selection/health/validation judgments via
//! [`CoreHandle::gateway_core_group_apply`],
//! [`CoreHandle::gateway_validate_user_rules`] and
//! [`CoreHandle::gateway_dedup_user_rules`]. Shells keep network,
//! kernel and UI I/O and fall back to their legacy path on any
//! binding failure. `wc-storage` crosses in
//! part: one file store per handle via
//! [`CoreHandle::storage_open`] plus `storage_get` / `storage_put` /
//! `storage_delete` / `storage_list_keys`, rooted at the shell's
//! sandbox directory; not-open or I/O failure maps to
//! [`BindingError::StorageUnavailable`] so shells fall back to their
//! legacy storage path. The whole `wc-runtime` session crosses via
//! `runtime_open` and the `runtime_*` methods (ExecutorHost,
//! AsyncExecutorHost, TCP frame transport, PersistentAudit,
//! PersistentTaskService, ChannelInbox, PersistentHand,
//! PersistentGateway); see `runtime.rs`. The crate README carries the full
//! per-crate matrix, the error-mapping table, and the memory/ownership
//! contract; `scripts/check-bindings-consistency.sh` verifies the
//! generated Kotlin/Swift bindings declare this whole surface
//! (structural declaration check inside each type's block, with a
//! mutation self-test; it does not compile the bindings).
//!
//! SPDX-License-Identifier: Apache-2.0

uniffi::setup_scaffolding!();

mod channel;
mod error;
mod gateway;
mod gateway_ios;
mod handle;
mod runtime;
mod task;

pub use channel::{ChannelDedupVerdict, ChannelMentionVerdict, MentionReceipt, SignalFrameReceipt};
pub use error::{BindingError, BindingErrorCode};
pub use gateway::{GatewayAction, GatewayDecision, GatewayUserRule};
pub use gateway_ios::{
    GatewayCoreGroupOperation, GatewayCoreGroupResult, GatewayCoreHealth, GatewayCoreNode,
    GatewayIosFailoverGate, GatewayIosFailoverOutcome, GatewayIosLoadGateDecision,
    GatewayIosLoadGateKind, GatewayIosNodeConfig, GatewayIosNodeLatency, GatewayIosNodeType,
    GatewayIosRoute, GatewayIosRouteDecision, GatewayIosRule, GatewayIosRuleKind,
    GatewayIosRuleTextParseResult, GatewayIosSpeedSelection, GatewayIosSubscriptionCleanup,
    GatewayIosSubscriptionNode, GatewayIosSubscriptionParseResult, GatewayIosSwitchRecord,
    GatewaySelectorStrategy,
};
pub use handle::{CoreHandle, HandleState};
pub use runtime::{RuntimeJobReceipt, RuntimeStatus};
pub use task::{TaskKind, TaskSnapshot, TaskState};

#[cfg(test)]
mod tests;
