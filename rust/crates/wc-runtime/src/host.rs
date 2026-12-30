use std::collections::{BTreeSet, HashMap};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

use wc_storage::Store;

use crate::RuntimeError;

const NAMESPACE: &str = "runtime-executor-host";
const PRIMARY_KEY: &str = "primary";
const BACKUP_KEY: &str = "backup";
const MAGIC: &[u8; 4] = b"WCE1";
/// Refuse absurd stored ledgers before allocating: every record
/// needs at least 24 bytes in the stored form.
const MAX_RECORDS: usize = 1_000_000;

/// Maximum idempotency-key length, in bytes.
pub const MAX_HOST_KEY_LEN: usize = 256;
/// Maximum job payload length, in bytes.
pub const MAX_HOST_PAYLOAD_LEN: usize = 65_536;
/// Maximum executor output length, in bytes. A larger output is
/// recorded as a failed outcome, never stored.
pub const MAX_HOST_OUTPUT_LEN: usize = 65_536;
const MAX_ERROR_LEN: usize = 4_096;

/// Lifecycle state of one hosted job.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum HostState {
    /// Persisted and waiting for [`ExecutorHost::run_next`].
    Queued,
    /// Persisted as running; the executor callback is in flight
    /// (or the process crashed during it — see recovery).
    Running,
    /// Terminal; [`HostJobView::outcome`] holds the result.
    Finished,
}

/// Terminal result of one hosted job. Executor failures are
/// outcomes, not host errors: the host itself only returns
/// [`RuntimeError`] for validation, backpressure, conflicts and
/// durability failures, so callers have one error type to handle.
#[derive(Clone, Debug, Eq, PartialEq)]
pub enum HostOutcome {
    /// The executor returned output within the size cap.
    Completed {
        /// Executor output bytes.
        output: Vec<u8>,
    },
    /// The executor returned an error, or its output exceeded
    /// [`MAX_HOST_OUTPUT_LEN`].
    Failed {
        /// Executor error text (truncated to a bounded length).
        error: String,
    },
    /// The job deadline passed before (or at) dispatch; the
    /// executor never ran for this attempt.
    TimedOut,
    /// The job was cancelled while queued, or its cancel token
    /// was set before/during execution.
    Cancelled,
}

/// One unit of work for [`ExecutorHost`]. The idempotency key is
/// the job identity: re-delivering the same key with the same
/// payload is a duplicate, never a second execution; the same
/// key with a different payload is a conflict.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct HostJob {
    key: String,
    payload: Vec<u8>,
    deadline_ms: Option<u64>,
}

impl HostJob {
    /// Build a job, validating key and payload bounds up front so
    /// a stored record can never exceed what reopen accepts.
    pub fn new(key: impl Into<String>, payload: Vec<u8>) -> Result<Self, RuntimeError> {
        let key = key.into();
        if key.is_empty() || key.len() > MAX_HOST_KEY_LEN {
            return Err(RuntimeError::HostInvalid("idempotency key length"));
        }
        if payload.len() > MAX_HOST_PAYLOAD_LEN {
            return Err(RuntimeError::HostInvalid("payload too large"));
        }
        Ok(Self {
            key,
            payload,
            deadline_ms: None,
        })
    }

    /// Set an absolute deadline in the caller's millisecond
    /// clock. No clock is read by the host: submit/run/expire
    /// receive `now_ms` from the caller, like the rest of this
    /// crate. A queued job at or past its deadline finishes as
    /// [`HostOutcome::TimedOut`] without executing.
    #[must_use]
    pub fn deadline_ms(mut self, deadline_ms: u64) -> Self {
        self.deadline_ms = Some(deadline_ms);
        self
    }

    /// The idempotency key.
    #[must_use]
    pub fn key(&self) -> &str {
        &self.key
    }

    /// The job payload handed to the executor.
    #[must_use]
    pub fn payload(&self) -> &[u8] {
        &self.payload
    }

    /// The absolute deadline, if any.
    #[must_use]
    pub fn deadline(&self) -> Option<u64> {
        self.deadline_ms
    }
}

/// What the executor receives for one attempt. The idempotency
/// key and attempt number let a downstream executor dedupe the
/// at-least-once replay after a crash during execution.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct HostDispatch {
    key: String,
    payload: Vec<u8>,
    attempt: u32,
    deadline_ms: Option<u64>,
}

impl HostDispatch {
    /// The job idempotency key.
    #[must_use]
    pub fn key(&self) -> &str {
        &self.key
    }

    /// The job payload.
    #[must_use]
    pub fn payload(&self) -> &[u8] {
        &self.payload
    }

    /// 1-based attempt number (replays after recovery increment).
    #[must_use]
    pub fn attempt(&self) -> u32 {
        self.attempt
    }

    /// The absolute deadline, if any, for cooperative timeout.
    #[must_use]
    pub fn deadline(&self) -> Option<u64> {
        self.deadline_ms
    }
}

/// Cooperative cancellation handle for one pending job. Clone it
/// via [`ExecutorHost::cancel_handle`] before dispatch and set
/// it from any thread; the host checks it before and after the
/// executor callback, and a long-running executor should poll
/// [`Self::is_cancelled`] (and its deadline) itself — the host
/// cannot preempt a callback that never returns.
#[derive(Clone, Debug, Default)]
pub struct HostCancelToken {
    cancelled: Arc<AtomicBool>,
}

impl HostCancelToken {
    /// Request cancellation.
    pub fn cancel(&self) {
        self.cancelled.store(true, Ordering::SeqCst);
    }

    /// Whether cancellation was requested.
    #[must_use]
    pub fn is_cancelled(&self) -> bool {
        self.cancelled.load(Ordering::SeqCst)
    }
}

/// The executor callback the host dispatches to. Returning
/// `Err(text)` records a [`HostOutcome::Failed`]; panicking is
/// treated as a crash — the job stays `Running` in the ledger
/// and replays on the next [`ExecutorHost::open`].
pub trait HostExecutor {
    /// Execute one dispatched job.
    fn execute(
        &mut self,
        dispatch: &HostDispatch,
        cancel: &HostCancelToken,
    ) -> Result<Vec<u8>, String>;
}

/// Read-only snapshot of one hosted job.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct HostJobView {
    key: String,
    state: HostState,
    attempts: u32,
    deadline_ms: Option<u64>,
    outcome: Option<HostOutcome>,
}

impl HostJobView {
    /// The idempotency key.
    #[must_use]
    pub fn key(&self) -> &str {
        &self.key
    }

    /// Current lifecycle state.
    #[must_use]
    pub fn state(&self) -> HostState {
        self.state
    }

    /// How many times the job was dispatched to the executor.
    #[must_use]
    pub fn attempts(&self) -> u32 {
        self.attempts
    }

    /// The absolute deadline, if any.
    #[must_use]
    pub fn deadline(&self) -> Option<u64> {
        self.deadline_ms
    }

    /// Terminal outcome; `Some` exactly when finished.
    #[must_use]
    pub fn outcome(&self) -> Option<&HostOutcome> {
        self.outcome.as_ref()
    }
}

/// Acknowledgement of a submit or a dispatch: the job state
/// after the operation, whether a submit was an idempotent
/// duplicate, and the outcome when finished.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct HostReceipt {
    key: String,
    duplicate: bool,
    state: HostState,
    outcome: Option<HostOutcome>,
}

impl HostReceipt {
    /// The idempotency key.
    #[must_use]
    pub fn key(&self) -> &str {
        &self.key
    }

    /// Whether this submit re-delivered an existing job instead
    /// of queueing a new one. Always `false` from dispatch.
    #[must_use]
    pub fn duplicate(&self) -> bool {
        self.duplicate
    }

    /// Job state after the operation.
    #[must_use]
    pub fn state(&self) -> HostState {
        self.state
    }

    /// Terminal outcome when finished.
    #[must_use]
    pub fn outcome(&self) -> Option<&HostOutcome> {
        self.outcome.as_ref()
    }
}

/// One claimed (`Running`, durable) job handed to an executor
/// outside the host lock, for thread-pool dispatch. The claim
/// must be settled with [`ExecutorHost::complete_claimed`]; if
/// the process crashes first, the job stays `Running` in the
/// ledger and replays on the next [`ExecutorHost::open`]
/// (at-least-once, deduped by idempotency key).
#[derive(Clone, Debug)]
pub struct HostClaim {
    dispatch: HostDispatch,
    token: HostCancelToken,
}

impl HostClaim {
    /// What the executor receives for this attempt.
    #[must_use]
    pub fn dispatch(&self) -> &HostDispatch {
        &self.dispatch
    }

    /// Cooperative cancellation token for this attempt.
    #[must_use]
    pub fn cancel_token(&self) -> &HostCancelToken {
        &self.token
    }

    /// Split into the dispatch and its cancel token.
    #[must_use]
    pub fn into_parts(self) -> (HostDispatch, HostCancelToken) {
        (self.dispatch, self.token)
    }
}

#[derive(Clone)]
struct Record {
    seq: u64,
    key: String,
    payload: Vec<u8>,
    deadline_ms: Option<u64>,
    state: HostState,
    attempts: u32,
    outcome: Option<HostOutcome>,
}

impl Record {
    fn view(&self) -> HostJobView {
        HostJobView {
            key: self.key.clone(),
            state: self.state,
            attempts: self.attempts,
            deadline_ms: self.deadline_ms,
            outcome: self.outcome.clone(),
        }
    }

    fn receipt(&self, duplicate: bool) -> HostReceipt {
        HostReceipt {
            key: self.key.clone(),
            duplicate,
            state: self.state,
            outcome: self.outcome.clone(),
        }
    }

    fn expired(&self, now_ms: u64) -> bool {
        self.deadline_ms.is_some_and(|deadline| now_ms >= deadline)
    }
}

fn fnv1a(bytes: &[u8]) -> u64 {
    let mut hash = 0xcbf2_9ce4_8422_2325u64;
    for byte in bytes {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

fn put_bytes(out: &mut Vec<u8>, bytes: &[u8]) {
    out.extend_from_slice(&(bytes.len() as u32).to_le_bytes());
    out.extend_from_slice(bytes);
}

fn encode(records: &[Record], next_seq: u64, generation: u64) -> Vec<u8> {
    let mut out = Vec::new();
    out.extend_from_slice(MAGIC);
    out.extend_from_slice(&generation.to_le_bytes());
    out.extend_from_slice(&next_seq.to_le_bytes());
    out.extend_from_slice(&(records.len() as u32).to_le_bytes());
    for record in records {
        out.extend_from_slice(&record.seq.to_le_bytes());
        out.extend_from_slice(&record.attempts.to_le_bytes());
        out.push(match record.state {
            HostState::Queued => 0,
            HostState::Running => 1,
            HostState::Finished => 2,
        });
        match record.deadline_ms {
            Some(deadline) => {
                out.push(1);
                out.extend_from_slice(&deadline.to_le_bytes());
            }
            None => out.push(0),
        }
        put_bytes(&mut out, record.key.as_bytes());
        put_bytes(&mut out, &record.payload);
        match &record.outcome {
            None => out.push(0),
            Some(HostOutcome::Completed { output }) => {
                out.push(1);
                put_bytes(&mut out, output);
            }
            Some(HostOutcome::Failed { error }) => {
                out.push(2);
                put_bytes(&mut out, error.as_bytes());
            }
            Some(HostOutcome::TimedOut) => out.push(3),
            Some(HostOutcome::Cancelled) => out.push(4),
        }
    }
    let checksum = fnv1a(&out);
    out.extend_from_slice(&checksum.to_le_bytes());
    out
}

struct Reader<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl<'a> Reader<'a> {
    fn take(&mut self, len: usize) -> Result<&'a [u8], RuntimeError> {
        let end = self
            .pos
            .checked_add(len)
            .filter(|end| *end <= self.bytes.len())
            .ok_or(RuntimeError::CorruptHost("host ledger truncated"))?;
        let slice = &self.bytes[self.pos..end];
        self.pos = end;
        Ok(slice)
    }

    fn u8(&mut self) -> Result<u8, RuntimeError> {
        Ok(self.take(1)?[0])
    }

    fn u32(&mut self) -> Result<u32, RuntimeError> {
        let bytes = self.take(4)?;
        Ok(u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]))
    }

    fn u64(&mut self) -> Result<u64, RuntimeError> {
        let bytes = self.take(8)?;
        let mut buf = [0u8; 8];
        buf.copy_from_slice(bytes);
        Ok(u64::from_le_bytes(buf))
    }

    fn bytes(&mut self, cap: usize) -> Result<Vec<u8>, RuntimeError> {
        let len = self.u32()? as usize;
        if len > cap {
            return Err(RuntimeError::CorruptHost("host field over cap"));
        }
        Ok(self.take(len)?.to_vec())
    }

    fn string(&mut self, cap: usize) -> Result<String, RuntimeError> {
        String::from_utf8(self.bytes(cap)?)
            .map_err(|_| RuntimeError::CorruptHost("host field not utf-8"))
    }
}

/// Decode one `WCE1` slot strictly: bad magic, checksum,
/// truncation, trailing bytes, out-of-cap fields, duplicate
/// keys, non-increasing sequence, or state/outcome mismatch are
/// all errors, never a partial ledger.
fn decode(bytes: &[u8]) -> Result<(Vec<Record>, u64, u64), RuntimeError> {
    if bytes.len() < 4 + 8 + 8 + 4 + 8 {
        return Err(RuntimeError::CorruptHost("host ledger too short"));
    }
    let (body, checksum) = bytes.split_at(bytes.len() - 8);
    let mut buf = [0u8; 8];
    buf.copy_from_slice(checksum);
    if fnv1a(body) != u64::from_le_bytes(buf) {
        return Err(RuntimeError::CorruptHost("host ledger checksum"));
    }
    let mut reader = Reader {
        bytes: body,
        pos: 0,
    };
    if reader.take(4)? != MAGIC {
        return Err(RuntimeError::CorruptHost("host ledger magic"));
    }
    let generation = reader.u64()?;
    let next_seq = reader.u64()?;
    let count = reader.u32()? as usize;
    if count > MAX_RECORDS || count > body.len() / 24 + 1 {
        return Err(RuntimeError::CorruptHost("host record count"));
    }
    let mut records = Vec::with_capacity(count);
    let mut keys = BTreeSet::new();
    let mut last_seq: Option<u64> = None;
    for _ in 0..count {
        let seq = reader.u64()?;
        let attempts = reader.u32()?;
        let state = match reader.u8()? {
            0 => HostState::Queued,
            1 => HostState::Running,
            2 => HostState::Finished,
            _ => return Err(RuntimeError::CorruptHost("host state tag")),
        };
        let deadline_ms = match reader.u8()? {
            0 => None,
            1 => Some(reader.u64()?),
            _ => return Err(RuntimeError::CorruptHost("host deadline tag")),
        };
        let key = reader.string(MAX_HOST_KEY_LEN)?;
        if key.is_empty() || !keys.insert(key.clone()) {
            return Err(RuntimeError::CorruptHost("host duplicate key"));
        }
        let payload = reader.bytes(MAX_HOST_PAYLOAD_LEN)?;
        let outcome = match reader.u8()? {
            0 => None,
            1 => Some(HostOutcome::Completed {
                output: reader.bytes(MAX_HOST_OUTPUT_LEN)?,
            }),
            2 => Some(HostOutcome::Failed {
                error: reader.string(MAX_ERROR_LEN)?,
            }),
            3 => Some(HostOutcome::TimedOut),
            4 => Some(HostOutcome::Cancelled),
            _ => return Err(RuntimeError::CorruptHost("host outcome tag")),
        };
        if (state == HostState::Finished) != outcome.is_some() {
            return Err(RuntimeError::CorruptHost("host state/outcome mismatch"));
        }
        if state == HostState::Running && attempts == 0 {
            return Err(RuntimeError::CorruptHost("host running without attempt"));
        }
        if last_seq.is_some_and(|last| seq <= last) || seq >= next_seq {
            return Err(RuntimeError::CorruptHost("host sequence order"));
        }
        last_seq = Some(seq);
        records.push(Record {
            seq,
            key,
            payload,
            deadline_ms,
            state,
            attempts,
            outcome,
        });
    }
    if reader.pos != body.len() {
        return Err(RuntimeError::CorruptHost("host ledger trailing bytes"));
    }
    Ok((records, next_seq, generation))
}

fn truncate_error(mut error: String) -> String {
    if error.is_empty() {
        return "executor failed".to_string();
    }
    if error.len() > MAX_ERROR_LEN {
        let mut cut = MAX_ERROR_LEN;
        while !error.is_char_boundary(cut) {
            cut -= 1;
        }
        error.truncate(cut);
    }
    error
}

/// A real executor host over a durable two-slot job ledger
/// (`WCE1`, namespace `runtime-executor-host`), closing the
/// dispatch loop the pure crates leave open:
///
/// - **Dispatch**: [`Self::submit`] persists the job intent
///   (backup-then-primary, generation-stamped, checksummed)
///   before acknowledging, so an acknowledged job is never lost.
/// - **Executor callback**: [`Self::run_next`] persists
///   `Running` with the incremented attempt *before* invoking
///   the [`HostExecutor`], then persists the outcome before
///   returning the receipt.
/// - **Crash recovery / replay**: on [`Self::open`], jobs left
///   `Running` by a crash (or a failed outcome write) are
///   re-queued and that recovery is itself persisted; the next
///   dispatch replays them with `attempt + 1` and the same
///   idempotency key. Execution is therefore at-least-once —
///   executors must dedupe on the key for exactly-once effects.
/// - **Duplicate delivery**: re-submitting a known key with the
///   same payload returns the existing state/outcome and never
///   re-executes, across restarts; the same key with a
///   different payload fails with
///   [`RuntimeError::HostConflict`].
/// - **Timeout / cancel**: caller-supplied `now_ms` against the
///   job deadline (queued jobs finish `TimedOut` unexecuted),
///   plus cooperative [`HostCancelToken`]s. The host reads no
///   clock and cannot preempt a callback that never returns.
/// - **Backpressure**: at most `capacity` queued+running jobs;
///   beyond that submit fails with
///   [`RuntimeError::HostQueueFull`] and persists nothing.
///   Finished records are retained for idempotency.
/// - **Unified errors**: every host failure is a
///   [`RuntimeError`]; executor errors are recorded outcomes.
///
/// Slot arbitration mirrors [`crate::PersistentTaskService`]:
/// the higher generation wins and repairs the other slot,
/// equal-generation divergence and both-slots-corrupt fail
/// closed overwriting nothing, and an ambiguous slot write
/// poisons the instance until reopen. Single writer still
/// required (share as `Arc<Mutex<ExecutorHost<_>>>` in-process).
pub struct ExecutorHost<S: Store> {
    store: S,
    records: Vec<Record>,
    next_seq: u64,
    generation: u64,
    capacity: usize,
    recovered_from_backup: bool,
    recovered_running: usize,
    poisoned: bool,
    tokens: HashMap<String, HostCancelToken>,
}

impl<S: Store> ExecutorHost<S> {
    /// Open (or start) the host ledger with a pending-job
    /// capacity, arbitrating slots and re-queueing any job a
    /// crash left `Running` (see the type docs).
    pub fn open(store: S, capacity: usize) -> Result<Self, RuntimeError> {
        if capacity == 0 {
            return Err(RuntimeError::HostInvalid("capacity must be positive"));
        }
        let primary = store.get(NAMESPACE, PRIMARY_KEY)?;
        let backup = store.get(NAMESPACE, BACKUP_KEY)?;
        let primary_parsed = primary.as_deref().map(decode);
        let backup_parsed = backup.as_deref().map(decode);
        let (records, next_seq, generation, recovered_from_backup) =
            match (primary_parsed, backup_parsed) {
                (None, None) => (Vec::new(), 0, 0, false),
                (Some(Ok(parsed)), None) => {
                    store.put(NAMESPACE, BACKUP_KEY, encode(&parsed.0, parsed.1, parsed.2))?;
                    (parsed.0, parsed.1, parsed.2, false)
                }
                (None, Some(Ok(parsed))) => {
                    store.put(
                        NAMESPACE,
                        PRIMARY_KEY,
                        encode(&parsed.0, parsed.1, parsed.2),
                    )?;
                    (parsed.0, parsed.1, parsed.2, true)
                }
                (Some(Ok(primary_parsed)), Some(Ok(backup_parsed))) => {
                    if primary_parsed.2 == backup_parsed.2 {
                        if primary.as_deref() == backup.as_deref() {
                            (primary_parsed.0, primary_parsed.1, primary_parsed.2, false)
                        } else {
                            return Err(RuntimeError::CorruptHostSlots {
                                primary: format!(
                                    "diverged host ledger at generation {}",
                                    primary_parsed.2
                                ),
                                backup: format!(
                                    "diverged host ledger at generation {}",
                                    backup_parsed.2
                                ),
                            });
                        }
                    } else if backup_parsed.2 > primary_parsed.2 {
                        store.put(
                            NAMESPACE,
                            PRIMARY_KEY,
                            encode(&backup_parsed.0, backup_parsed.1, backup_parsed.2),
                        )?;
                        (backup_parsed.0, backup_parsed.1, backup_parsed.2, true)
                    } else {
                        store.put(
                            NAMESPACE,
                            BACKUP_KEY,
                            encode(&primary_parsed.0, primary_parsed.1, primary_parsed.2),
                        )?;
                        (primary_parsed.0, primary_parsed.1, primary_parsed.2, false)
                    }
                }
                (Some(Ok(parsed)), Some(Err(_))) => {
                    store.put(NAMESPACE, BACKUP_KEY, encode(&parsed.0, parsed.1, parsed.2))?;
                    (parsed.0, parsed.1, parsed.2, false)
                }
                (Some(Err(_)), Some(Ok(parsed))) => {
                    store.put(
                        NAMESPACE,
                        PRIMARY_KEY,
                        encode(&parsed.0, parsed.1, parsed.2),
                    )?;
                    (parsed.0, parsed.1, parsed.2, true)
                }
                (Some(Err(error)), None) | (None, Some(Err(error))) => return Err(error),
                (Some(Err(primary_error)), Some(Err(backup_error))) => {
                    return Err(RuntimeError::CorruptHostSlots {
                        primary: primary_error.to_string(),
                        backup: backup_error.to_string(),
                    });
                }
            };
        let mut host = Self {
            store,
            records,
            next_seq,
            generation,
            capacity,
            recovered_from_backup,
            recovered_running: 0,
            poisoned: false,
            tokens: HashMap::new(),
        };
        host.sync_tokens();
        // Crash recovery: a job still Running at open was
        // dispatched but its outcome never landed. Re-queue it
        // and persist the recovery before serving new work, so a
        // second crash replays from the same state.
        let running = host
            .records
            .iter()
            .filter(|record| record.state == HostState::Running)
            .count();
        if running > 0 {
            let mut recovered = host.records.clone();
            for record in &mut recovered {
                if record.state == HostState::Running {
                    record.state = HostState::Queued;
                }
            }
            let next_seq = host.next_seq;
            host.persist(recovered, next_seq)?;
            host.recovered_running = running;
        }
        Ok(host)
    }

    fn sync_tokens(&mut self) {
        self.tokens.retain(|key, _| {
            self.records
                .iter()
                .any(|record| &record.key == key && record.state != HostState::Finished)
        });
        for record in &self.records {
            if record.state != HostState::Finished {
                self.tokens.entry(record.key.clone()).or_default();
            }
        }
    }

    /// Persist a new ledger state backup-then-primary at
    /// `generation + 1`, swapping memory only after both writes
    /// land. Any slot failure poisons the instance: the write
    /// may have landed, so reopen must arbitrate instead of a
    /// stale baseline overwriting it.
    fn persist(&mut self, records: Vec<Record>, next_seq: u64) -> Result<(), RuntimeError> {
        if self.poisoned {
            return Err(RuntimeError::HostPoisoned);
        }
        let generation = self
            .generation
            .checked_add(1)
            .ok_or(RuntimeError::HostGenerationExhausted)?;
        let bytes = encode(&records, next_seq, generation);
        if let Err(error) = self.store.put(NAMESPACE, BACKUP_KEY, bytes.clone()) {
            self.poisoned = true;
            return Err(error.into());
        }
        if let Err(error) = self.store.put(NAMESPACE, PRIMARY_KEY, bytes) {
            self.poisoned = true;
            return Err(error.into());
        }
        self.records = records;
        self.next_seq = next_seq;
        self.generation = generation;
        self.sync_tokens();
        Ok(())
    }

    fn check_live(&self) -> Result<(), RuntimeError> {
        if self.poisoned {
            Err(RuntimeError::HostPoisoned)
        } else {
            Ok(())
        }
    }

    /// Submit a job: persist its intent, then acknowledge.
    /// Duplicates return the existing receipt with
    /// `duplicate() == true`; a full pending queue and a
    /// payload conflict are refused persisting nothing. A job
    /// already at/past its deadline is recorded `TimedOut`
    /// immediately and never executes.
    pub fn submit(&mut self, job: HostJob, now_ms: u64) -> Result<HostReceipt, RuntimeError> {
        self.check_live()?;
        if let Some(existing) = self.records.iter().find(|record| record.key == job.key) {
            if existing.payload != job.payload {
                return Err(RuntimeError::HostConflict);
            }
            return Ok(existing.receipt(true));
        }
        if self.pending_len() >= self.capacity {
            return Err(RuntimeError::HostQueueFull {
                limit: self.capacity,
            });
        }
        if self.records.len() >= MAX_RECORDS {
            return Err(RuntimeError::HostQueueFull { limit: MAX_RECORDS });
        }
        let seq = self.next_seq;
        let next_seq = seq
            .checked_add(1)
            .ok_or(RuntimeError::HostInvalid("host sequence exhausted"))?;
        let (state, outcome) = if job.deadline_ms.is_some_and(|deadline| now_ms >= deadline) {
            (HostState::Finished, Some(HostOutcome::TimedOut))
        } else {
            (HostState::Queued, None)
        };
        let mut records = self.records.clone();
        records.push(Record {
            seq,
            key: job.key,
            payload: job.payload,
            deadline_ms: job.deadline_ms,
            state,
            attempts: 0,
            outcome,
        });
        self.persist(records, next_seq)?;
        let record = self
            .records
            .last()
            .ok_or(RuntimeError::HostInvalid("submitted record missing"))?;
        Ok(record.receipt(false))
    }

    /// Dispatch the oldest queued job to the executor, in FIFO
    /// order. `Running` (attempt incremented) is durable before
    /// the callback and the outcome is durable before the
    /// receipt returns. A queued job at/past its deadline, or
    /// whose cancel token is already set, finishes without
    /// executing. Returns `Ok(None)` when nothing is queued.
    pub fn run_next<E: HostExecutor>(
        &mut self,
        now_ms: u64,
        executor: &mut E,
    ) -> Result<Option<HostReceipt>, RuntimeError> {
        self.check_live()?;
        let Some(index) = self
            .records
            .iter()
            .position(|record| record.state == HostState::Queued)
        else {
            return Ok(None);
        };
        if self.records[index].expired(now_ms) {
            let mut records = self.records.clone();
            records[index].state = HostState::Finished;
            records[index].outcome = Some(HostOutcome::TimedOut);
            let next_seq = self.next_seq;
            self.persist(records, next_seq)?;
            return Ok(Some(self.records[index].receipt(false)));
        }
        let token = self
            .tokens
            .get(&self.records[index].key)
            .cloned()
            .unwrap_or_default();
        if token.is_cancelled() {
            let mut records = self.records.clone();
            records[index].state = HostState::Finished;
            records[index].outcome = Some(HostOutcome::Cancelled);
            let next_seq = self.next_seq;
            self.persist(records, next_seq)?;
            return Ok(Some(self.records[index].receipt(false)));
        }
        let mut records = self.records.clone();
        records[index].state = HostState::Running;
        records[index].attempts = records[index].attempts.saturating_add(1);
        let dispatch = HostDispatch {
            key: records[index].key.clone(),
            payload: records[index].payload.clone(),
            attempt: records[index].attempts,
            deadline_ms: records[index].deadline_ms,
        };
        let next_seq = self.next_seq;
        self.persist(records, next_seq)?;
        // The callback runs with Running durable: a crash or
        // panic here replays this job on reopen (at-least-once).
        let outcome = if token.is_cancelled() {
            HostOutcome::Cancelled
        } else {
            match executor.execute(&dispatch, &token) {
                Ok(output) if output.len() <= MAX_HOST_OUTPUT_LEN => {
                    if token.is_cancelled() {
                        HostOutcome::Cancelled
                    } else {
                        HostOutcome::Completed { output }
                    }
                }
                Ok(_) => HostOutcome::Failed {
                    error: "executor output exceeds limit".to_string(),
                },
                Err(error) => {
                    if token.is_cancelled() {
                        HostOutcome::Cancelled
                    } else {
                        HostOutcome::Failed {
                            error: truncate_error(error),
                        }
                    }
                }
            }
        };
        let mut records = self.records.clone();
        records[index].state = HostState::Finished;
        records[index].outcome = Some(outcome);
        let next_seq = self.next_seq;
        self.persist(records, next_seq)?;
        Ok(Some(self.records[index].receipt(false)))
    }

    /// Claim the oldest queued job for execution outside the
    /// host: `Running` (attempt incremented) is durable before
    /// the claim returns, exactly as in [`Self::run_next`], but
    /// the executor callback runs wherever the caller puts it
    /// (a thread pool), and the outcome lands through
    /// [`Self::complete_claimed`]. Queued jobs already at/past
    /// their deadline, or whose cancel token is already set,
    /// finish `TimedOut`/`Cancelled` durably and are skipped
    /// (their outcome stays readable via [`Self::get`]); the
    /// next claimable job is claimed instead. Returns
    /// `Ok(None)` when nothing is claimable.
    pub fn claim_next(&mut self, now_ms: u64) -> Result<Option<HostClaim>, RuntimeError> {
        self.check_live()?;
        loop {
            let Some(index) = self
                .records
                .iter()
                .position(|record| record.state == HostState::Queued)
            else {
                return Ok(None);
            };
            let token = self
                .tokens
                .get(&self.records[index].key)
                .cloned()
                .unwrap_or_default();
            let settled = if self.records[index].expired(now_ms) {
                Some(HostOutcome::TimedOut)
            } else if token.is_cancelled() {
                Some(HostOutcome::Cancelled)
            } else {
                None
            };
            if let Some(outcome) = settled {
                let mut records = self.records.clone();
                records[index].state = HostState::Finished;
                records[index].outcome = Some(outcome);
                let next_seq = self.next_seq;
                self.persist(records, next_seq)?;
                continue;
            }
            let mut records = self.records.clone();
            records[index].state = HostState::Running;
            records[index].attempts = records[index].attempts.saturating_add(1);
            let dispatch = HostDispatch {
                key: records[index].key.clone(),
                payload: records[index].payload.clone(),
                attempt: records[index].attempts,
                deadline_ms: records[index].deadline_ms,
            };
            let next_seq = self.next_seq;
            self.persist(records, next_seq)?;
            return Ok(Some(HostClaim { dispatch, token }));
        }
    }

    /// Settle a job claimed with [`Self::claim_next`]: the
    /// outcome is durable before the receipt returns. A cancel
    /// token set before settlement wins over a completed or
    /// failed outcome, and an oversized output is recorded
    /// `Failed`, mirroring [`Self::run_next`]. Settling a key
    /// that is not `Running` (unknown, queued, or already
    /// finished — a duplicate settlement) is refused and
    /// writes nothing, so a late worker can never overwrite a
    /// recorded outcome.
    pub fn complete_claimed(
        &mut self,
        key: &str,
        outcome: HostOutcome,
    ) -> Result<HostReceipt, RuntimeError> {
        self.check_live()?;
        let Some(index) = self
            .records
            .iter()
            .position(|record| record.key == key && record.state == HostState::Running)
        else {
            return Err(RuntimeError::HostInvalid("job not running"));
        };
        let token = self.tokens.get(key).cloned().unwrap_or_default();
        let outcome = if token.is_cancelled()
            && matches!(
                outcome,
                HostOutcome::Completed { .. } | HostOutcome::Failed { .. }
            ) {
            HostOutcome::Cancelled
        } else if let HostOutcome::Completed { output } = &outcome {
            if output.len() > MAX_HOST_OUTPUT_LEN {
                HostOutcome::Failed {
                    error: "executor output exceeds limit".to_string(),
                }
            } else {
                outcome
            }
        } else if let HostOutcome::Failed { error } = outcome {
            HostOutcome::Failed {
                error: truncate_error(error),
            }
        } else {
            outcome
        };
        let mut records = self.records.clone();
        records[index].state = HostState::Finished;
        records[index].outcome = Some(outcome);
        let next_seq = self.next_seq;
        self.persist(records, next_seq)?;
        Ok(self.records[index].receipt(false))
    }

    /// Keys of every pending (queued or running) job, oldest
    /// first — the reconciliation view a dispatcher uses after
    /// recovery or before shutdown to account for every job it
    /// still owes an outcome.
    #[must_use]
    pub fn pending_keys(&self) -> Vec<String> {
        self.records
            .iter()
            .filter(|record| record.state != HostState::Finished)
            .map(|record| record.key.clone())
            .collect()
    }

    /// Dispatch up to `max_jobs` queued jobs at the same
    /// `now_ms`, oldest first, returning their receipts.
    pub fn run_all<E: HostExecutor>(
        &mut self,
        now_ms: u64,
        executor: &mut E,
        max_jobs: usize,
    ) -> Result<Vec<HostReceipt>, RuntimeError> {
        let mut receipts = Vec::new();
        while receipts.len() < max_jobs {
            match self.run_next(now_ms, executor)? {
                Some(receipt) => receipts.push(receipt),
                None => break,
            }
        }
        Ok(receipts)
    }

    /// Cancel a pending job. A queued job finishes `Cancelled`
    /// durably and never executes; a running job's token is set
    /// so its outcome records `Cancelled` when the callback
    /// returns. Unknown or finished keys return `Ok(false)`.
    pub fn cancel(&mut self, key: &str) -> Result<bool, RuntimeError> {
        self.check_live()?;
        let Some(index) = self.records.iter().position(|record| record.key == key) else {
            return Ok(false);
        };
        match self.records[index].state {
            HostState::Finished => Ok(false),
            HostState::Running => {
                if let Some(token) = self.tokens.get(key) {
                    token.cancel();
                }
                Ok(true)
            }
            HostState::Queued => {
                if let Some(token) = self.tokens.get(key) {
                    token.cancel();
                }
                let mut records = self.records.clone();
                records[index].state = HostState::Finished;
                records[index].outcome = Some(HostOutcome::Cancelled);
                let next_seq = self.next_seq;
                self.persist(records, next_seq)?;
                Ok(true)
            }
        }
    }

    /// Sweep every queued job at/past its deadline to
    /// `TimedOut` in one persisted mutation; returns how many
    /// expired. Running jobs are the executor's cooperative
    /// deadline responsibility.
    pub fn expire(&mut self, now_ms: u64) -> Result<usize, RuntimeError> {
        self.check_live()?;
        let mut records = self.records.clone();
        let mut expired = 0;
        for record in &mut records {
            if record.state == HostState::Queued && record.expired(now_ms) {
                record.state = HostState::Finished;
                record.outcome = Some(HostOutcome::TimedOut);
                expired += 1;
            }
        }
        if expired == 0 {
            return Ok(0);
        }
        let next_seq = self.next_seq;
        self.persist(records, next_seq)?;
        Ok(expired)
    }

    /// Clone the cancel token for a pending job, to cancel it
    /// from another thread while it runs. `None` for unknown or
    /// finished keys.
    #[must_use]
    pub fn cancel_handle(&self, key: &str) -> Option<HostCancelToken> {
        self.tokens.get(key).cloned()
    }

    /// Look up one job by idempotency key.
    #[must_use]
    pub fn get(&self, key: &str) -> Option<HostJobView> {
        self.records
            .iter()
            .find(|record| record.key == key)
            .map(Record::view)
    }

    /// Queued plus running jobs — the backpressure measure.
    #[must_use]
    pub fn pending_len(&self) -> usize {
        self.records
            .iter()
            .filter(|record| record.state != HostState::Finished)
            .count()
    }

    /// Total retained records, finished included.
    #[must_use]
    pub fn len(&self) -> usize {
        self.records.len()
    }

    /// Whether no job was ever submitted.
    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.records.is_empty()
    }

    /// Persistence generation; advances per persisted mutation.
    #[must_use]
    pub fn generation(&self) -> u64 {
        self.generation
    }

    /// Whether this open took the ledger from the backup slot.
    #[must_use]
    pub fn recovered_from_backup(&self) -> bool {
        self.recovered_from_backup
    }

    /// How many crash-left `Running` jobs this open re-queued.
    #[must_use]
    pub fn recovered_running(&self) -> usize {
        self.recovered_running
    }

    /// Whether an ambiguous slot write poisoned this instance:
    /// mutations are refused until the host is reopened.
    #[must_use]
    pub fn needs_reopen(&self) -> bool {
        self.poisoned
    }

    /// Give back the underlying store.
    pub fn into_store(self) -> S {
        self.store
    }
}

impl<S: Store> std::fmt::Debug for ExecutorHost<S> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ExecutorHost")
            .field("records", &self.records.len())
            .field("pending", &self.pending_len())
            .field("generation", &self.generation)
            .field("recovered_running", &self.recovered_running)
            .finish_non_exhaustive()
    }
}
