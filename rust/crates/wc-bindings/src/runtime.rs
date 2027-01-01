// whole-runtime session wiring
//! Whole `wc-runtime` session across the FFI boundary.
//!
//! One [`RuntimeState`] per [`CoreHandle`], opened under a shell
//! sandbox root. Every runtime block is reachable: the durable
//! [`ExecutorHost`] ledger, the [`AsyncExecutorHost`] worker pool,
//! TCP frame transport ([`TcpFrameServer`] / [`TcpFrameConnection`]
//! over [`FrameReader`] / [`FrameWriter`]), and the persistent
//! stores ([`PersistentAudit`], [`PersistentTaskService`],
//! [`ChannelInbox`], [`PersistentHand`], [`PersistentGateway`]).
//! Each persistent block owns its own `FileStore` on the same root;
//! their namespaces are distinct, so slots never collide.
//!
//! Executor callbacks cannot cross UniFFI, so hosted jobs run a
//! validating executor (non-empty, bounded, UTF-8, no control
//! bytes; output is a length + digest receipt, never the payload
//! echoed back) and hand commands run a gate executor (action
//! whitelist, dangerous-action confirmation, unknown actions
//! denied). That cross-FFI limit is real: neither executor can
//! perform the shell's device IO, and shells must not treat an
//! `executed` verdict here as proof the device action happened.
//! What is real runtime code is the validation, gate, ledger,
//! persistence, recovery and fail-closed rules around them.
//! Shells keep their legacy paths authoritative and fall back
//! whenever a call here returns an error; only an explicit hand
//! `denied` verdict may block legacy dispatch.
//!
//! SPDX-License-Identifier: Apache-2.0

use std::io::Cursor;
use std::sync::Mutex;
use std::time::Duration;

use wc_channel::{DedupKey, DedupVerdict, MentionSignal};
use wc_gateway::subscription::{SelectorStrategy, SubNode, SubscriptionGroup};
use wc_gateway::{GatewayConfig, Rule, RuleAction, RuleSource};
use wc_hand::{Action, Command, Executor, Outcome, Risk, Target};
use wc_protocol::{Frame, MessageType};
use wc_runtime::{
    AsyncExecutorHost, ChannelInbox, ExecutorHost, FrameReader, FrameWriter, HostDispatch,
    HostExecutor, HostJob, HostOutcome, HostReceipt, HostState, PersistentAudit, PersistentGateway,
    PersistentHand, PersistentTaskService, RuntimeError, TcpFrameConnection, TcpFrameServer,
};
use wc_storage::FileStore;
use wc_task_server::StartTask;

use crate::error::BindingError;
use crate::gateway::GatewayUserRule;
use crate::handle::{with_active, CoreHandle};

/// Receipt for one hosted job (sync or async host).
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct RuntimeJobReceipt {
    pub key: String,
    pub duplicate: bool,
    /// queued / running / finished.
    pub state: String,
    /// completed / failed / timed_out / cancelled, empty while pending.
    pub outcome: String,
    pub output: Vec<u8>,
    pub error: String,
}

/// Snapshot of every runtime block in the open session.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct RuntimeStatus {
    pub host_pending: u64,
    pub host_recovered_running: u64,
    pub async_pending: u64,
    pub async_recovered_running: u64,
    pub audit_entries: u64,
    pub audit_head_hash: u64,
    pub task_count: u64,
    pub inbox_len: u64,
    pub hand_stopped: bool,
    pub gateway_rules: u64,
    pub gateway_nodes: u64,
    pub tcp_server_addr: String,
    pub tcp_connections: u64,
}

/// Largest hosted-job payload the validating executor accepts;
/// mirrors the host ledger bound (`MAX_HOST_PAYLOAD_LEN`).
const MAX_VALIDATED_PAYLOAD: usize = 65_536;

/// FNV-1a 64 digest (std-only, deterministic across runs).
fn fnv1a64(bytes: &[u8]) -> u64 {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for b in bytes {
        hash ^= u64::from(*b);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

/// Validating hosted-job executor: the cross-FFI substitute for a
/// shell callback. It really validates the payload (non-empty,
/// bounded, UTF-8, no control bytes besides tab/newline) and
/// produces a digest receipt as the job output, so the durable
/// ledger records proof of what was accepted without echoing the
/// payload back. Invalid payloads fail the job (`failed`
/// outcome), they are never reported completed.
struct ValidatingHostExecutor;

impl HostExecutor for ValidatingHostExecutor {
    fn execute(
        &mut self,
        dispatch: &HostDispatch,
        _cancel: &wc_runtime::HostCancelToken,
    ) -> Result<Vec<u8>, String> {
        let payload = dispatch.payload();
        if payload.is_empty() {
            return Err("payload_empty".to_string());
        }
        if payload.len() > MAX_VALIDATED_PAYLOAD {
            return Err("payload_too_large".to_string());
        }
        let text = std::str::from_utf8(payload).map_err(|_| "payload_not_utf8".to_string())?;
        if text
            .chars()
            .any(|c| c.is_control() && c != '\n' && c != '\t' && c != '\r')
        {
            return Err("payload_control_bytes".to_string());
        }
        use std::collections::hash_map::DefaultHasher;
        use std::hash::{Hash, Hasher};
        let mut sip = DefaultHasher::new();
        text.hash(&mut sip);
        Ok(format!(
            "validated:len={}:fnv1a64={:016x}:sip={:016x}",
            payload.len(),
            fnv1a64(payload),
            sip.finish()
        )
        .into_bytes())
    }
}

/// Action labels the gate executor accepts: the Android screen-leg
/// namespace (`screen_*`, bounded, `[a-z0-9_]` only). Anything
/// outside it is an unknown action and is denied, never executed.
fn hand_label_whitelisted(label: &str) -> bool {
    label.len() > "screen_".len()
        && label.len() <= 64
        && label.starts_with("screen_")
        && label
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_')
}

/// Labels that are dangerous regardless of the caller's risk flag:
/// irreversible or outward-facing screen actions. Without explicit
/// user confirmation they need confirmation, even for the own-app
/// target the core gate fast-paths.
fn hand_label_dangerous(label: &str) -> bool {
    [
        "uninstall",
        "delete",
        "pay",
        "install",
        "grant",
        "force_stop",
        "kill",
        "clear_cache",
    ]
    .iter()
    .any(|needle| label.contains(needle))
}

/// Gate hand executor: validates the command shape again at
/// execution time (whitelist, argument bounds, dangerous-action
/// confirmation) and returns a validation receipt. It performs no
/// device IO (callbacks cannot cross UniFFI); the shell's legacy
/// path remains the real executor, and `executed` here only means
/// "gate + validation passed and the ledger recorded it".
struct GateHandExecutor;

impl Executor for GateHandExecutor {
    fn execute(&mut self, cmd: &Command) -> Result<String, wc_hand::HandError> {
        if cmd.id.is_empty() || cmd.actor.is_empty() || cmd.target.package.is_empty() {
            return Err(wc_hand::HandError::InvalidField("command"));
        }
        if cmd.target.password_field {
            return Err(wc_hand::HandError::InvalidField("password_field"));
        }
        let label = match &cmd.action {
            Action::ActivateControl { label } => label.as_str(),
            // Only labelled screen-leg actions cross this boundary;
            // every other action shape is unknown here and denied.
            _ => return Err(wc_hand::HandError::InvalidField("action")),
        };
        if !hand_label_whitelisted(label) {
            return Err(wc_hand::HandError::InvalidField("unknown_action"));
        }
        if (hand_label_dangerous(label) || cmd.risk == Risk::Dangerous) && !cmd.user_confirmed {
            return Err(wc_hand::HandError::InvalidField("needs_confirmation"));
        }
        Ok(format!(
            "validated:{label}:fnv1a64={:016x}",
            fnv1a64(label.as_bytes())
        ))
    }
}

/// The whole runtime session. `Debug` is manual: several blocks
/// hold threads/sockets.
pub(crate) struct RuntimeState {
    host: ExecutorHost<FileStore>,
    async_host: Option<AsyncExecutorHost>,
    audit: PersistentAudit<FileStore>,
    tasks: PersistentTaskService<FileStore>,
    inbox: ChannelInbox<FileStore>,
    hand: PersistentHand<FileStore>,
    gateway: PersistentGateway<FileStore>,
    tcp_server: Option<TcpFrameServer>,
    tcp_conn: Option<TcpFrameConnection>,
}

impl std::fmt::Debug for RuntimeState {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("RuntimeState")
            .field("host_pending", &self.host.pending_len())
            .field("inbox_len", &self.inbox.len())
            .finish_non_exhaustive()
    }
}

fn map_err(_: RuntimeError) -> BindingError {
    // Runtime/storage failure: shells fall back to legacy paths.
    // Input-shaped failures are validated before this point.
    BindingError::StorageUnavailable
}

fn receipt(r: &HostReceipt) -> RuntimeJobReceipt {
    let (outcome, output, error) = match r.outcome() {
        Some(HostOutcome::Completed { output }) => {
            ("completed".to_string(), output.clone(), String::new())
        }
        Some(HostOutcome::Failed { error }) => ("failed".to_string(), Vec::new(), error.clone()),
        Some(HostOutcome::TimedOut) => ("timed_out".to_string(), Vec::new(), String::new()),
        Some(HostOutcome::Cancelled) => ("cancelled".to_string(), Vec::new(), String::new()),
        None => (String::new(), Vec::new(), String::new()),
    };
    RuntimeJobReceipt {
        key: r.key().to_string(),
        duplicate: r.duplicate(),
        state: match r.state() {
            HostState::Queued => "queued",
            HostState::Running => "running",
            HostState::Finished => "finished",
        }
        .to_string(),
        outcome,
        output,
        error,
    }
}

fn job(key: String, payload: Vec<u8>, deadline_ms: i64) -> Result<HostJob, BindingError> {
    let job = HostJob::new(key, payload).map_err(|_| BindingError::InvalidArgument)?;
    Ok(if deadline_ms >= 0 {
        job.deadline_ms(deadline_ms as u64)
    } else {
        job
    })
}

impl RuntimeState {
    fn open(root: &str, capacity: u32, workers: u32, now_ms: u64) -> Result<Self, BindingError> {
        if root.trim().is_empty()
            || capacity == 0
            || capacity > 4096
            || workers == 0
            || workers > 64
        {
            return Err(BindingError::InvalidArgument);
        }
        let store = |_: &str| FileStore::new(root).map_err(|_| BindingError::StorageUnavailable);
        let host = ExecutorHost::open(store("host")?, capacity as usize).map_err(map_err)?;
        let async_host = AsyncExecutorHost::open(
            store("async")?,
            capacity as usize,
            workers as usize,
            now_ms,
            || ValidatingHostExecutor,
        )
        .map_err(map_err)?;
        Ok(Self {
            host,
            async_host: Some(async_host),
            audit: PersistentAudit::open(store("audit")?).map_err(map_err)?,
            tasks: PersistentTaskService::open(store("tasks")?).map_err(map_err)?,
            inbox: ChannelInbox::open(store("inbox")?).map_err(map_err)?,
            hand: PersistentHand::open(store("hand")?).map_err(map_err)?,
            gateway: PersistentGateway::open(store("gateway")?).map_err(map_err)?,
            tcp_server: None,
            tcp_conn: None,
        })
    }

    fn status(&self) -> RuntimeStatus {
        RuntimeStatus {
            host_pending: self.host.pending_len() as u64,
            host_recovered_running: self.host.recovered_running() as u64,
            async_pending: self
                .async_host
                .as_ref()
                .and_then(|h| h.pending_len().ok())
                .unwrap_or(0) as u64,
            async_recovered_running: self
                .async_host
                .as_ref()
                .map(|h| h.recovered_running() as u64)
                .unwrap_or(0),
            audit_entries: self.audit.log().len() as u64,
            audit_head_hash: self.audit.log().head_hash(),
            task_count: self.tasks.service().list_all().len() as u64,
            inbox_len: self.inbox.len() as u64,
            hand_stopped: self.hand.is_stopped(),
            gateway_rules: self.gateway.user_rules().len() as u64,
            gateway_nodes: self
                .gateway
                .subscription()
                .map(|g| g.nodes().len() as u64)
                .unwrap_or(0),
            tcp_server_addr: self
                .tcp_server
                .as_ref()
                .map(|s| s.local_addr().to_string())
                .unwrap_or_default(),
            tcp_connections: self
                .tcp_server
                .as_ref()
                .map(|s| s.connection_count() as u64)
                .unwrap_or(0),
        }
    }
}

#[uniffi::export]
impl CoreHandle {
    /// Open the whole runtime session under `root_path` (shell
    /// sandbox). A second open on one handle is a conflict.
    pub fn runtime_open(
        &self,
        root_path: String,
        capacity: u32,
        workers: u32,
        now_ms: u64,
    ) -> Result<RuntimeStatus, BindingError> {
        with_active(self, || {
            let mut slot = self
                .runtime
                .lock()
                .map_err(|_| BindingError::InvalidHandle)?;
            if slot.is_some() {
                return Err(BindingError::InvalidArgument);
            }
            let state = RuntimeState::open(&root_path, capacity, workers, now_ms)?;
            let status = state.status();
            *slot = Some(state);
            Ok(status)
        })?
    }

    /// Snapshot every runtime block; error when not open.
    pub fn runtime_status(&self) -> Result<RuntimeStatus, BindingError> {
        self.with_runtime(|s| Ok(s.status()))
    }

    /// Shut down async host + TCP and drop the session. Persistent
    /// state stays on disk for the next open (restart recovery).
    pub fn runtime_close(&self) -> Result<(), BindingError> {
        with_active(self, || {
            let mut slot = self
                .runtime
                .lock()
                .map_err(|_| BindingError::InvalidHandle)?;
            if let Some(mut state) = slot.take() {
                if let Some(async_host) = state.async_host.take() {
                    async_host.shutdown();
                }
                if let Some(server) = state.tcp_server.take() {
                    server.shutdown();
                }
                if let Some(conn) = state.tcp_conn.take() {
                    let _ = conn.shutdown();
                }
            }
            Ok(())
        })?
    }

    /// Submit to the durable ExecutorHost ledger (idempotent key).
    pub fn runtime_host_submit(
        &self,
        key: String,
        payload: Vec<u8>,
        deadline_ms: i64,
        now_ms: u64,
    ) -> Result<RuntimeJobReceipt, BindingError> {
        self.with_runtime(|s| {
            let r = s
                .host
                .submit(job(key, payload, deadline_ms)?, now_ms)
                .map_err(map_err)?;
            Ok(receipt(&r))
        })
    }

    /// Dispatch one queued host job through the validating executor.
    pub fn runtime_host_run_next(
        &self,
        now_ms: u64,
    ) -> Result<Option<RuntimeJobReceipt>, BindingError> {
        self.with_runtime(|s| {
            let r = s
                .host
                .run_next(now_ms, &mut ValidatingHostExecutor)
                .map_err(map_err)?;
            Ok(r.as_ref().map(receipt))
        })
    }

    pub fn runtime_host_cancel(&self, key: String) -> Result<bool, BindingError> {
        self.with_runtime(|s| s.host.cancel(&key).map_err(map_err))
    }

    pub fn runtime_host_pending_keys(&self) -> Result<Vec<String>, BindingError> {
        self.with_runtime(|s| Ok(s.host.pending_keys()))
    }

    /// Submit to the AsyncExecutorHost worker pool.
    pub fn runtime_async_submit(
        &self,
        key: String,
        payload: Vec<u8>,
        deadline_ms: i64,
        now_ms: u64,
    ) -> Result<RuntimeJobReceipt, BindingError> {
        self.with_runtime(|s| {
            let host = s
                .async_host
                .as_ref()
                .ok_or(BindingError::StorageUnavailable)?;
            let r = host
                .submit(job(key, payload, deadline_ms)?, now_ms)
                .map_err(map_err)?;
            Ok(receipt(&r))
        })
    }

    pub fn runtime_async_get(
        &self,
        key: String,
    ) -> Result<Option<RuntimeJobReceipt>, BindingError> {
        self.with_runtime(|s| {
            let host = s
                .async_host
                .as_ref()
                .ok_or(BindingError::StorageUnavailable)?;
            let view = host.get(&key).map_err(map_err)?;
            Ok(view.map(|v| {
                let (outcome, output, error) = match v.outcome() {
                    Some(HostOutcome::Completed { output }) => {
                        ("completed".to_string(), output.clone(), String::new())
                    }
                    Some(HostOutcome::Failed { error }) => {
                        ("failed".to_string(), Vec::new(), error.clone())
                    }
                    Some(HostOutcome::TimedOut) => {
                        ("timed_out".to_string(), Vec::new(), String::new())
                    }
                    Some(HostOutcome::Cancelled) => {
                        ("cancelled".to_string(), Vec::new(), String::new())
                    }
                    None => (String::new(), Vec::new(), String::new()),
                };
                RuntimeJobReceipt {
                    key: v.key().to_string(),
                    duplicate: false,
                    state: match v.state() {
                        HostState::Queued => "queued",
                        HostState::Running => "running",
                        HostState::Finished => "finished",
                    }
                    .to_string(),
                    outcome,
                    output,
                    error,
                }
            }))
        })
    }

    pub fn runtime_async_cancel(&self, key: String) -> Result<bool, BindingError> {
        self.with_runtime(|s| {
            let host = s
                .async_host
                .as_ref()
                .ok_or(BindingError::StorageUnavailable)?;
            host.cancel(&key).map_err(map_err)
        })
    }

    /// Append one persistent audit entry; returns its seq.
    pub fn runtime_audit_append(
        &self,
        at_ms: u64,
        actor: String,
        action: String,
        detail: String,
    ) -> Result<u64, BindingError> {
        if actor.is_empty() || action.is_empty() {
            return Err(BindingError::InvalidArgument);
        }
        self.with_runtime(|s| {
            s.audit
                .append(at_ms, actor, action, detail)
                .map_err(map_err)
        })
    }

    /// Start one task in the persistent task ledger; returns id.
    pub fn runtime_task_start(
        &self,
        agent_id: String,
        goal: String,
        project_id: String,
        now_ms: u64,
    ) -> Result<String, BindingError> {
        self.with_runtime(|s| {
            let req = StartTask::new(agent_id, goal, project_id)
                .map_err(|_| BindingError::InvalidArgument)?;
            s.tasks
                .mutate(|svc| {
                    svc.register_agent(req.agent_id())?;
                    svc.start_task(req, now_ms / 1000)
                })
                .map_err(map_err)?
                .map_err(|_| BindingError::InvalidArgument)
        })
    }

    pub fn runtime_task_count(&self) -> Result<u64, BindingError> {
        self.with_runtime(|s| Ok(s.tasks.service().list_all().len() as u64))
    }

    /// Offer one delivery to the persistent ChannelInbox:
    /// true fresh, false duplicate (survives restart).
    pub fn runtime_inbox_offer(
        &self,
        channel_id: String,
        message_id: String,
        seat_id: String,
    ) -> Result<bool, BindingError> {
        self.with_runtime(|s| {
            let key = DedupKey::new(channel_id, message_id, seat_id)
                .map_err(|_| BindingError::InvalidArgument)?;
            Ok(matches!(
                s.inbox.offer(key).map_err(map_err)?,
                DedupVerdict::Fresh
            ))
        })
    }

    /// Offer a mention to the persistent inbox for `seat_id`.
    pub fn runtime_inbox_offer_mention(
        &self,
        channel_id: String,
        message_id: String,
        from_seat: String,
        targets: Vec<String>,
        sent_at_ms: u64,
        seat_id: String,
    ) -> Result<bool, BindingError> {
        self.with_runtime(|s| {
            let mention =
                MentionSignal::new(channel_id, message_id, from_seat, targets, sent_at_ms)
                    .map_err(|_| BindingError::InvalidArgument)?;
            Ok(matches!(
                s.inbox.offer_mention(&mention, &seat_id).map_err(map_err)?,
                DedupVerdict::Fresh
            ))
        })
    }

    /// Submit one hand command through the persistent gate.
    /// Returns executed / needs_confirmation / denied:reason.
    #[allow(clippy::too_many_arguments)]
    pub fn runtime_hand_submit(
        &self,
        at_ms: i64,
        command_id: String,
        actor: String,
        label: String,
        package: String,
        dangerous: bool,
        user_confirmed: bool,
    ) -> Result<String, BindingError> {
        if command_id.is_empty() || actor.is_empty() || label.is_empty() || package.is_empty() {
            return Err(BindingError::InvalidArgument);
        }
        if !hand_label_whitelisted(&label) {
            // Unknown action: denied verdict, audited in the
            // persistent ledger, command id not consumed.
            return self.with_runtime(|s| {
                let _ = s.audit.append(
                    at_ms.max(0) as u64,
                    actor.clone(),
                    "hand_denied".to_string(),
                    label.clone(),
                );
                Ok("denied:UnknownAction".to_string())
            });
        }
        if (hand_label_dangerous(&label) || dangerous) && !user_confirmed {
            // Dangerous without confirmation needs confirmation
            // even when the core gate would fast-path an own-app
            // target; not submitted, so a confirmed retry works.
            return Ok("needs_confirmation".to_string());
        }
        self.with_runtime(|s| {
            let cmd = Command {
                id: command_id,
                actor,
                action: Action::ActivateControl { label },
                target: Target {
                    package,
                    password_field: false,
                },
                risk: if dangerous {
                    Risk::Dangerous
                } else {
                    Risk::Normal
                },
                timeout_ms: 5_000,
                user_confirmed,
            };
            let outcome = s
                .hand
                .submit(at_ms, &cmd, &mut GateHandExecutor)
                .map_err(map_err)?;
            Ok(match outcome {
                Outcome::Executed(detail) => format!("executed:{detail}"),
                Outcome::NeedsConfirmation => "needs_confirmation".to_string(),
                Outcome::Denied(reason) => format!("denied:{reason:?}"),
            })
        })
    }

    pub fn runtime_hand_emergency_stop(
        &self,
        at_ms: i64,
        actor: String,
    ) -> Result<(), BindingError> {
        self.with_runtime(|s| s.hand.emergency_stop(at_ms, &actor).map_err(map_err))
    }

    pub fn runtime_hand_reset_stop(&self, at_ms: i64, actor: String) -> Result<(), BindingError> {
        self.with_runtime(|s| s.hand.reset_stop(at_ms, &actor).map_err(map_err))
    }

    /// Persist gateway config + user rules, then decide one host.
    /// Returns direct / node / reject.
    pub fn runtime_gateway_decide(
        &self,
        host: String,
        cn_direct_enabled: bool,
        foreign_node_enabled: bool,
        ad_block_enabled: bool,
        user_rules: Vec<GatewayUserRule>,
    ) -> Result<String, BindingError> {
        self.with_runtime(|s| {
            s.gateway
                .set_config(GatewayConfig {
                    cn_direct_enabled,
                    foreign_node_enabled,
                    ad_block_enabled,
                })
                .map_err(map_err)?;
            let rules: Vec<Rule> = user_rules
                .iter()
                .map(|r| {
                    Rule::new(
                        &r.suffix,
                        match r.action {
                            crate::gateway::GatewayAction::Direct => RuleAction::Direct,
                            crate::gateway::GatewayAction::Node => RuleAction::Node,
                            crate::gateway::GatewayAction::Reject => RuleAction::Reject,
                        },
                        RuleSource::User,
                    )
                })
                .collect();
            s.gateway.set_user_rules(rules).map_err(map_err)?;
            let decision = s.gateway.decide(&host).map_err(map_err)?;
            Ok(format!("{:?}", decision.action()).to_lowercase())
        })
    }

    /// Replace the persistent subscription group (node names only;
    /// no credentials cross this boundary).
    pub fn runtime_gateway_set_subscription(
        &self,
        name: String,
        node_names: Vec<String>,
    ) -> Result<(), BindingError> {
        if name.trim().is_empty() || node_names.iter().any(|n| n.trim().is_empty()) {
            return Err(BindingError::InvalidArgument);
        }
        self.with_runtime(|s| {
            let nodes = node_names.iter().map(|n| SubNode::new(n, None)).collect();
            let group = SubscriptionGroup::new(&name, nodes, SelectorStrategy::RoundRobin, 5_000);
            s.gateway.set_subscription(Some(group)).map_err(map_err)
        })
    }

    /// Select / fail over / mark health on the persistent group.
    /// Returns selected index, or -1 when none.
    pub fn runtime_gateway_select(&self, failover: bool) -> Result<i64, BindingError> {
        self.with_runtime(|s| {
            let picked = if failover {
                s.gateway.failover()
            } else {
                s.gateway.select()
            }
            .map_err(map_err)?;
            Ok(picked.map(|i| i as i64).unwrap_or(-1))
        })
    }

    pub fn runtime_gateway_mark_health(
        &self,
        index: u32,
        success: bool,
    ) -> Result<bool, BindingError> {
        self.with_runtime(|s| {
            if success {
                s.gateway.mark_success(index as usize)
            } else {
                s.gateway.mark_failure(index as usize)
            }
            .map_err(map_err)
        })
    }

    /// Bind the TCP frame server; returns its local address.
    pub fn runtime_tcp_bind(&self, addr: String, capacity: u32) -> Result<String, BindingError> {
        if capacity == 0 || capacity > 4096 {
            return Err(BindingError::InvalidArgument);
        }
        self.with_runtime(|s| {
            if s.tcp_server.is_some() {
                return Err(BindingError::InvalidArgument);
            }
            let server = TcpFrameServer::bind(addr.as_str(), capacity as usize)
                .map_err(|_| BindingError::StorageUnavailable)?;
            let local = server.local_addr().to_string();
            s.tcp_server = Some(server);
            Ok(local)
        })
    }

    /// Receive one frame payload from the TCP server (timeout ms).
    pub fn runtime_tcp_recv(&self, timeout_ms: u64) -> Result<Option<Vec<u8>>, BindingError> {
        self.with_runtime(|s| {
            let server = s
                .tcp_server
                .as_ref()
                .ok_or(BindingError::StorageUnavailable)?;
            Ok(server
                .recv_frame_timeout(Duration::from_millis(timeout_ms))
                .map(|f| f.payload().to_vec()))
        })
    }

    /// Connect the TCP frame client to `addr`.
    pub fn runtime_tcp_connect(&self, addr: String) -> Result<String, BindingError> {
        self.with_runtime(|s| {
            let conn = TcpFrameConnection::connect(addr.as_str())
                .map_err(|_| BindingError::StorageUnavailable)?;
            let peer = conn.peer_addr().to_string();
            s.tcp_conn = Some(conn);
            Ok(peer)
        })
    }

    /// Send one Signal frame payload over the TCP client.
    pub fn runtime_tcp_send(&self, payload: Vec<u8>) -> Result<(), BindingError> {
        self.with_runtime(|s| {
            let frame = Frame::new(MessageType::Signal, payload)
                .map_err(|_| BindingError::InvalidArgument)?;
            let conn = s
                .tcp_conn
                .as_mut()
                .ok_or(BindingError::StorageUnavailable)?;
            conn.send_frame(&frame).map_err(map_err)
        })
    }

    /// Frame stream roundtrip through FrameWriter/FrameReader
    /// (resync included): write payload, read it back.
    pub fn runtime_frame_roundtrip(&self, payload: Vec<u8>) -> Result<Vec<u8>, BindingError> {
        self.with_runtime(|_| {
            let frame = Frame::new(MessageType::Signal, payload)
                .map_err(|_| BindingError::InvalidArgument)?;
            let mut writer = FrameWriter::new(Vec::new());
            writer.write_frame(&frame).map_err(map_err)?;
            let bytes = writer.into_inner();
            let mut reader = FrameReader::new(Cursor::new(bytes));
            let back = reader.next_frame().map_err(map_err)?;
            Ok(back.map(|f| f.payload().to_vec()).unwrap_or_default())
        })
    }
}

impl CoreHandle {
    fn with_runtime<T>(
        &self,
        op: impl FnOnce(&mut RuntimeState) -> Result<T, BindingError>,
    ) -> Result<T, BindingError> {
        with_active(self, || {
            let mut slot = self
                .runtime
                .lock()
                .map_err(|_| BindingError::InvalidHandle)?;
            let state = slot.as_mut().ok_or(BindingError::StorageUnavailable)?;
            op(state)
        })?
    }
}

/// Slot type for the handle field.
pub(crate) type RuntimeSlot = Mutex<Option<RuntimeState>>;

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_root(tag: &str) -> String {
        let dir =
            std::env::temp_dir().join(format!("wc-bindings-runtime-{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        dir.to_string_lossy().into_owned()
    }

    #[test]
    fn whole_runtime_roundtrip_and_restart_recovery() {
        let root = temp_root("roundtrip");
        let handle = CoreHandle::new().unwrap();
        let status = handle.runtime_open(root.clone(), 16, 2, 1_000).unwrap();
        assert_eq!(status.inbox_len, 0);
        // Host: submit, duplicate, run, cancel path.
        let r = handle
            .runtime_host_submit("k1".into(), b"ping".to_vec(), -1, 1_000)
            .unwrap();
        assert_eq!(r.state, "queued");
        assert!(
            handle
                .runtime_host_submit("k1".into(), b"ping".to_vec(), -1, 1_000)
                .unwrap()
                .duplicate
        );
        let done = handle.runtime_host_run_next(1_001).unwrap().unwrap();
        assert_eq!(done.outcome, "completed");
        let done_output = String::from_utf8(done.output).unwrap();
        assert!(
            done_output.starts_with("validated:len=4:fnv1a64="),
            "{done_output}"
        );
        // Async pool executes.
        handle
            .runtime_async_submit("a1".into(), b"pong".to_vec(), -1, 1_000)
            .unwrap();
        let mut got = None;
        for _ in 0..200 {
            got = handle.runtime_async_get("a1".into()).unwrap();
            if got.as_ref().map(|g| g.outcome.as_str()) == Some("completed") {
                break;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        let async_output = String::from_utf8(got.unwrap().output).unwrap();
        assert!(
            async_output.starts_with("validated:len=4:fnv1a64="),
            "{async_output}"
        );
        // Persistent blocks.
        assert_eq!(
            handle
                .runtime_audit_append(1_000, "muse2".into(), "open".into(), "x".into())
                .unwrap(),
            0
        );
        let task_id = handle
            .runtime_task_start("muse2".into(), "goal".into(), "proj".into(), 1_000_000)
            .unwrap();
        assert!(!task_id.is_empty());
        assert!(handle
            .runtime_inbox_offer("c".into(), "m".into(), "s".into())
            .unwrap());
        assert!(!handle
            .runtime_inbox_offer("c".into(), "m".into(), "s".into())
            .unwrap());
        let hand = handle
            .runtime_hand_submit(
                1_000,
                "cmd1".into(),
                "muse2".into(),
                "screen_click".into(),
                wc_hand::OWN_PACKAGE.into(),
                false,
                true,
            )
            .unwrap();
        assert!(hand.starts_with("executed"), "{hand}");
        handle
            .runtime_gateway_set_subscription("g".into(), vec!["n1".into(), "n2".into()])
            .unwrap();
        assert!(handle.runtime_gateway_select(false).unwrap() >= 0);
        assert_eq!(
            handle.runtime_frame_roundtrip(b"frame".to_vec()).unwrap(),
            b"frame"
        );
        // TCP loopback server + client.
        let addr = handle.runtime_tcp_bind("127.0.0.1:0".into(), 16).unwrap();
        handle.runtime_tcp_connect(addr).unwrap();
        handle.runtime_tcp_send(b"hello".to_vec()).unwrap();
        assert_eq!(handle.runtime_tcp_recv(2_000).unwrap().unwrap(), b"hello");
        handle.runtime_close().unwrap();
        // Restart: inbox duplicate + audit/task survive.
        let handle2 = CoreHandle::new().unwrap();
        let status2 = handle2.runtime_open(root.clone(), 16, 2, 2_000).unwrap();
        assert_eq!(status2.audit_entries, 1);
        assert_eq!(status2.task_count, 1);
        assert!(!handle2
            .runtime_inbox_offer("c".into(), "m".into(), "s".into())
            .unwrap());
        handle2.runtime_close().unwrap();
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn validating_executor_rejects_bad_payloads() {
        let root = temp_root("validating");
        let handle = CoreHandle::new().unwrap();
        handle.runtime_open(root.clone(), 16, 2, 1_000).unwrap();
        // Empty payload: job fails, never completed.
        handle
            .runtime_host_submit("empty".into(), Vec::new(), -1, 1_000)
            .unwrap();
        let empty = handle.runtime_host_run_next(1_001).unwrap().unwrap();
        assert_eq!(empty.outcome, "failed");
        assert_eq!(empty.error, "payload_empty");
        // Non-UTF8 payload: job fails.
        handle
            .runtime_host_submit("bin".into(), vec![0xff, 0xfe], -1, 1_000)
            .unwrap();
        let bin = handle.runtime_host_run_next(1_002).unwrap().unwrap();
        assert_eq!(bin.outcome, "failed");
        assert_eq!(bin.error, "payload_not_utf8");
        // Control bytes: job fails.
        handle
            .runtime_host_submit("ctl".into(), vec![b'a', 0x01], -1, 1_000)
            .unwrap();
        let ctl = handle.runtime_host_run_next(1_003).unwrap().unwrap();
        assert_eq!(ctl.outcome, "failed");
        assert_eq!(ctl.error, "payload_control_bytes");
        handle.runtime_close().unwrap();
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn gate_executor_denies_unknown_and_unconfirmed_dangerous() {
        let root = temp_root("gate");
        let handle = CoreHandle::new().unwrap();
        handle.runtime_open(root.clone(), 16, 2, 1_000).unwrap();
        // Unknown action label: denied, audited, id not consumed.
        let unknown = handle
            .runtime_hand_submit(
                1_000,
                "cmd-unknown".into(),
                "muse2".into(),
                "delete_everything".into(),
                wc_hand::OWN_PACKAGE.into(),
                false,
                true,
            )
            .unwrap();
        assert_eq!(unknown, "denied:UnknownAction");
        // Dangerous label without confirmation: needs_confirmation
        // even for the own-app target; confirmed retry executes.
        let dangerous = handle
            .runtime_hand_submit(
                1_001,
                "cmd-uninstall".into(),
                "muse2".into(),
                "screen_app_uninstall".into(),
                wc_hand::OWN_PACKAGE.into(),
                false,
                false,
            )
            .unwrap();
        assert_eq!(dangerous, "needs_confirmation");
        let confirmed = handle
            .runtime_hand_submit(
                1_002,
                "cmd-uninstall".into(),
                "muse2".into(),
                "screen_app_uninstall".into(),
                wc_hand::OWN_PACKAGE.into(),
                true,
                true,
            )
            .unwrap();
        assert!(confirmed.starts_with("executed:validated:"), "{confirmed}");
        // Emergency stop persists as a denied verdict.
        handle
            .runtime_hand_emergency_stop(1_003, "human".into())
            .unwrap();
        let stopped = handle
            .runtime_hand_submit(
                1_004,
                "cmd-after-stop".into(),
                "muse2".into(),
                "screen_click".into(),
                wc_hand::OWN_PACKAGE.into(),
                false,
                true,
            )
            .unwrap();
        assert!(stopped.starts_with("denied"), "{stopped}");
        handle
            .runtime_hand_reset_stop(1_005, "human".into())
            .unwrap();
        handle.runtime_close().unwrap();
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn runtime_rejects_invalid_and_unopened() {
        let handle = CoreHandle::new().unwrap();
        assert_eq!(
            handle.runtime_status(),
            Err(BindingError::StorageUnavailable)
        );
        assert_eq!(
            handle.runtime_open(String::new(), 16, 2, 0),
            Err(BindingError::InvalidArgument)
        );
        assert_eq!(
            handle.runtime_open(temp_root("badcap"), 0, 2, 0),
            Err(BindingError::InvalidArgument)
        );
    }
}
