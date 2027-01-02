//! `wc-runtime` whole-block FFI surface for the iOS/Android shells.
//!
//! One [`RuntimeHandle`] rooted at the shell sandbox directory owns
//! every runtime block: the synchronous [`ExecutorHost`] claim/complete
//! ledger, the [`AsyncExecutorHost`] worker pool (shell executor via
//! the [`RuntimeJobExecutor`] callback interface), TCP frame
//! client/server transport, frame stream encode/decode, and the
//! persistent blocks ([`PersistentAudit`], [`PersistentTaskService`],
//! [`PersistentHand`], [`PersistentGateway`], [`ChannelInbox`]).
//! Persistent state serializes on one mutex, while TCP sockets sit
//! behind their own locks: blocking socket I/O (connect/recv) never
//! holds the persistent-state mutex, so audit, inbox, task
//! settlement and Hand emergency-stop stay responsive while a
//! receive is parked. Every failure maps to a fixed
//! [`BindingError`] category so shells fall back to their legacy path
//! instead of guessing. Bounds are fail-closed: capacity, workers,
//! payload and rule/node counts are capped before any work starts.
//!
//! SPDX-License-Identifier: Apache-2.0

use std::io::Cursor;
use std::sync::atomic::{AtomicBool, Ordering};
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
/// Gateway bounds, checked before any parsed allocation or
/// persistence write (fail-closed): user-rule count, rule suffix
/// length (DNS name maximum), subscription node count, and
/// subscription/node name length.
const MAX_GATEWAY_RULES: usize = 1_024;
const MAX_RULE_SUFFIX_BYTES: usize = 253;
const MAX_GATEWAY_NODES: usize = 512;
const MAX_GATEWAY_NAME_BYTES: usize = 128;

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
    /// TCP client socket behind its own lock: a blocking
    /// `tcp_recv_frame`/`tcp_connect` holds only this lock, never
    /// `inner`, so persistent operations and emergency-stop are
    /// not stalled by socket I/O.
    tcp_conn: Mutex<Option<TcpFrameConnection>>,
    /// TCP server behind its own lock for the same reason:
    /// `tcp_server_recv` parks only on this lock.
    tcp_server: Mutex<Option<TcpFrameServer>>,
    /// Lock-free status mirrors so `status()` never waits on a
    /// parked TCP receive to report connected/listening.
    tcp_connected: AtomicBool,
    tcp_listening: AtomicBool,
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
    fn tcp_conn_lock(
        &self,
    ) -> Result<std::sync::MutexGuard<'_, Option<TcpFrameConnection>>, BindingError> {
        self.tcp_conn
            .lock()
            .map_err(|_| BindingError::InvalidHandle)
    }
    fn tcp_server_lock(
        &self,
    ) -> Result<std::sync::MutexGuard<'_, Option<TcpFrameServer>>, BindingError> {
        self.tcp_server
            .lock()
            .map_err(|_| BindingError::InvalidHandle)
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
        };
        Ok(Self {
            inner: Mutex::new(inner),
            tcp_conn: Mutex::new(None),
            tcp_server: Mutex::new(None),
            tcp_connected: AtomicBool::new(false),
            tcp_listening: AtomicBool::new(false),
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
        // Blocking connect holds only the TCP-client lock.
        let mut slot = self.tcp_conn_lock()?;
        if slot.is_some() {
            return Err(BindingError::InvalidArgument);
        }
        let conn = TcpFrameConnection::connect(addr.as_str()).map_err(map_runtime_error)?;
        let peer = conn.peer_addr().to_string();
        *slot = Some(conn);
        self.tcp_connected.store(true, Ordering::SeqCst);
        Ok(peer)
    }

    pub fn tcp_send_frame(&self, message_type: u8, payload: Vec<u8>) -> Result<(), BindingError> {
        let frame = make_frame(message_type, payload)?;
        let mut slot = self.tcp_conn_lock()?;
        let conn = slot.as_mut().ok_or(BindingError::InvalidArgument)?;
        conn.send_frame(&frame).map_err(map_runtime_error)
    }

    /// Blocking receive; call off the UI thread. `None` on clean
    /// EOF. Parks only on the TCP-client lock: audit, inbox, task
    /// settlement and Hand emergency-stop on `inner` stay live
    /// while this waits, however long the peer stays silent.
    pub fn tcp_recv_frame(&self) -> Result<Option<RuntimeFrame>, BindingError> {
        let mut slot = self.tcp_conn_lock()?;
        let conn = slot.as_mut().ok_or(BindingError::InvalidArgument)?;
        let frame = conn.recv_frame().map_err(map_runtime_error)?;
        let skipped = conn.skipped_bytes();
        Ok(frame.map(|frame| frame_of(&frame, skipped)))
    }

    pub fn tcp_disconnect(&self) -> Result<(), BindingError> {
        // Serializes with an in-flight receive on the TCP lock
        // only; `inner` is never taken here.
        let conn = self.tcp_conn_lock()?.take();
        self.tcp_connected.store(false, Ordering::SeqCst);
        match conn {
            Some(conn) => {
                // The slot is already taken and the socket drops
                // here, so local teardown is guaranteed. A peer
                // that already closed (EOF) makes shutdown fail
                // with ENOTCONN on some platforms; that is the
                // desired end state, not a disconnect failure.
                let _ = conn.shutdown();
                Ok(())
            }
            None => Err(BindingError::InvalidArgument),
        }
    }

    pub fn tcp_listen(&self, addr: String, capacity: u32) -> Result<String, BindingError> {
        if capacity == 0 || capacity > MAX_TCP_CAPACITY {
            return Err(BindingError::InvalidArgument);
        }
        let mut slot = self.tcp_server_lock()?;
        if slot.is_some() {
            return Err(BindingError::InvalidArgument);
        }
        let server =
            TcpFrameServer::bind(addr.as_str(), capacity as usize).map_err(map_runtime_error)?;
        let local = server.local_addr().to_string();
        *slot = Some(server);
        self.tcp_listening.store(true, Ordering::SeqCst);
        Ok(local)
    }

    /// Blocking server receive (bounded by `timeout_ms`); parks
    /// only on the TCP-server lock, never on `inner`.
    pub fn tcp_server_recv(&self, timeout_ms: u64) -> Result<Option<RuntimeFrame>, BindingError> {
        let slot = self.tcp_server_lock()?;
        let server = slot.as_ref().ok_or(BindingError::InvalidArgument)?;
        let frame = server.recv_frame_timeout(Duration::from_millis(timeout_ms));
        let skipped = server.skipped_bytes();
        Ok(frame.map(|frame| frame_of(&frame, skipped)))
    }

    pub fn tcp_server_shutdown(&self) -> Result<u64, BindingError> {
        // Take the server out, then shut it down (joining its
        // threads) without holding any lock; this also wakes a
        // client receive parked on the peer socket with EOF.
        let server = self.tcp_server_lock()?.take();
        self.tcp_listening.store(false, Ordering::SeqCst);
        match server {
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

    /// Read-only task state for crash reconciliation: `None` when
    /// the id is unknown/deleted, otherwise the canonical wire
    /// name (queued/claimed/reviewing/approved/needs_decision/
    /// done/cancelled). Lets the shell distinguish "reopen already
    /// landed" from "reopen not yet run" after a crash.
    pub fn task_state(&self, task_id: String) -> Result<Option<String>, BindingError> {
        let inner = self.lock()?;
        Ok(inner
            .tasks
            .service()
            .get(&task_id)
            .filter(|record| !record.is_deleted())
            .map(|record| record.state().as_str().to_string()))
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
        // Bounds first, before allocating the parsed set or
        // touching persistence: rule count and every suffix
        // length are capped fail-closed.
        if rules.len() > MAX_GATEWAY_RULES
            || rules
                .iter()
                .any(|rule| rule.suffix.is_empty() || rule.suffix.len() > MAX_RULE_SUFFIX_BYTES)
        {
            return Err(BindingError::InvalidArgument);
        }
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
    /// `node_names`; negative means unprobed. `strategy`:
    /// 0 ordered, 1 lowest latency, 2 round robin.
    pub fn gateway_set_subscription(
        &self,
        name: String,
        node_names: Vec<String>,
        latencies_ms: Vec<i64>,
        strategy: u8,
        max_latency_ms: u32,
    ) -> Result<(), BindingError> {
        // Bounds first, before building nodes or writing: group
        // name, node count and every node name are capped, and a
        // latency above u32 range is rejected instead of wrapping.
        if node_names.len() != latencies_ms.len()
            || node_names.len() > MAX_GATEWAY_NODES
            || name.is_empty()
            || name.len() > MAX_GATEWAY_NAME_BYTES
            || node_names
                .iter()
                .any(|node| node.is_empty() || node.len() > MAX_GATEWAY_NAME_BYTES)
            || latencies_ms
                .iter()
                .any(|latency| *latency > i64::from(u32::MAX))
        {
            return Err(BindingError::InvalidArgument);
        }
        let strategy = match strategy {
            0 => SelectorStrategy::Ordered,
            1 => SelectorStrategy::LowestLatency,
            2 => SelectorStrategy::RoundRobin,
            _ => return Err(BindingError::InvalidArgument),
        };
        let nodes = node_names
            .iter()
            .zip(latencies_ms.iter())
            .map(|(name, latency)| {
                SubNode::new(
                    name,
                    if *latency < 0 {
                        None
                    } else {
                        Some(*latency as u32)
                    },
                )
            })
            .collect();
        let group = SubscriptionGroup::new(&name, nodes, strategy, max_latency_ms);
        let mut inner = self.lock()?;
        inner
            .gateway
            .set_subscription(Some(group))
            .map_err(map_runtime_error)
    }

    pub fn gateway_add_node(&self, name: String, latency_ms: i64) -> Result<(), BindingError> {
        if name.is_empty()
            || name.len() > MAX_GATEWAY_NAME_BYTES
            || latency_ms > i64::from(u32::MAX)
        {
            return Err(BindingError::InvalidArgument);
        }
        let node = SubNode::new(
            &name,
            if latency_ms < 0 {
                None
            } else {
                Some(latency_ms as u32)
            },
        );
        let mut inner = self.lock()?;
        inner.gateway.add_node(node).map_err(map_runtime_error)
    }

    pub fn gateway_select(&self) -> Result<Option<u64>, BindingError> {
        let mut inner = self.lock()?;
        Ok(inner
            .gateway
            .select()
            .map_err(map_runtime_error)?
            .map(|idx| idx as u64))
    }

    pub fn gateway_failover(&self) -> Result<Option<u64>, BindingError> {
        let mut inner = self.lock()?;
        Ok(inner
            .gateway
            .failover()
            .map_err(map_runtime_error)?
            .map(|idx| idx as u64))
    }

    pub fn gateway_mark(&self, index: u64, success: bool) -> Result<bool, BindingError> {
        let mut inner = self.lock()?;
        let idx = usize::try_from(index).map_err(|_| BindingError::InvalidArgument)?;
        if success {
            inner.gateway.mark_success(idx).map_err(map_runtime_error)
        } else {
            inner.gateway.mark_failure(idx).map_err(map_runtime_error)
        }
    }

    // ---- Status ----

    pub fn status(&self) -> Result<RuntimeStatus, BindingError> {
        let mut inner = self.lock()?;
        let host_pending = if let Some(async_host) = &inner.async_host {
            async_host.pending_len().map_err(map_runtime_error)? as u64
        } else if inner.host.is_some() {
            inner.host()?.pending_len() as u64
        } else {
            0
        };
        Ok(RuntimeStatus {
            host_pending,
            async_running: inner.async_host.is_some(),
            audit_len: inner.audit.log().len() as u64,
            inbox_len: inner.inbox.len() as u64,
            task_count: inner.tasks.service().list_visible().len() as u64,
            hand_stopped: inner.hand.is_stopped(),
            gateway_rules: inner.gateway.user_rules().len() as u64,
            tcp_connected: self.tcp_connected.load(Ordering::SeqCst),
            tcp_listening: self.tcp_listening.load(Ordering::SeqCst),
        })
    }
}

fn make_frame(message_type: u8, payload: Vec<u8>) -> Result<Frame, BindingError> {
    let kind = MessageType::from_byte(message_type).map_err(|_| BindingError::InvalidArgument)?;
    Frame::new(kind, payload).map_err(|_| BindingError::InvalidArgument)
}

fn frame_of(frame: &Frame, skipped_bytes: u64) -> RuntimeFrame {
    RuntimeFrame {
        message_type: frame.message_type().to_byte(),
        payload: frame.payload().to_vec(),
        skipped_bytes,
    }
}

fn verdict_name(verdict: DedupVerdict) -> &'static str {
    match verdict {
        DedupVerdict::Fresh => "fresh",
        DedupVerdict::Duplicate => "duplicate",
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_root(tag: &str) -> String {
        let dir = std::env::temp_dir().join(format!("wc-runtime-ffi-{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        dir.to_string_lossy().into_owned()
    }

    struct EchoExecutor;
    impl RuntimeJobExecutor for EchoExecutor {
        fn execute(
            &self,
            _key: String,
            payload: Vec<u8>,
            _attempt: u32,
        ) -> Result<Vec<u8>, BindingError> {
            Ok(payload)
        }
    }
    struct OkHandExecutor;
    impl RuntimeHandExecutor for OkHandExecutor {
        fn execute(
            &self,
            _action: String,
            _target_package: String,
        ) -> Result<String, BindingError> {
            Ok("done".to_string())
        }
    }

    #[test]
    fn whole_block_roundtrip_and_restart_recovery() {
        let root = temp_root("whole");
        {
            let runtime = RuntimeHandle::open(root.clone(), 16).expect("open");
            // Host claim/complete + duplicate submit.
            let receipt = runtime
                .host_submit("job-1".into(), b"ping".to_vec(), None, 1_000)
                .expect("submit");
            assert_eq!(receipt.state, "queued");
            let dup = runtime
                .host_submit("job-1".into(), b"ping".to_vec(), None, 1_001)
                .expect("dup submit");
            assert!(dup.duplicate);
            let claim = runtime.host_claim_next(1_002).expect("claim").expect("job");
            assert_eq!(claim.payload, b"ping");
            let done = runtime
                .host_complete("job-1".into(), true, b"pong".to_vec(), String::new())
                .expect("complete");
            assert_eq!(done.outcome_kind, "completed");
            assert_eq!(done.output, b"pong");
            // Audit + inbox + task + gateway + hand.
            runtime
                .audit_append(1_000, "muse4".into(), "boot".into(), "ok".into())
                .expect("audit");
            assert!(runtime.audit_verify().expect("verify"));
            assert_eq!(
                runtime
                    .inbox_offer("c".into(), "m".into(), "muse4".into())
                    .expect("inbox"),
                "fresh"
            );
            runtime.task_register_agent("muse4".into()).expect("agent");
            let task_id = runtime
                .task_start("muse4".into(), "goal".into(), "proj".into(), 1_000)
                .expect("task");
            assert_eq!(runtime.task_ids().expect("ids"), vec![task_id.clone()]);
            assert_eq!(
                runtime.task_state(task_id.clone()).expect("state"),
                Some("queued".to_string())
            );
            assert_eq!(runtime.task_state("missing".into()).expect("missing"), None);
            runtime
                .gateway_set_user_rules(vec![RuntimeGatewayRule {
                    suffix: "example.com".into(),
                    action: "reject".into(),
                }])
                .expect("rules");
            assert_eq!(
                runtime
                    .gateway_decide("a.example.com".into())
                    .expect("decide"),
                "reject"
            );
            runtime
                .gateway_set_subscription(
                    "sub".into(),
                    vec!["n1".into(), "n2".into()],
                    vec![10, 20],
                    1,
                    1_000,
                )
                .expect("subscription");
            assert_eq!(runtime.gateway_select().expect("select"), Some(0));
            let outcome = runtime
                .hand_submit(
                    1_000,
                    "cmd-1".into(),
                    "muse4".into(),
                    "screenshot".into(),
                    0,
                    0,
                    String::new(),
                    wc_hand::OWN_PACKAGE.to_string(),
                    false,
                    false,
                    5_000,
                    false,
                    Box::new(OkHandExecutor),
                )
                .expect("hand");
            assert_eq!(outcome, "executed:done");
            // Frame stream encode/decode with garbage resync.
            let encoded = runtime.frame_encode(2, b"hi".to_vec()).expect("encode");
            let mut noisy = vec![0u8, 1, 2];
            noisy.extend_from_slice(&encoded);
            let decoded = runtime.frame_decode(noisy).expect("decode").expect("frame");
            assert_eq!(decoded.payload, b"hi");
            assert_eq!(decoded.skipped_bytes, 3);
        }
        // Restart: persistent blocks recover, inbox stays duplicate.
        let runtime = RuntimeHandle::open(root.clone(), 16).expect("reopen");
        assert_eq!(
            runtime
                .inbox_offer("c".into(), "m".into(), "muse4".into())
                .expect("inbox after restart"),
            "duplicate"
        );
        let status = runtime.status().expect("status");
        assert_eq!(status.audit_len, 1);
        assert_eq!(status.task_count, 1);
        assert_eq!(status.gateway_rules, 1);
        let done = runtime.host_get("job-1".into()).expect("get").expect("job");
        assert_eq!(done.outcome_kind, "completed");
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn async_host_and_tcp_loopback() {
        let root = temp_root("async");
        let runtime = RuntimeHandle::open(root.clone(), 16).expect("open");
        runtime
            .async_start(2, 1_000, Box::new(EchoExecutor))
            .expect("async start");
        runtime
            .async_submit("job-a".into(), b"echo".to_vec(), None, 1_001)
            .expect("async submit");
        let mut finished = None;
        for _ in 0..100 {
            if let Some(view) = runtime.host_get("job-a".into()).expect("get") {
                if view.state == "finished" {
                    finished = Some(view);
                    break;
                }
            }
            std::thread::sleep(Duration::from_millis(20));
        }
        let finished = finished.expect("async job finished");
        assert_eq!(finished.output, b"echo");
        runtime.async_shutdown().expect("shutdown");
        // TCP server + client over loopback.
        let local = runtime.tcp_listen("127.0.0.1:0".into(), 8).expect("listen");
        runtime.tcp_connect(local).expect("connect");
        runtime.tcp_send_frame(5, b"hb".to_vec()).expect("send");
        let received = runtime
            .tcp_server_recv(2_000)
            .expect("recv")
            .expect("frame");
        assert_eq!(received.payload, b"hb");
        runtime.tcp_disconnect().expect("disconnect");
        runtime.tcp_server_shutdown().expect("server shutdown");
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn invalid_inputs_fail_closed() {
        assert!(RuntimeHandle::open(String::new(), 16).is_err());
        assert!(RuntimeHandle::open(temp_root("cap"), 0).is_err());
        let root = temp_root("invalid");
        let runtime = RuntimeHandle::open(root.clone(), 4).expect("open");
        assert!(runtime.frame_encode(99, Vec::new()).is_err());
        assert!(runtime.tcp_connect("256.256.256.256:1".into()).is_err());
        assert!(runtime
            .gateway_set_user_rules(vec![RuntimeGatewayRule {
                suffix: "x.com".into(),
                action: "bogus".into(),
            }])
            .is_err());
        let _ = std::fs::remove_dir_all(&root);
    }
}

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
            Ok(h) => assert!(!h.audit_verify().unwrap_or(false)),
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

    #[test]
    fn gateway_bounds_fail_closed_at_and_over_cap() {
        let h = RuntimeHandle::open(root("gwbounds"), 16).unwrap();
        let rule = |suffix: String| RuntimeGatewayRule {
            suffix,
            action: "direct".into(),
        };
        // Over cap rejected before write; state stays empty.
        let over: Vec<_> = (0..=MAX_GATEWAY_RULES)
            .map(|i| rule(format!("d{i}.example")))
            .collect();
        assert!(h.gateway_set_user_rules(over).is_err());
        assert_eq!(h.status().unwrap().gateway_rules, 0);
        assert!(h
            .gateway_set_user_rules(vec![rule("a".repeat(MAX_RULE_SUFFIX_BYTES + 1))])
            .is_err());
        assert!(h.gateway_set_user_rules(vec![rule(String::new())]).is_err());
        // At cap accepted.
        let at_cap: Vec<_> = (0..MAX_GATEWAY_RULES)
            .map(|i| rule(format!("d{i}.example")))
            .collect();
        h.gateway_set_user_rules(at_cap).unwrap();
        assert_eq!(h.status().unwrap().gateway_rules, MAX_GATEWAY_RULES as u64);
        h.gateway_set_user_rules(vec![rule("a".repeat(MAX_RULE_SUFFIX_BYTES))])
            .unwrap();
        // Subscription: node count, names, latency range.
        let nodes = |n: usize| (0..n).map(|i| format!("n{i}")).collect::<Vec<_>>();
        assert!(h
            .gateway_set_subscription(
                "sub".into(),
                nodes(MAX_GATEWAY_NODES + 1),
                vec![1; MAX_GATEWAY_NODES + 1],
                0,
                1_000,
            )
            .is_err());
        assert!(h
            .gateway_set_subscription(
                "s".repeat(MAX_GATEWAY_NAME_BYTES + 1),
                nodes(1),
                vec![1],
                0,
                1_000,
            )
            .is_err());
        assert!(h
            .gateway_set_subscription(
                "sub".into(),
                vec!["n".repeat(MAX_GATEWAY_NAME_BYTES + 1)],
                vec![1],
                0,
                1_000,
            )
            .is_err());
        assert!(h
            .gateway_set_subscription("sub".into(), vec![String::new()], vec![1], 0, 1_000,)
            .is_err());
        assert!(h
            .gateway_set_subscription(
                "sub".into(),
                nodes(1),
                vec![i64::from(u32::MAX) + 1],
                0,
                1_000,
            )
            .is_err());
        h.gateway_set_subscription(
            "sub".into(),
            nodes(MAX_GATEWAY_NODES),
            vec![1; MAX_GATEWAY_NODES],
            0,
            1_000,
        )
        .unwrap();
        assert!(h
            .gateway_add_node("n".repeat(MAX_GATEWAY_NAME_BYTES + 1), 1)
            .is_err());
        assert!(h
            .gateway_add_node("ok".into(), i64::from(u32::MAX) + 1)
            .is_err());
    }

    #[test]
    fn blocking_tcp_recv_does_not_block_persistent_ops_or_emergency_stop() {
        let h = Arc::new(RuntimeHandle::open(root("tcpconc"), 16).unwrap());
        let local = h.tcp_listen("127.0.0.1:0".into(), 8).unwrap();
        // Phase 1: server receive parked (10s timeout) must not
        // stall audit append or Hand emergency-stop/reset.
        let server_h = Arc::clone(&h);
        let server_recv = std::thread::spawn(move || server_h.tcp_server_recv(10_000));
        std::thread::sleep(Duration::from_millis(200));
        let started = std::time::Instant::now();
        h.audit_append(1, "t".into(), "a".into(), "during-server-recv".into())
            .unwrap();
        h.hand_emergency_stop(2, "test".into()).unwrap();
        assert!(h.hand_is_stopped().unwrap());
        h.hand_reset_stop(3, "test".into()).unwrap();
        assert!(
            started.elapsed() < Duration::from_secs(2),
            "persistent ops stalled behind server recv: {:?}",
            started.elapsed()
        );
        h.tcp_connect(local).unwrap();
        h.tcp_send_frame(5, b"hb".to_vec()).unwrap();
        let received = server_recv.join().unwrap().unwrap().expect("frame");
        assert_eq!(received.payload, b"hb");
        // Phase 2: client receive parked with no peer frame must
        // not stall audit, emergency-stop, or status.
        let client_h = Arc::clone(&h);
        let client_recv = std::thread::spawn(move || client_h.tcp_recv_frame());
        std::thread::sleep(Duration::from_millis(200));
        let started = std::time::Instant::now();
        h.audit_append(4, "t".into(), "a".into(), "during-client-recv".into())
            .unwrap();
        h.hand_emergency_stop(5, "test".into()).unwrap();
        assert!(h.hand_is_stopped().unwrap());
        let status = h.status().unwrap();
        assert!(status.tcp_connected && status.tcp_listening);
        assert!(
            started.elapsed() < Duration::from_secs(2),
            "persistent ops stalled behind client recv: {:?}",
            started.elapsed()
        );
        // Server shutdown closes the accepted socket: the parked
        // client receive wakes with clean EOF instead of hanging.
        h.tcp_server_shutdown().unwrap();
        let eof = client_recv.join().unwrap().unwrap();
        assert!(eof.is_none());
        h.tcp_disconnect().unwrap();
        let status = h.status().unwrap();
        assert!(!status.tcp_connected && !status.tcp_listening);
    }
}
