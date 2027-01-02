//! Lifecycle-checked opaque handle exposed as a UniFFI object.
//!
//! SPDX-License-Identifier: Apache-2.0

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;

use crate::channel::{
    consume_signal_frame, encode_signal_frame, mention_codec_roundtrip, ChannelState,
    MentionReceipt, SignalFrameReceipt,
};
use crate::error::BindingError;
use crate::gateway::{
    gateway_decide, gateway_is_public_address, gateway_judge_route, gateway_judge_selection,
    gateway_parse_rule_import, gateway_parse_subscription, gateway_tls_probe_plan,
    GatewayCustomRule, GatewayDecision, GatewayRouteDecision, GatewayRuleImport,
    GatewaySelectionDecision, GatewaySelectionNode, GatewaySubscriptionParse, GatewayTlsProbePlan,
    GatewayUserRule,
};
use crate::gateway_ios::{
    gateway_core_group_apply, gateway_dedup_user_rules, gateway_ios_active_node_name,
    gateway_ios_clamp_interval_hours, gateway_ios_failover_record_failure,
    gateway_ios_failover_record_success, gateway_ios_load_gate, gateway_ios_next_after_failure,
    gateway_ios_parse_rule_text, gateway_ios_parse_subscription, gateway_ios_pick_fastest,
    gateway_ios_region, gateway_ios_route_resolve, gateway_ios_rule_clash_line,
    gateway_ios_sort_latencies, gateway_ios_speed_selection, gateway_ios_speed_test_precheck,
    gateway_ios_speed_test_result, gateway_ios_store_apply_succeeded,
    gateway_ios_subscription_cleanup, gateway_ios_subscription_is_due,
    gateway_ios_subscription_should_update, gateway_ios_switch_log_append,
    gateway_ios_switch_log_lines, gateway_ios_validate_node, gateway_validate_user_rules,
    GatewayCoreGroupOperation, GatewayCoreGroupResult, GatewayCoreHealth, GatewayCoreNode,
    GatewayIosFailoverGate, GatewayIosFailoverOutcome, GatewayIosLoadGateDecision,
    GatewayIosNodeConfig, GatewayIosNodeLatency, GatewayIosRoute, GatewayIosRouteDecision,
    GatewayIosRule, GatewayIosRuleTextParseResult, GatewayIosSpeedSelection,
    GatewayIosSubscriptionCleanup, GatewayIosSubscriptionParseResult, GatewayIosSwitchRecord,
    GatewaySelectorStrategy,
};
use crate::task::{TaskKind, TaskSnapshot, TaskState};
use wc_storage::Store as _;

/// The next unallocated handle ID. Zero is a permanent exhausted sentinel.
static NEXT_HANDLE_ID: AtomicU64 = AtomicU64::new(1);

/// State of a [`CoreHandle`] at the FFI boundary.
#[repr(i32)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum HandleState {
    Active = 0,
    Closed = 1,
}

impl HandleState {
    /// Every variant, in wire order (Rust-side completeness helper, not
    /// exported across the FFI boundary).
    pub const ALL: [Self; 2] = [Self::Active, Self::Closed];

    /// Return the stable wire representation used at the FFI boundary.
    pub fn to_i32(self) -> i32 {
        self as i32
    }

    /// Parse a wire value while preserving the structured error code.
    /// Unknown values map to [`BindingError::InvalidArgument`], the same
    /// category as an unknown `TaskKind` wire value.
    pub fn try_from_i32(v: i32) -> Result<Self, BindingError> {
        match v {
            0 => Ok(Self::Active),
            1 => Ok(Self::Closed),
            _ => Err(BindingError::InvalidArgument),
        }
    }
}

#[derive(Debug)]
struct Lifecycle {
    handle_id: u64,
    closed: bool,
}

/// Opaque lifecycle-checked handle exposed as a UniFFI object.
///
/// All state observations and transitions use the same mutex. Therefore a
/// successful operation cannot validate an active handle and then race with
/// `close()` before it performs its operation.
///
/// # Ownership and threading contract (shell side)
///
/// - The generated Kotlin/Swift object owns one reference-counted Rust
///   handle. The shell must keep that object alive for as long as it
///   calls methods on it and must let the generated bindings release it
///   (Kotlin `close()`/`destroy()`, Swift deinit, per the generated
///   code); it must never free Rust memory itself, and no raw pointer
///   crosses this boundary.
/// - Dropping the shell object without calling [`CoreHandle::close`]
///   first is safe: it releases the Rust handle with no leak and no
///   panic. `close()` is a logical invalidation, not a memory operation;
///   call it when the shell wants later use to fail loudly with
///   [`BindingError::HandleClosed`] / [`BindingError::AlreadyClosed`]
///   instead of silently succeeding on a stale reference.
/// - Methods may be called concurrently from multiple shell threads on
///   the same handle: every method serializes on the lifecycle mutex, so
///   exactly one concurrent `close()` succeeds and no call can observe a
///   half-closed handle. Returned strings, enums and records are owned
///   copies; the shell may keep them after the handle is closed or
///   dropped.
/// - Error precedence is fixed: lifecycle errors win over argument
///   errors. A call on a closed handle returns `HandleClosed` even if
///   its arguments are also invalid, so shells check lifecycle first
///   when diagnosing a failure.
#[derive(Debug, uniffi::Object)]
pub struct CoreHandle {
    lifecycle: Mutex<Lifecycle>,
    /// Per-session channel state (see `channel.rs`): the one
    /// dedup ledger and the bounded sequence state for this
    /// handle. Every dedup entry point (`offer_mention`,
    /// `channel_dedup_offer`, `consume_signal_frame`) offers
    /// to this same ledger, so no API can re-report a
    /// delivery another API already recorded as fresh.
    pub(crate) channel: Mutex<ChannelState>,
    storage: Mutex<Option<wc_storage::FileStore>>,
    pub(crate) runtime: crate::runtime::RuntimeSlot,
}

pub(crate) fn allocate_id_from(next_id: &AtomicU64) -> Result<u64, BindingError> {
    loop {
        let current = next_id.load(Ordering::Acquire);
        if current == 0 {
            return Err(BindingError::HandleIdExhausted);
        }
        let next = if current == u64::MAX { 0 } else { current + 1 };
        match next_id.compare_exchange(current, next, Ordering::AcqRel, Ordering::Acquire) {
            Ok(_) => return Ok(current),
            Err(_) => continue,
        }
    }
}

fn allocate_id() -> Result<u64, BindingError> {
    allocate_id_from(&NEXT_HANDLE_ID)
}

fn lock_lifecycle(
    handle: &CoreHandle,
) -> Result<std::sync::MutexGuard<'_, Lifecycle>, BindingError> {
    handle
        .lifecycle
        .lock()
        .map_err(|_| BindingError::InvalidHandle)
}

pub(crate) fn with_active<T>(
    handle: &CoreHandle,
    operation: impl FnOnce() -> T,
) -> Result<T, BindingError> {
    let lifecycle = lock_lifecycle(handle)?;
    if lifecycle.handle_id == 0 {
        return Err(BindingError::InvalidHandle);
    }
    if lifecycle.closed {
        return Err(BindingError::HandleClosed);
    }
    Ok(operation())
}

#[uniffi::export]
impl CoreHandle {
    /// Construct an active handle. ID exhaustion is returned to the FFI caller
    /// instead of panicking or wrapping to an already-issued ID.
    #[uniffi::constructor]
    pub fn new() -> Result<Self, BindingError> {
        allocate_id().map(|handle_id| Self {
            lifecycle: Mutex::new(Lifecycle {
                handle_id,
                closed: false,
            }),
            channel: Mutex::new(ChannelState::new()),
            storage: Mutex::new(None),
            runtime: Mutex::new(None),
        })
    }

    /// Return the non-zero opaque identifier used by shell-side diagnostics.
    pub fn handle_id(&self) -> Result<u64, BindingError> {
        let lifecycle = lock_lifecycle(self)?;
        if lifecycle.handle_id == 0 {
            return Err(BindingError::InvalidHandle);
        }
        Ok(lifecycle.handle_id)
    }

    pub fn state(&self) -> Result<HandleState, BindingError> {
        let lifecycle = lock_lifecycle(self)?;
        Ok(if lifecycle.closed {
            HandleState::Closed
        } else {
            HandleState::Active
        })
    }

    pub fn is_closed(&self) -> Result<bool, BindingError> {
        Ok(self.state()? == HandleState::Closed)
    }

    /// Explicitly invalidate the handle. A second close is reported rather
    /// than silently accepted, making double-dispose bugs visible to callers.
    pub fn close(&self) -> Result<(), BindingError> {
        let mut lifecycle = lock_lifecycle(self)?;
        if lifecycle.handle_id == 0 {
            return Err(BindingError::InvalidHandle);
        }
        if lifecycle.closed {
            return Err(BindingError::AlreadyClosed);
        }
        lifecycle.closed = true;
        Ok(())
    }

    /// Return a diagnostic string only while the handle is active.
    pub fn health_check(&self) -> Result<String, BindingError> {
        with_active(self, || {
            format!("wc-bindings v{}", env!("CARGO_PKG_VERSION"))
        })
    }

    /// Lifecycle-checked state echo with structured error mapping.
    pub fn echo_task_state_checked(&self, state: i32) -> Result<i32, BindingError> {
        with_active(self, || {
            TaskState::try_from_i32(state).map(TaskState::to_i32)
        })?
    }

    /// Validate one task state transition against the `wc-task-core`
    /// transition table and return the resulting state.
    ///
    /// `from` is `None` for task creation (the `start_task` row) and a
    /// core-backed [`TaskState`] otherwise; legacy shell variants without
    /// a core counterpart return [`BindingError::InvalidTaskState`]. An
    /// illegal (kind, from, action) triple returns
    /// [`BindingError::InvalidTransition`]. This only validates: it does
    /// not mutate any task, so callers apply the returned state through
    /// their own storage path.
    pub fn validate_task_transition(
        &self,
        kind: TaskKind,
        from: Option<TaskState>,
        action: String,
    ) -> Result<TaskState, BindingError> {
        with_active(self, || {
            let from = from.map(TaskState::to_core).transpose()?;
            wc_task_core::transition(kind.into(), from, &action)
                .map(TaskState::from)
                .ok_or(BindingError::InvalidTransition)
        })?
    }

    /// Report whether a core-backed task state is terminal, per
    /// `wc-task-core`. Legacy shell variants without a core counterpart
    /// return [`BindingError::InvalidTaskState`].
    pub fn is_terminal_task_state(&self, state: TaskState) -> Result<bool, BindingError> {
        with_active(self, || state.to_core().map(wc_task_core::is_terminal))?
    }

    /// Canonical `wc-task-core` wire name for a core-backed state (for
    /// example `"needs_decision"`), for shells that persist or display
    /// state names. Legacy shell variants return
    /// [`BindingError::InvalidTaskState`]; see [`TaskState::name`].
    pub fn task_state_name(&self, state: TaskState) -> Result<String, BindingError> {
        with_active(self, || state.name())?
    }

    /// Parse a canonical `wc-task-core` wire name back to a state.
    /// Matching is exact (no trimming or case folding); unknown names
    /// return [`BindingError::InvalidTaskState`] without echoing the
    /// input. See [`TaskState::parse_name`].
    pub fn parse_task_state(&self, name: String) -> Result<TaskState, BindingError> {
        with_active(self, || TaskState::parse_name(&name))?
    }

    /// Snapshot of a freshly queued task of `kind`, mirroring
    /// `wc-task-core`'s `Task::queued`. The returned record is an owned
    /// value copy; see [`TaskSnapshot`] for the ownership contract.
    pub fn queued_task(&self, kind: TaskKind) -> Result<TaskSnapshot, BindingError> {
        with_active(self, || TaskSnapshot::queued(kind))
    }

    /// Advance a task snapshot by one contract action and return the next
    /// snapshot, leaving the caller's copy unchanged. Illegal actions
    /// return [`BindingError::InvalidTransition`] and legacy shell states
    /// in the snapshot return [`BindingError::InvalidTaskState`]; see
    /// [`TaskSnapshot::apply`].
    /// Offer one mention delivery to this handle's single
    /// dedup ledger (shared with `channel_dedup_offer` and
    /// `consume_signal_frame`): `true` only the first time
    /// this (channel, message, seat) triple is seen through
    /// any of them, `false` for a re-delivery the shell must
    /// drop instead of double-firing. The ledger is bounded;
    /// a new triple beyond the per-handle cap fails closed
    /// with [`BindingError::InvalidArgument`] and is not
    /// recorded, while recorded triples still report `false`.
    /// Invalid ids return [`BindingError::InvalidArgument`].
    pub fn offer_mention(
        &self,
        channel_id: String,
        message_id: String,
        seat_id: String,
    ) -> Result<bool, BindingError> {
        with_active(self, || {
            let key = wc_channel::DedupKey::new(channel_id, message_id, seat_id)
                .map_err(|_| BindingError::InvalidArgument)?;
            let mut channel = self
                .channel
                .lock()
                .map_err(|_| BindingError::InvalidHandle)?;
            channel.offer_dedup(key)
        })?
    }

    /// Run one mention through `wc-channel` validation and the
    /// `wc-runtime` `WCM1` encode/decode codec, returning the decoded
    /// fields and encoded size. See [`MentionReceipt`].
    pub fn mention_codec_roundtrip(
        &self,
        channel_id: String,
        message_id: String,
        from_seat: String,
        targets: Vec<String>,
        sent_at_ms: u64,
    ) -> Result<MentionReceipt, BindingError> {
        with_active(self, || {
            mention_codec_roundtrip(channel_id, message_id, from_seat, targets, sent_at_ms)
        })?
    }

    /// Open the `wc-storage` file store rooted at `root_path` (the
    /// shell's sandbox directory; created if missing). One store per
    /// handle: a second open is a conflict and returns
    /// [`BindingError::InvalidArgument`] without replacing the open
    /// store, so a duplicate shell wiring cannot silently re-root
    /// live data. An empty path is also `InvalidArgument`; file I/O
    /// failure is [`BindingError::StorageUnavailable`], on which the
    /// shell falls back to its legacy storage path.
    pub fn storage_open(&self, root_path: String) -> Result<(), BindingError> {
        with_active(self, || {
            if root_path.trim().is_empty() {
                return Err(BindingError::InvalidArgument);
            }
            let mut slot = self
                .storage
                .lock()
                .map_err(|_| BindingError::InvalidHandle)?;
            if slot.is_some() {
                return Err(BindingError::InvalidArgument);
            }
            let store = wc_storage::FileStore::new(&root_path).map_err(map_storage_error)?;
            *slot = Some(store);
            Ok(())
        })?
    }

    /// Read one `wc-storage` value; `None` when the key is absent.
    /// Invalid namespace/key is [`BindingError::InvalidArgument`];
    /// storage not open or I/O failure is
    /// [`BindingError::StorageUnavailable`] (legacy fallback).
    pub fn storage_get(
        &self,
        namespace: String,
        key: String,
    ) -> Result<Option<Vec<u8>>, BindingError> {
        self.with_storage(|store| store.get(&namespace, &key))
    }

    /// Atomically write one `wc-storage` value (overwrite).
    pub fn storage_put(
        &self,
        namespace: String,
        key: String,
        value: Vec<u8>,
    ) -> Result<(), BindingError> {
        self.with_storage(|store| store.put(&namespace, &key, value))
    }

    /// Delete one `wc-storage` key; absent keys succeed silently.
    pub fn storage_delete(&self, namespace: String, key: String) -> Result<(), BindingError> {
        self.with_storage(|store| store.delete(&namespace, &key))
    }

    /// List sorted keys in one `wc-storage` namespace.
    pub fn storage_list_keys(&self, namespace: String) -> Result<Vec<String>, BindingError> {
        self.with_storage(|store| store.list_keys(&namespace))
    }

    /// Encode one mention plus its per-channel sequence position
    /// as a `wc-runtime` signal frame. See
    /// [`CoreHandle::consume_signal_frame`] for the consuming side;
    /// invalid fields or a zero `seq` return
    /// [`BindingError::InvalidArgument`].
    #[allow(clippy::too_many_arguments)]
    pub fn encode_signal_frame(
        &self,
        channel_id: String,
        message_id: String,
        from_seat: String,
        targets: Vec<String>,
        sent_at_ms: u64,
        seq: u64,
    ) -> Result<Vec<u8>, BindingError> {
        with_active(self, || {
            encode_signal_frame(channel_id, message_id, from_seat, targets, sent_at_ms, seq)
        })?
    }

    /// Strictly decode and consume one signal frame against this
    /// handle's per-channel sequence tracker and dedup ledger.
    /// Corrupt/truncated/oversized frames and duplicate or
    /// out-of-order sequences return
    /// [`BindingError::InvalidArgument`] and consume nothing; a
    /// consumed frame reports `fresh=false` when the same
    /// (channel, message, consumer seat) delivery was already
    /// seen. See [`SignalFrameReceipt`].
    pub fn consume_signal_frame(
        &self,
        frame_bytes: Vec<u8>,
        consumer_seat: String,
    ) -> Result<SignalFrameReceipt, BindingError> {
        with_active(self, || {
            let mut channel = self
                .channel
                .lock()
                .map_err(|_| BindingError::InvalidHandle)?;
            consume_signal_frame(&frame_bytes, consumer_seat, &mut channel)
        })?
    }

    /// Decide gateway routing for one host via `wc-gateway`:
    /// rule-set switches plus user suffix rules (later rules
    /// override earlier ones) -> action + matched-rule explanation.
    /// Invalid hosts/rules return [`BindingError::InvalidArgument`]
    /// without echoing input; no node or subscription data crosses
    /// this boundary. See [`GatewayDecision`].
    pub fn gateway_decide(
        &self,
        host: String,
        cn_direct_enabled: bool,
        foreign_node_enabled: bool,
        ad_block_enabled: bool,
        user_rules: Vec<GatewayUserRule>,
    ) -> Result<GatewayDecision, BindingError> {
        with_active(self, || {
            gateway_decide(
                host,
                cn_direct_enabled,
                foreign_node_enabled,
                ad_block_enabled,
                user_rules,
            )
        })?
    }

    pub fn gateway_parse_subscription(
        &self,
        input: String,
    ) -> Result<GatewaySubscriptionParse, BindingError> {
        with_active(self, || gateway_parse_subscription(input))?
    }
    pub fn gateway_judge_selection(
        &self,
        nodes: Vec<GatewaySelectionNode>,
        manual_id: Option<String>,
        current_id: Option<String>,
        failed_current: bool,
    ) -> Result<GatewaySelectionDecision, BindingError> {
        with_active(self, || {
            gateway_judge_selection(nodes, manual_id, current_id, failed_current)
        })?
    }
    #[allow(clippy::too_many_arguments)]
    pub fn gateway_judge_route(
        &self,
        host: String,
        cn_direct: bool,
        foreign_node: bool,
        ad_block: bool,
        custom: Vec<GatewayCustomRule>,
        bytedance: Vec<String>,
        cn: Vec<String>,
        foreign: Vec<String>,
        ad: Vec<String>,
    ) -> Result<GatewayRouteDecision, BindingError> {
        with_active(self, || {
            gateway_judge_route(
                host,
                cn_direct,
                foreign_node,
                ad_block,
                custom,
                bytedance,
                cn,
                foreign,
                ad,
            )
        })?
    }
    pub fn gateway_parse_rule_import(
        &self,
        input: String,
    ) -> Result<GatewayRuleImport, BindingError> {
        with_active(self, || gateway_parse_rule_import(input))?
    }
    pub fn gateway_tls_probe_plan(
        &self,
        server: String,
        sni: String,
        tls_verify: bool,
    ) -> Result<GatewayTlsProbePlan, BindingError> {
        with_active(self, || Ok(gateway_tls_probe_plan(server, sni, tls_verify)))?
    }
    pub fn gateway_is_public_address(&self, ip: String) -> Result<bool, BindingError> {
        with_active(self, || Ok(gateway_is_public_address(ip)))?
    }

    /// iOS app gateway whole block + core group judgments:
    /// see `gateway_ios` module docs. Lifecycle is checked
    /// before arguments; shells fall back to legacy Swift on
    /// any binding failure.
    pub fn gateway_ios_parse_subscription(
        &self,
        text: String,
    ) -> Result<GatewayIosSubscriptionParseResult, BindingError> {
        with_active(self, || gateway_ios_parse_subscription(text))?
    }

    pub fn gateway_ios_validate_node(
        &self,
        config: GatewayIosNodeConfig,
    ) -> Result<Option<String>, BindingError> {
        with_active(self, || gateway_ios_validate_node(config))?
    }

    pub fn gateway_ios_region(&self, name: String) -> Result<String, BindingError> {
        with_active(self, || gateway_ios_region(name))?
    }

    pub fn gateway_ios_parse_rule_text(
        &self,
        text: String,
    ) -> Result<GatewayIosRuleTextParseResult, BindingError> {
        with_active(self, || gateway_ios_parse_rule_text(text))?
    }

    pub fn gateway_ios_rule_clash_line(
        &self,
        rule: GatewayIosRule,
    ) -> Result<String, BindingError> {
        with_active(self, || gateway_ios_rule_clash_line(rule))?
    }

    pub fn gateway_ios_route_resolve(
        &self,
        host: String,
        user_rules: Vec<GatewayIosRule>,
        ad_block_enabled: bool,
        kernel_available: bool,
        selected_node_name: Option<String>,
    ) -> Result<GatewayIosRouteDecision, BindingError> {
        with_active(self, || {
            gateway_ios_route_resolve(
                host,
                user_rules,
                ad_block_enabled,
                kernel_available,
                selected_node_name,
            )
        })?
    }

    pub fn gateway_ios_load_gate(
        &self,
        enabled: bool,
        proxy_port: Option<u16>,
        proxy_applied: bool,
        route: GatewayIosRoute,
        kernel_available: bool,
        selected_node_name: Option<String>,
    ) -> Result<GatewayIosLoadGateDecision, BindingError> {
        with_active(self, || {
            gateway_ios_load_gate(
                enabled,
                proxy_port,
                proxy_applied,
                route,
                kernel_available,
                selected_node_name,
            )
        })?
    }

    pub fn gateway_ios_store_apply_succeeded(
        &self,
        applied: bool,
        needs_confirm: bool,
        confirmed: bool,
    ) -> Result<bool, BindingError> {
        with_active(self, || {
            gateway_ios_store_apply_succeeded(applied, needs_confirm, confirmed)
        })?
    }

    pub fn gateway_ios_sort_latencies(
        &self,
        latencies: Vec<GatewayIosNodeLatency>,
    ) -> Result<Vec<GatewayIosNodeLatency>, BindingError> {
        with_active(self, || gateway_ios_sort_latencies(latencies))?
    }

    pub fn gateway_ios_pick_fastest(
        &self,
        latencies: Vec<GatewayIosNodeLatency>,
    ) -> Result<Option<String>, BindingError> {
        with_active(self, || gateway_ios_pick_fastest(latencies))?
    }

    pub fn gateway_ios_next_after_failure(
        &self,
        current_name: Option<String>,
        latencies: Vec<GatewayIosNodeLatency>,
        failed_names: Vec<String>,
    ) -> Result<Option<String>, BindingError> {
        with_active(self, || {
            gateway_ios_next_after_failure(current_name, latencies, failed_names)
        })?
    }

    pub fn gateway_ios_active_node_name(
        &self,
        current_name: Option<String>,
        manual_name: Option<String>,
        auto_name: Option<String>,
        available_names: Vec<String>,
    ) -> Result<Option<String>, BindingError> {
        with_active(self, || {
            gateway_ios_active_node_name(current_name, manual_name, auto_name, available_names)
        })?
    }

    pub fn gateway_ios_failover_record_failure(
        &self,
        gate: GatewayIosFailoverGate,
        now_ms: i64,
    ) -> Result<GatewayIosFailoverOutcome, BindingError> {
        with_active(self, || gateway_ios_failover_record_failure(gate, now_ms))?
    }

    pub fn gateway_ios_failover_record_success(
        &self,
        gate: GatewayIosFailoverGate,
    ) -> Result<GatewayIosFailoverGate, BindingError> {
        with_active(self, || gateway_ios_failover_record_success(gate))?
    }

    pub fn gateway_ios_subscription_should_update(
        &self,
        url: String,
        last_updated_at_ms: i64,
        interval_hours: i64,
        now_ms: i64,
    ) -> Result<bool, BindingError> {
        with_active(self, || {
            gateway_ios_subscription_should_update(url, last_updated_at_ms, interval_hours, now_ms)
        })?
    }

    pub fn gateway_ios_subscription_is_due(
        &self,
        last_updated_at_ms: i64,
        interval_hours: i64,
        now_ms: i64,
    ) -> Result<bool, BindingError> {
        with_active(self, || {
            gateway_ios_subscription_is_due(last_updated_at_ms, interval_hours, now_ms)
        })?
    }

    pub fn gateway_ios_clamp_interval_hours(
        &self,
        text: String,
        fallback: i64,
    ) -> Result<i64, BindingError> {
        with_active(self, || gateway_ios_clamp_interval_hours(text, fallback))?
    }

    pub fn gateway_ios_speed_test_precheck(
        &self,
        server: String,
        port: i64,
        timeout_ms: i64,
    ) -> Result<Option<String>, BindingError> {
        with_active(self, || {
            gateway_ios_speed_test_precheck(server, port, timeout_ms)
        })?
    }

    pub fn gateway_ios_speed_test_result(
        &self,
        node_name: String,
        latency_ms: Option<i64>,
        error: Option<String>,
    ) -> Result<GatewayIosNodeLatency, BindingError> {
        with_active(self, || {
            gateway_ios_speed_test_result(node_name, latency_ms, error)
        })?
    }

    pub fn gateway_ios_switch_log_append(
        &self,
        records: Vec<GatewayIosSwitchRecord>,
        record: GatewayIosSwitchRecord,
        capacity: i64,
    ) -> Result<Vec<GatewayIosSwitchRecord>, BindingError> {
        with_active(self, || {
            gateway_ios_switch_log_append(records, record, capacity)
        })?
    }

    pub fn gateway_ios_switch_log_lines(
        &self,
        records: Vec<GatewayIosSwitchRecord>,
    ) -> Result<Vec<String>, BindingError> {
        with_active(self, || gateway_ios_switch_log_lines(records))?
    }

    pub fn gateway_ios_subscription_cleanup(
        &self,
        manual_name: Option<String>,
        auto_name: Option<String>,
        current_name: Option<String>,
        latency_names: Vec<String>,
        available_names: Vec<String>,
    ) -> Result<GatewayIosSubscriptionCleanup, BindingError> {
        with_active(self, || {
            gateway_ios_subscription_cleanup(
                manual_name,
                auto_name,
                current_name,
                latency_names,
                available_names,
            )
        })?
    }

    pub fn gateway_ios_speed_selection(
        &self,
        manual_name: Option<String>,
        current_name: Option<String>,
        latencies: Vec<GatewayIosNodeLatency>,
    ) -> Result<GatewayIosSpeedSelection, BindingError> {
        with_active(self, || {
            gateway_ios_speed_selection(manual_name, current_name, latencies)
        })?
    }

    #[allow(clippy::too_many_arguments)]
    pub fn gateway_core_group_apply(
        &self,
        group_name: String,
        nodes: Vec<GatewayCoreNode>,
        strategy: GatewaySelectorStrategy,
        max_latency_ms: u32,
        health: Vec<GatewayCoreHealth>,
        rr_cursor: u32,
        last_selected: Option<u32>,
        operation: GatewayCoreGroupOperation,
        operation_index: Option<u32>,
    ) -> Result<GatewayCoreGroupResult, BindingError> {
        with_active(self, || {
            gateway_core_group_apply(
                group_name,
                nodes,
                strategy,
                max_latency_ms,
                health,
                rr_cursor,
                last_selected,
                operation,
                operation_index,
            )
        })?
    }

    pub fn gateway_validate_user_rules(
        &self,
        rules: Vec<GatewayUserRule>,
    ) -> Result<Option<String>, BindingError> {
        with_active(self, || gateway_validate_user_rules(rules))?
    }

    pub fn gateway_dedup_user_rules(
        &self,
        rules: Vec<GatewayUserRule>,
    ) -> Result<Vec<GatewayUserRule>, BindingError> {
        with_active(self, || gateway_dedup_user_rules(rules))?
    }

    pub fn apply_task_transition(
        &self,
        task: TaskSnapshot,
        action: String,
    ) -> Result<TaskSnapshot, BindingError> {
        with_active(self, || task.apply(&action))?
    }
}

impl CoreHandle {
    fn with_storage<T>(
        &self,
        operation: impl FnOnce(&wc_storage::FileStore) -> Result<T, wc_storage::StorageError>,
    ) -> Result<T, BindingError> {
        with_active(self, || {
            let slot = self
                .storage
                .lock()
                .map_err(|_| BindingError::InvalidHandle)?;
            let store = slot.as_ref().ok_or(BindingError::StorageUnavailable)?;
            operation(store).map_err(map_storage_error)
        })?
    }

    /// Test-only: poison the lifecycle mutex the way a panic while
    /// holding it would, so tests can pin the `InvalidHandle` mapping.
    #[cfg(test)]
    pub(crate) fn poison_lifecycle_for_test(&self) {
        let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let _guard = self.lifecycle.lock().expect("lock before poison");
            panic!("poison the lifecycle mutex");
        }));
    }

    pub fn validate(&self) -> Result<(), BindingError> {
        let lifecycle = lock_lifecycle(self)?;
        if lifecycle.handle_id == 0 {
            return Err(BindingError::InvalidHandle);
        }
        if lifecycle.closed {
            return Err(BindingError::HandleClosed);
        }
        Ok(())
    }

    pub fn echo_task_state(&self, state: i32) -> Result<i32, String> {
        self.echo_task_state_checked(state)
            .map_err(|error| error.to_string())
    }
}

fn map_storage_error(error: wc_storage::StorageError) -> BindingError {
    match error {
        wc_storage::StorageError::KeyInvalid(_) => BindingError::InvalidArgument,
        _ => BindingError::StorageUnavailable,
    }
}
