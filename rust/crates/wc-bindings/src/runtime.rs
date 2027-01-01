//! `wc-runtime` whole-block FFI surface for the iOS/Android shells.
//!
//! One [`RuntimeHandle`] rooted at the shell sandbox directory owns
//! every runtime block: the synchronous [`ExecutorHost`] claim/complete
//! ledger, the [`AsyncExecutorHost`] worker pool (shell executor via
//! the [`RuntimeJobExecutor`] callback interface), TCP frame
//! client/server transport, frame stream encode/decode, and the
//! persistent blocks ([`PersistentAudit`], [`PersistentTaskService`],
//! [`PersistentHand`], [`PersistentGateway`], [`ChannelInbox`]).
//! All state serializes on one mutex; every failure maps to a fixed
//! [`BindingError`] category so shells fall back to their legacy path
//! instead of guessing. Bounds are fail-closed: capacity, workers,
//! payload and rule/node counts are capped before any work starts.
//!
//! SPDX-License-Identifier: Apache-2.0

use std::io::Cursor;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use wc_channel::{DedupKey, DedupVerdict, MentionSignal};
use wc_gateway::subscription::{SelectorStrategy, SubNode, SubscriptionGroup};
use wc_gateway::{GatewayConfig, Rule, RuleAction, RuleSource};
use wc_hand::{Action, Command, HandError, Outcome, Risk, Target};
use wc_protocol::{Frame, MessageType};
use wc_runtime::{
    AsyncExecutorHost, ChannelInbox, ExecutorHost, FrameReader, FrameWriter, HostExecutor, HostJob,
    HostOutcome, HostReceipt, HostState, PersistentAudit, PersistentGateway, PersistentHand,
    PersistentTaskService, RuntimeError, TcpFrameConnection, TcpFrameServer,
};
use wc_storage::FileStore;
use wc_task_server::StartTask;

use crate::error::BindingError;

/// Hard caps applied before any runtime work starts (fail-closed).
const MAX_CAPACITY: u32 = 10_000;
const MAX_WORKERS: u32 = 16;
const MAX_TCP_CAPACITY: u32 = 1_024;

/// Shell executor for async jobs. Implemented in Swift/Kotlin; called
/// on Rust worker threads, never on the shell UI thread.
#[uniffi::export(callback_interface)]
pub trait RuntimeJobExecutor: Send + Sync {
    fn execute(&self, key: String, payload: Vec<u8>, attempt: u32)
        -> Result<Vec<u8>, BindingError>;
}

/// Shell executor for hand commands. `action` is a fixed descriptor
/// (`tap:x:y`, `input_text:<text>`, `open_app:<package>`,
/// `screenshot`, `activate_control:<label>`).
#[uniffi::export(callback_interface)]
pub trait RuntimeHandExecutor: Send + Sync {
    fn execute(&self, action: String, target_package: String) -> Result<String, BindingError>;
}

/// One hosted-job receipt snapshot.
#[derive(Debug, Clone, uniffi::Record)]
pub struct RuntimeJobReceipt {
    pub key: String,
    pub duplicate: bool,
    /// `queued` / `running` / `finished`.
    pub state: String,
    /// `` / `completed` / `failed` / `timed_out` / `cancelled`.
    pub outcome_kind: String,
    pub output: Vec<u8>,
    pub error: String,
    pub attempts: u32,
}

/// One claimed job for shell-side execution (claim/complete pattern).
#[derive(Debug, Clone, uniffi::Record)]
pub struct RuntimeClaim {
    pub key: String,
    pub payload: Vec<u8>,
    pub attempt: u32,
    pub deadline_ms: Option<u64>,
}

/// One protocol frame crossing the boundary.
#[derive(Debug, Clone, uniffi::Record)]
pub struct RuntimeFrame {
    pub message_type: u8,
    pub payload: Vec<u8>,
    pub skipped_bytes: u64,
}

/// One user gateway rule.
#[derive(Debug, Clone, uniffi::Record)]
pub struct RuntimeGatewayRule {
    pub suffix: String,
    /// `direct` / `node` / `reject`.
    pub action: String,
}

/// Whole-runtime status snapshot for shell diagnostics.
#[derive(Debug, Clone, uniffi::Record)]
pub struct RuntimeStatus {
    pub host_pending: u64,
    pub async_running: bool,
    pub audit_len: u64,
    pub inbox_len: u64,
    pub task_count: u64,
    pub hand_stopped: bool,
    pub gateway_rules: u64,
    pub tcp_connected: bool,
    pub tcp_listening: bool,
}

struct Inner {
    root: String,
    capacity: usize,
    host: Option<ExecutorHost<FileStore>>,
    async_host: Option<AsyncExecutorHost>,
    audit: PersistentAudit<FileStore>,
    inbox: ChannelInbox<FileStore>,
    tasks: PersistentTaskService<FileStore>,
    hand: PersistentHand<FileStore>,
    gateway: PersistentGateway<FileStore>,
    tcp_conn: Option<TcpFrameConnection>,
    tcp_server: Option<TcpFrameServer>,
}

impl Inner {
    fn store(&self) -> Result<FileStore, BindingError> {
        FileStore::new(&self.root).map_err(|_| BindingError::RuntimeUnavailable)
    }
    fn host(&mut self) -> Result<&mut ExecutorHost<FileStore>, BindingError> {
        if self.async_host.is_some() {
            return Err(BindingError::InvalidArgument);
        }
        if self.host.is_none() {
            let store = self.store()?;
            self.host = Some(ExecutorHost::open(store, self.capacity).map_err(map_runtime_error)?);
        }
        Ok(self.host.as_mut().expect("host just opened"))
    }
}

/// Opaque whole-runtime handle exposed as a UniFFI object.
#[derive(uniffi::Object)]
pub struct RuntimeHandle {
    inner: Mutex<Inner>,
}

impl std::fmt::Debug for RuntimeHandle {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("RuntimeHandle").finish_non_exhaustive()
    }
}

fn map_runtime_error(_error: RuntimeError) -> BindingError {
    // Fixed category only: untrusted OS/IO detail never crosses.
    BindingError::RuntimeUnavailable
}

fn receipt_of(receipt: &HostReceipt, attempts: u32) -> RuntimeJobReceipt {
    let (kind, output, error) = match receipt.outcome() {
        None => ("", Vec::new(), String::new()),
        Some(HostOutcome::Completed { output }) => ("completed", output.clone(), String::new()),
        Some(HostOutcome::Failed { error }) => ("failed", Vec::new(), error.clone()),
        Some(HostOutcome::TimedOut) => ("timed_out", Vec::new(), String::new()),
        Some(HostOutcome::Cancelled) => ("cancelled", Vec::new(), String::new()),
    };
    RuntimeJobReceipt {
        key: receipt.key().to_string(),
        duplicate: receipt.duplicate(),
        state: match receipt.state() {
            HostState::Queued => "queued",
            HostState::Running => "running",
            HostState::Finished => "finished",
        }
        .to_string(),
        outcome_kind: kind.to_string(),
        output,
        error,
        attempts,
    }
}

struct CallbackExecutor {
    callback: Arc<dyn RuntimeJobExecutor>,
}
impl HostExecutor for CallbackExecutor {
    fn execute(
        &mut self,
        dispatch: &wc_runtime::HostDispatch,
        _cancel: &wc_runtime::HostCancelToken,
    ) -> Result<Vec<u8>, String> {
        self.callback
            .execute(
                dispatch.key().to_string(),
                dispatch.payload().to_vec(),
                dispatch.attempt(),
            )
            .map_err(|_| "shell executor failed".to_string())
    }
}

struct CallbackHandExecutor {
    callback: Arc<dyn RuntimeHandExecutor>,
}
impl wc_hand::Executor for CallbackHandExecutor {
    fn execute(&mut self, cmd: &Command) -> Result<String, HandError> {
        let action = match &cmd.action {
            Action::Tap { x, y } => format!("tap:{x}:{y}"),
            Action::InputText { text } => format!("input_text:{text}"),
            Action::OpenApp { package } => format!("open_app:{package}"),
            Action::Screenshot => "screenshot".to_string(),
            Action::ActivateControl { label } => format!("activate_control:{label}"),
        };
        self.callback
            .execute(action, cmd.target.package.clone())
            .map_err(|_| HandError::ExecutorFailed("shell executor failed".to_string()))
    }
}

impl RuntimeHandle {
    fn lock(&self) -> Result<std::sync::MutexGuard<'_, Inner>, BindingError> {
        self.inner.lock().map_err(|_| BindingError::InvalidHandle)
    }
}

#[uniffi::export]
impl RuntimeHandle {
    /// Open every persistent block under `root_path` (shell sandbox).
    /// Any block failing to open (corrupt/diverged slots) fails the
    /// whole open closed; the shell keeps its legacy path.
    #[uniffi::constructor]
    pub fn open(root_path: String, capacity: u32) -> Result<Self, BindingError> {
        if root_path.trim().is_empty() || capacity == 0 || capacity > MAX_CAPACITY {
            return Err(BindingError::InvalidArgument);
        }
        let store = |root: &str| FileStore::new(root).map_err(|_| BindingError::RuntimeUnavailable);
        let inner = Inner {
            root: root_path.clone(),
            capacity: capacity as usize,
            host: None,
            async_host: None,
            audit: PersistentAudit::open(store(&root_path)?).map_err(map_runtime_error)?,
            inbox: ChannelInbox::open(store(&root_path)?).map_err(map_runtime_error)?,
            tasks: PersistentTaskService::open(store(&root_path)?).map_err(map_runtime_error)?,
            hand: PersistentHand::open(store(&root_path)?).map_err(map_runtime_error)?,
            gateway: PersistentGateway::open(store(&root_path)?).map_err(map_runtime_error)?,
            tcp_conn: None,
            tcp_server: None,
        };
        Ok(Self {
            inner: Mutex::new(inner),
        })
    }

    // ---- ExecutorHost (sync claim/complete) ----

    pub fn host_submit(
        &self,
        key: String,
        payload: Vec<u8>,
        deadline_ms: Option<u64>,
        now_ms: u64,
    ) -> Result<RuntimeJobReceipt, BindingError> {
        let mut inner = self.lock()?;
        let mut job = HostJob::new(key, payload).map_err(map_runtime_error)?;
        if let Some(deadline) = deadline_ms {
            job = job.deadline_ms(deadline);
        }
        let host = inner.host()?;
        let receipt = host.submit(job, now_ms).map_err(map_runtime_error)?;
        let attempts = host.get(receipt.key()).map(|v| v.attempts()).unwrap_or(0);
        Ok(receipt_of(&receipt, attempts))
    }

    pub fn host_claim_next(&self, now_ms: u64) -> Result<Option<RuntimeClaim>, BindingError> {
        let mut inner = self.lock()?;
        let host = inner.host()?;
        let claim = host.claim_next(now_ms).map_err(map_runtime_error)?;
        Ok(claim.map(|claim| {
            let dispatch = claim.dispatch();
            RuntimeClaim {
                key: dispatch.key().to_string(),
                payload: dispatch.payload().to_vec(),
                attempt: dispatch.attempt(),
                deadline_ms: dispatch.deadline(),
            }
        }))
    }

    pub fn host_complete(
        &self,
        key: String,
        success: bool,
        output: Vec<u8>,
        error: String,
    ) -> Result<RuntimeJobReceipt, BindingError> {
        let mut inner = self.lock()?;
        let outcome = if success {
            HostOutcome::Completed { output }
        } else {
            HostOutcome::Failed { error }
        };
        let host = inner.host()?;
        let receipt = host
            .complete_claimed(&key, outcome)
            .map_err(map_runtime_error)?;
        let attempts = host.get(&key).map(|v| v.attempts()).unwrap_or(0);
        Ok(receipt_of(&receipt, attempts))
    }

    pub fn host_cancel(&self, key: String) -> Result<bool, BindingError> {
        let mut inner = self.lock()?;
        if let Some(async_host) = &inner.async_host {
            return async_host.cancel(&key).map_err(map_runtime_error);
        }
        inner.host()?.cancel(&key).map_err(map_runtime_error)
    }

    pub fn host_expire(&self, now_ms: u64) -> Result<u64, BindingError> {
        let mut inner = self.lock()?;
        let expired = inner.host()?.expire(now_ms).map_err(map_runtime_error)?;
        Ok(expired as u64)
    }

    pub fn host_get(&self, key: String) -> Result<Option<RuntimeJobReceipt>, BindingError> {
        let mut inner = self.lock()?;
        if let Some(async_host) = &inner.async_host {
            let view = async_host.get(&key).map_err(map_runtime_error)?;
            return Ok(view.map(|view| {
                let (kind, output, error) = match view.outcome() {
                    None => ("", Vec::new(), String::new()),
                    Some(HostOutcome::Completed { output }) => {
                        ("completed", output.clone(), String::new())
                    }
                    Some(HostOutcome::Failed { error }) => ("failed", Vec::new(), error.clone()),
                    Some(HostOutcome::TimedOut) => ("timed_out", Vec::new(), String::new()),
                    Some(HostOutcome::Cancelled) => ("cancelled", Vec::new(), String::new()),
                };
                RuntimeJobReceipt {
                    key: view.key().to_string(),
                    duplicate: false,
                    state: match view.state() {
                        HostState::Queued => "queued",
                        HostState::Running => "running",
                        HostState::Finished => "finished",
                    }
                    .to_string(),
                    outcome_kind: kind.to_string(),
                    output,
                    error,
                    attempts: view.attempts(),
                }
            }));
        }
        let host = inner.host()?;
        Ok(host.get(&key).map(|view| RuntimeJobReceipt {
            key: view.key().to_string(),
            duplicate: false,
            state: match view.state() {
                HostState::Queued => "queued",
                HostState::Running => "running",
                HostState::Finished => "finished",
            }
            .to_string(),
            outcome_kind: match view.outcome() {
                None => "",
                Some(HostOutcome::Completed { .. }) => "completed",
                Some(HostOutcome::Failed { .. }) => "failed",
                Some(HostOutcome::TimedOut) => "timed_out",
                Some(HostOutcome::Cancelled) => "cancelled",
            }
            .to_string(),
            output: match view.outcome() {
                Some(HostOutcome::Completed { output }) => output.clone(),
                _ => Vec::new(),
            },
            error: match view.outcome() {
                Some(HostOutcome::Failed { error }) => error.clone(),
                _ => String::new(),
            },
            attempts: view.attempts(),
        }))
    }

    pub fn host_pending_keys(&self) -> Result<Vec<String>, BindingError> {
        let mut inner = self.lock()?;
        Ok(inner.host()?.pending_keys())
    }

    // ---- AsyncExecutorHost ----

    /// Start the async worker pool. Mutually exclusive with the sync
    /// host (one ledger, one owner); starting twice or after sync use
    /// is `InvalidArgument`.
    pub fn async_start(
        &self,
        workers: u32,
        now_ms: u64,
        executor: Box<dyn RuntimeJobExecutor>,
    ) -> Result<u64, BindingError> {
        if workers == 0 || workers > MAX_WORKERS {
            return Err(BindingError::InvalidArgument);
        }
        let mut inner = self.lock()?;
        if inner.async_host.is_some() || inner.host.is_some() {
            return Err(BindingError::InvalidArgument);
        }
        let store = inner.store()?;
        let capacity = inner.capacity;
        let executor: Arc<dyn RuntimeJobExecutor> = Arc::from(executor);
        let async_host =
            AsyncExecutorHost::open(store, capacity, workers as usize, now_ms, move || {
                CallbackExecutor {
                    callback: Arc::clone(&executor),
                }
            })
            .map_err(map_runtime_error)?;
        let recovered = async_host.recovered_running() as u64;
        inner.async_host = Some(async_host);
        Ok(recovered)
    }

    pub fn async_submit(
        &self,
        key: String,
        payload: Vec<u8>,
        deadline_ms: Option<u64>,
        now_ms: u64,
    ) -> Result<RuntimeJobReceipt, BindingError> {
        let inner = self.lock()?;
        let async_host = inner
            .async_host
            .as_ref()
            .ok_or(BindingError::InvalidArgument)?;
        let mut job = HostJob::new(key, payload).map_err(map_runtime_error)?;
        if let Some(deadline) = deadline_ms {
            job = job.deadline_ms(deadline);
        }
        let receipt = async_host.submit(job, now_ms).map_err(map_runtime_error)?;
        Ok(receipt_of(&receipt, 0))
    }

    pub fn async_shutdown(&self) -> Result<u64, BindingError> {
        let mut inner = self.lock()?;
        match inner.async_host.take() {
            Some(async_host) => Ok(async_host.shutdown() as u64),
            None => Err(BindingError::InvalidArgument),
        }
    }

    // ---- TCP frame transport + frame stream ----

    pub fn tcp_connect(&self, addr: String) -> Result<String, BindingError> {
        let mut inner = self.lock()?;
        if inner.tcp_conn.is_some() {
            return Err(BindingError::InvalidArgument);
        }
        let conn = TcpFrameConnection::connect(addr.as_str()).map_err(map_runtime_error)?;
        let peer = conn.peer_addr().to_string();
        inner.tcp_conn = Some(conn);
        Ok(peer)
    }

    pub fn tcp_send_frame(&self, message_type: u8, payload: Vec<u8>) -> Result<(), BindingError> {
        let mut inner = self.lock()?;
        let frame = make_frame(message_type, payload)?;
        let conn = inner
            .tcp_conn
            .as_mut()
            .ok_or(BindingError::InvalidArgument)?;
        conn.send_frame(&frame).map_err(map_runtime_error)
    }

    /// Blocking receive; call off the UI thread. `None` on clean EOF.
    pub fn tcp_recv_frame(&self) -> Result<Option<RuntimeFrame>, BindingError> {
        let mut inner = self.lock()?;
        let conn = inner
            .tcp_conn
            .as_mut()
            .ok_or(BindingError::InvalidArgument)?;
        let frame = conn.recv_frame().map_err(map_runtime_error)?;
        let skipped = conn.skipped_bytes();
        Ok(frame.map(|frame| frame_of(&frame, skipped)))
    }

    pub fn tcp_disconnect(&self) -> Result<(), BindingError> {
        let mut inner = self.lock()?;
        match inner.tcp_conn.take() {
            Some(conn) => conn
                .shutdown()
                .map_err(|_| BindingError::RuntimeUnavailable),
            None => Err(BindingError::InvalidArgument),
        }
    }

    pub fn tcp_listen(&self, addr: String, capacity: u32) -> Result<String, BindingError> {
        if capacity == 0 || capacity > MAX_TCP_CAPACITY {
            return Err(BindingError::InvalidArgument);
        }
        let mut inner = self.lock()?;
        if inner.tcp_server.is_some() {
            return Err(BindingError::InvalidArgument);
        }
        let server =
            TcpFrameServer::bind(addr.as_str(), capacity as usize).map_err(map_runtime_error)?;
        let local = server.local_addr().to_string();
        inner.tcp_server = Some(server);
        Ok(local)
    }

    pub fn tcp_server_recv(&self, timeout_ms: u64) -> Result<Option<RuntimeFrame>, BindingError> {
        let inner = self.lock()?;
        let server = inner
            .tcp_server
            .as_ref()
            .ok_or(BindingError::InvalidArgument)?;
        let frame = server.recv_frame_timeout(Duration::from_millis(timeout_ms));
        let skipped = server.skipped_bytes();
        Ok(frame.map(|frame| frame_of(&frame, skipped)))
    }

    pub fn tcp_server_shutdown(&self) -> Result<u64, BindingError> {
        let mut inner = self.lock()?;
        match inner.tcp_server.take() {
            Some(server) => Ok(server.shutdown()),
            None => Err(BindingError::InvalidArgument),
        }
    }

    /// Encode one frame through `FrameWriter` (stream block).
    pub fn frame_encode(
        &self,
        message_type: u8,
        payload: Vec<u8>,
    ) -> Result<Vec<u8>, BindingError> {
        let frame = make_frame(message_type, payload)?;
        let mut writer = FrameWriter::new(Vec::new());
        writer.write_frame(&frame).map_err(map_runtime_error)?;
        Ok(writer.into_inner())
    }

    /// Decode the first frame in `bytes` through `FrameReader`
    /// (resync skips garbage, counted in `skipped_bytes`).
    pub fn frame_decode(&self, bytes: Vec<u8>) -> Result<Option<RuntimeFrame>, BindingError> {
        let mut reader = FrameReader::new(Cursor::new(bytes));
        let frame = reader.next_frame().map_err(map_runtime_error)?;
        let skipped = reader.skipped_bytes();
        Ok(frame.map(|frame| frame_of(&frame, skipped)))
    }

    // ---- PersistentAudit ----

    pub fn audit_append(
        &self,
        at_ms: u64,
        actor: String,
        action: String,
        detail: String,
    ) -> Result<u64, BindingError> {
        let mut inner = self.lock()?;
        inner
            .audit
            .append(at_ms, actor, action, detail)
            .map_err(map_runtime_error)
    }

    pub fn audit_len(&self) -> Result<u64, BindingError> {
        let inner = self.lock()?;
        Ok(inner.audit.log().len() as u64)
    }

    pub fn audit_verify(&self) -> Result<bool, BindingError> {
        let inner = self.lock()?;
        Ok(inner.audit.log().verify().is_ok())
    }

    // ---- ChannelInbox (persistent dedup) ----

    /// `fresh` the first time a key is offered, `duplicate` after,
    /// across process restarts.
    pub fn inbox_offer(
        &self,
        channel_id: String,
        message_id: String,
        seat_id: String,
    ) -> Result<String, BindingError> {
        let key = DedupKey::new(channel_id, message_id, seat_id)
            .map_err(|_| BindingError::InvalidArgument)?;
        let mut inner = self.lock()?;
        let verdict = inner.inbox.offer(key).map_err(map_runtime_error)?;
        Ok(verdict_name(verdict).to_string())
    }

    pub fn inbox_offer_mention(
        &self,
        channel_id: String,
        message_id: String,
        from_seat: String,
        targets: Vec<String>,
        sent_at_ms: u64,
        seat_id: String,
    ) -> Result<String, BindingError> {
        let mention = MentionSignal::new(channel_id, message_id, from_seat, targets, sent_at_ms)
            .map_err(|_| BindingError::InvalidArgument)?;
        let mut inner = self.lock()?;
        let verdict = inner
            .inbox
            .offer_mention(&mention, &seat_id)
            .map_err(map_runtime_error)?;
        Ok(verdict_name(verdict).to_string())
    }

    pub fn inbox_len(&self) -> Result<u64, BindingError> {
        let inner = self.lock()?;
        Ok(inner.inbox.len() as u64)
    }

    // ---- PersistentTaskService ----

    pub fn task_register_agent(&self, agent_id: String) -> Result<(), BindingError> {
        let mut inner = self.lock()?;
        inner
            .tasks
            .mutate(|service| service.register_agent(&agent_id))
            .map_err(map_runtime_error)?
            .map_err(|_| BindingError::InvalidArgument)
    }

    pub fn task_start(
        &self,
        agent_id: String,
        goal: String,
        project_id: String,
        now_s: u64,
    ) -> Result<String, BindingError> {
        let request = StartTask::new(agent_id, goal, project_id)
            .map_err(|_| BindingError::InvalidArgument)?;
        let mut inner = self.lock()?;
        inner
            .tasks
            .mutate(|service| service.start_task(request, now_s))
            .map_err(map_runtime_error)?
            .map_err(|_| BindingError::InvalidArgument)
    }

    pub fn task_withdraw(
        &self,
        task_id: String,
        reason: Option<String>,
        now_s: u64,
    ) -> Result<(), BindingError> {
        let mut inner = self.lock()?;
        inner
            .tasks
            .mutate(|service| service.withdraw_task(&task_id, reason.as_deref(), now_s))
            .map_err(map_runtime_error)?
            .map_err(|_| BindingError::InvalidArgument)
    }

    pub fn task_reopen(&self, task_id: String, now_s: u64) -> Result<(), BindingError> {
        let mut inner = self.lock()?;
        inner
            .tasks
            .mutate(|service| service.reopen_task(&task_id, now_s))
            .map_err(map_runtime_error)?
            .map_err(|_| BindingError::InvalidArgument)
    }

    pub fn task_ids(&self) -> Result<Vec<String>, BindingError> {
        let inner = self.lock()?;
        Ok(inner
            .tasks
            .service()
            .list_visible()
            .iter()
            .map(|record| record.task_id().to_string())
            .collect())
    }

    // ---- PersistentHand ----

    pub fn hand_is_stopped(&self) -> Result<bool, BindingError> {
        let inner = self.lock()?;
        Ok(inner.hand.is_stopped())
    }

    pub fn hand_emergency_stop(&self, at_ms: i64, actor: String) -> Result<(), BindingError> {
        let mut inner = self.lock()?;
        inner
            .hand
            .emergency_stop(at_ms, &actor)
            .map_err(map_runtime_error)
    }

    pub fn hand_reset_stop(&self, at_ms: i64, actor: String) -> Result<(), BindingError> {
        let mut inner = self.lock()?;
        inner
            .hand
            .reset_stop(at_ms, &actor)
            .map_err(map_runtime_error)
    }

    /// Submit one hand command through the persisted gate. Returns
    /// `executed:<detail>` / `needs_confirmation` / `denied:<reason>`.
    #[allow(clippy::too_many_arguments)]
    pub fn hand_submit(
        &self,
        at_ms: i64,
        command_id: String,
        actor: String,
        action_kind: String,
        x: u32,
        y: u32,
        text: String,
        target_package: String,
        password_field: bool,
        dangerous: bool,
        timeout_ms: u64,
        user_confirmed: bool,
        executor: Box<dyn RuntimeHandExecutor>,
    ) -> Result<String, BindingError> {
        let action = match action_kind.as_str() {
            "tap" => Action::Tap { x, y },
            "input_text" => Action::InputText { text },
            "open_app" => Action::OpenApp {
                package: target_package.clone(),
            },
            "screenshot" => Action::Screenshot,
            "activate_control" => Action::ActivateControl { label: text },
            _ => return Err(BindingError::InvalidArgument),
        };
        let command = Command {
            id: command_id,
            actor,
            action,
            target: Target {
                package: target_package,
                password_field,
            },
            risk: if dangerous {
                Risk::Dangerous
            } else {
                Risk::Normal
            },
            timeout_ms,
            user_confirmed,
        };
        let mut inner = self.lock()?;
        let mut executor = CallbackHandExecutor {
            callback: Arc::from(executor),
        };
        let outcome = inner
            .hand
            .submit(at_ms, &command, &mut executor)
            .map_err(map_runtime_error)?;
        Ok(match outcome {
            Outcome::Executed(detail) => format!("executed:{detail}"),
            Outcome::NeedsConfirmation => "needs_confirmation".to_string(),
            Outcome::Denied(reason) => format!("denied:{reason:?}"),
        })
    }

    // ---- PersistentGateway ----

    pub fn gateway_decide(&self, host: String) -> Result<String, BindingError> {
        let inner = self.lock()?;
        let decision = inner.gateway.decide(&host).map_err(map_runtime_error)?;
        Ok(match decision.action() {
            RuleAction::Direct => "direct",
            RuleAction::Node => "node",
            RuleAction::Reject => "reject",
        }
        .to_string())
    }

    pub fn gateway_set_config(
        &self,
        cn_direct: bool,
        foreign_node: bool,
        ad_block: bool,
    ) -> Result<(), BindingError> {
        let mut inner = self.lock()?;
        inner
            .gateway
            .set_config(GatewayConfig {
                cn_direct_enabled: cn_direct,
                foreign_node_enabled: foreign_node,
                ad_block_enabled: ad_block,
            })
            .map_err(map_runtime_error)
    }

    pub fn gateway_set_user_rules(
        &self,
        rules: Vec<RuntimeGatewayRule>,
    ) -> Result<(), BindingError> {
        let mut parsed = Vec::with_capacity(rules.len());
        for rule in &rules {
            let action = match rule.action.as_str() {
                "direct" => RuleAction::Direct,
                "node" => RuleAction::Node,
                "reject" => RuleAction::Reject,
                _ => return Err(BindingError::InvalidArgument),
            };
            parsed.push(Rule::new(&rule.suffix, action, RuleSource::User));
        }
        let mut inner = self.lock()?;
        inner
            .gateway
            .set_user_rules(parsed)
            .map_err(map_runtime_error)
    }

    /// Replace the subscription group. `latencies_ms` parallels
#[cfg(test)]
mod negative_tests {
    use super::*;

    fn root(tag: &str) -> String {
        let d = std::env::temp_dir().join(format!("wc-rt-neg-{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&d);
        d.to_string_lossy().into_owned()
    }

    #[test]
    fn capacity_caps_fail_closed() {
        assert!(RuntimeHandle::open(root("cap0"), 0).is_err());
        assert!(RuntimeHandle::open(root("capbig"), MAX_CAPACITY + 1).is_err());
        assert!(RuntimeHandle::open(String::new(), 16).is_err());
    }

    #[test]
    fn tcp_failures_are_errors_not_empty() {
        let h = RuntimeHandle::open(root("tcp"), 16).unwrap();
        assert!(h.tcp_send_frame(1, vec![1]).is_err());
        assert!(h.tcp_recv_frame().is_err());
        assert!(h.tcp_connect("127.0.0.1:1".into()).is_err());
        assert!(h.tcp_listen("127.0.0.1:0".into(), 0).is_err());
    }

    #[test]
    fn corrupt_persistence_fails_closed_on_reopen() {
        let r = root("corrupt");
        {
            let h = RuntimeHandle::open(r.clone(), 16).unwrap();
            h.audit_append(1, "t".into(), "a".into(), "d".into())
                .unwrap();
        }
        fn corrupt(dir: &std::path::Path) {
            for e in std::fs::read_dir(dir).unwrap().flatten() {
                let p = e.path();
                if p.is_dir() {
                    corrupt(&p);
                } else {
                    std::fs::write(&p, b"garbage-not-valid").unwrap();
                }
            }
        }
        corrupt(std::path::Path::new(&r));
        match RuntimeHandle::open(r, 16) {
            Err(_) => {}
            Ok(h) => assert_eq!(h.audit_verify().unwrap_or(false), false),
        }
    }

    #[test]
    fn concurrent_inbox_offer_single_fresh() {
        let h = Arc::new(RuntimeHandle::open(root("conc"), 1024).unwrap());
        let mut joins = Vec::new();
        for _ in 0..16 {
            let h = h.clone();
            joins.push(std::thread::spawn(move || {
                h.inbox_offer("c".into(), "m".into(), "s".into()).unwrap()
            }));
        }
        let fresh = joins
            .into_iter()
            .map(|j| j.join().unwrap())
            .filter(|v| v == "fresh")
            .count();
        assert_eq!(fresh, 1);
    }

    #[test]
    fn invalid_gateway_and_hand_inputs_rejected() {
        let h = RuntimeHandle::open(root("inv"), 16).unwrap();
        assert!(h
            .gateway_set_user_rules(vec![RuntimeGatewayRule {
                suffix: "x.example".into(),
                action: "bogus".into(),
            }])
            .is_err());
    }
}
