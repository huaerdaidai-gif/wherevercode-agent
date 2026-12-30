//! Real asynchronous execution and TCP transport, std only.
//!
//! [`AsyncExecutorHost`] wraps the durable [`ExecutorHost`]
//! ledger with a bounded `std::sync::mpsc` command channel, one
//! dispatcher thread that owns the host (so every ledger
//! mutation stays serial and durable-before-visible), and a
//! fixed pool of worker threads that run executor callbacks
//! concurrently outside the ledger. Jobs are claimed through
//! [`ExecutorHost::claim_next`] (`Running` durable before a
//! worker sees the job) and settled through
//! [`ExecutorHost::complete_claimed`] (outcome durable before
//! the receipt), so a crash mid-execution replays exactly as
//! with the synchronous host: on the next open, crash-left
//! `Running` jobs are re-queued, counted in
//! [`AsyncExecutorHost::recovered_running`], and dispatched
//! again automatically — the recovery reconciliation. Submit
//! is bounded twice: the command channel refuses with
//! [`RuntimeError::HostQueueFull`] instead of queueing without
//! limit, and the host capacity bounds pending jobs the same
//! way. Cancellation is cooperative: a queued job finishes
//! `Cancelled` without executing, a running job's token is set
//! and its recorded outcome is `Cancelled` when the callback
//! returns. Shutdown cancels every queued job, waits for
//! running callbacks to settle, then joins every thread; a
//! callback that never returns cannot be preempted and blocks
//! shutdown, exactly as it blocks the synchronous host. A
//! panicking callback is caught and recorded `Failed` so one
//! bad job cannot kill a worker thread (the synchronous host
//! treats a panic as a crash and replays instead).
//!
//! [`TcpFrameListener`] / [`TcpFrameConnection`] are real
//! `TcpListener` / `TcpStream` frame transport over
//! [`FrameReader`] / [`FrameWriter`]: partial reads reassemble
//! and corrupt bytes resync on the next frame magic, counted
//! in `skipped_bytes`, never silently hidden.
//! [`TcpFrameServer`] accepts connections on its own thread,
//! reads each connection on its own thread, and forwards
//! frames through a bounded channel — a slow consumer applies
//! backpressure to the socket instead of buffering without
//! limit. Shutdown wakes the accept loop, shuts down every
//! tracked connection socket, and joins the accept and every
//! connection thread, so stopping never hangs on an idle peer.
//! Connection records are removed as each connection ends, so
//! a long-lived server does not accumulate socket clones.
//!
//! No new dependency is introduced: threads and channels are
//! `std::thread` and `std::sync::mpsc` only. No clock is read;
//! callers supply `now_ms` as everywhere in this crate. The
//! clock supplied at open / submit is also the dispatch clock
//! for jobs claimed as a result, and for recovered jobs.

use std::collections::{HashMap, HashSet};
use std::io;
use std::net::{Shutdown, SocketAddr, TcpListener, TcpStream, ToSocketAddrs};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc::{sync_channel, Receiver, RecvTimeoutError, SyncSender};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::Duration;

use wc_protocol::Frame;
use wc_storage::Store;

use crate::host::HostClaim;
use crate::{
    ExecutorHost, HostExecutor, HostJob, HostJobView, HostOutcome, HostReceipt, RuntimeError,
};
use crate::{FrameReader, FrameWriter};

/// How long the dispatcher waits for a command before
/// re-checking worker completions. Completions also wake it
/// through the command channel, so this is only a backstop.
const DISPATCH_TICK: Duration = Duration::from_millis(50);

type Reply<T> = SyncSender<Result<T, RuntimeError>>;

enum Command {
    Submit {
        job: HostJob,
        now_ms: u64,
        reply: Reply<HostReceipt>,
    },
    Cancel {
        key: String,
        reply: Reply<bool>,
    },
    Get {
        key: String,
        reply: SyncSender<Option<HostJobView>>,
    },
    Pending {
        reply: SyncSender<usize>,
    },
    /// A worker settled a claim; the dispatcher records the
    /// outcome in the ledger and dispatches the next job at
    /// its last caller-supplied clock. A completion carries
    /// no timestamp of its own: a job deadline is not a
    /// completion time and must never advance that clock.
    Completed {
        key: String,
        outcome: HostOutcome,
    },
    Shutdown {
        reply: SyncSender<usize>,
    },
}

/// Cloneable handle to a running [`AsyncExecutorHost`]. Every
/// method is a bounded-channel round trip to the dispatcher
/// thread; none of them touches the ledger directly.
#[derive(Clone)]
pub struct AsyncHostHandle {
    commands: SyncSender<Command>,
    capacity: usize,
    recovered_running: usize,
}

impl AsyncHostHandle {
    fn round_trip<T>(&self, build: impl FnOnce(Reply<T>) -> Command) -> Result<T, RuntimeError> {
        let (reply_tx, reply_rx) = sync_channel(1);
        self.commands
            .try_send(build(reply_tx))
            .map_err(|_| RuntimeError::HostQueueFull {
                limit: self.capacity,
            })?;
        reply_rx
            .recv()
            .map_err(|_| RuntimeError::HostInvalid("dispatcher stopped"))?
    }

    /// Submit a job: persisted by the dispatcher before the
    /// receipt returns, then dispatched to a free worker.
    /// Duplicates dedupe by idempotency key and never
    /// re-execute; a full pending queue or a full command
    /// channel is refused [`RuntimeError::HostQueueFull`]
    /// persisting nothing (backpressure, never unbounded
    /// buffering).
    pub fn submit(&self, job: HostJob, now_ms: u64) -> Result<HostReceipt, RuntimeError> {
        self.round_trip(|reply| Command::Submit { job, now_ms, reply })
    }

    /// Cancel a pending job. Queued jobs finish `Cancelled`
    /// durably and never execute; a running job's token is set
    /// so its outcome records `Cancelled`. Unknown or finished
    /// keys return `Ok(false)`.
    pub fn cancel(&self, key: &str) -> Result<bool, RuntimeError> {
        let key = key.to_string();
        self.round_trip(|reply| Command::Cancel { key, reply })
    }

    /// Look up one job by idempotency key.
    pub fn get(&self, key: &str) -> Result<Option<HostJobView>, RuntimeError> {
        let (reply_tx, reply_rx) = sync_channel(1);
        self.commands
            .try_send(Command::Get {
                key: key.to_string(),
                reply: reply_tx,
            })
            .map_err(|_| RuntimeError::HostQueueFull {
                limit: self.capacity,
            })?;
        reply_rx
            .recv()
            .map_err(|_| RuntimeError::HostInvalid("dispatcher stopped"))
    }

    /// Queued plus running jobs — the backpressure measure.
    pub fn pending_len(&self) -> Result<usize, RuntimeError> {
        let (reply_tx, reply_rx) = sync_channel(1);
        self.commands
            .try_send(Command::Pending { reply: reply_tx })
            .map_err(|_| RuntimeError::HostQueueFull {
                limit: self.capacity,
            })?;
        reply_rx
            .recv()
            .map_err(|_| RuntimeError::HostInvalid("dispatcher stopped"))
    }

    /// How many crash-left `Running` jobs the open that
    /// started this host re-queued (recovery reconciliation).
    #[must_use]
    pub fn recovered_running(&self) -> usize {
        self.recovered_running
    }
}

impl std::fmt::Debug for AsyncHostHandle {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("AsyncHostHandle")
            .field("capacity", &self.capacity)
            .field("recovered_running", &self.recovered_running)
            .finish_non_exhaustive()
    }
}

/// The asynchronous executor host: a durable [`ExecutorHost`]
/// plus a dispatcher thread and a worker pool. Dropping it
/// without [`Self::shutdown`] requests the same orderly stop
/// (queued jobs cancelled, running jobs settled) and joins
/// the dispatcher; use `shutdown` to observe how many queued
/// jobs were cancelled.
pub struct AsyncExecutorHost {
    handle: AsyncHostHandle,
    dispatcher: Option<JoinHandle<()>>,
    stopped: bool,
}

impl AsyncExecutorHost {
    /// Open the ledger on `store`, reconcile crash-left
    /// `Running` jobs (re-queued by [`ExecutorHost::open`] and
    /// dispatched immediately at `now_ms`), and start
    /// `workers` executor threads, each with its own executor
    /// from `make_executor`. `capacity` bounds pending jobs
    /// and the command channel. Zero workers or capacity is
    /// refused before any thread starts.
    pub fn open<S, E, F>(
        store: S,
        capacity: usize,
        workers: usize,
        now_ms: u64,
        mut make_executor: F,
    ) -> Result<Self, RuntimeError>
    where
        S: Store + Send + 'static,
        E: HostExecutor + Send + 'static,
        F: FnMut() -> E + Send + 'static,
    {
        if workers == 0 {
            return Err(RuntimeError::HostInvalid("workers must be positive"));
        }
        let host = ExecutorHost::open(store, capacity)?;
        let recovered_running = host.recovered_running();
        // Bounded command channel: submits, cancels, lookups
        // and worker completions all share it, sized so every
        // pending job plus every worker can always report.
        let bound = capacity.saturating_add(workers).saturating_add(16);
        let (command_tx, command_rx) = sync_channel::<Command>(bound);
        let completion_tx = command_tx.clone();
        // Start every worker synchronously, before `open`
        // returns: a factory panic or a failed thread spawn is
        // an `open` error here, never a silently non-consuming
        // host whose jobs would sit Queued forever. Any
        // startup failure rolls back the workers already
        // started (work channel closed, threads joined).
        let (work_tx, work_rx) = sync_channel::<HostClaim>(workers);
        let work_rx = Arc::new(Mutex::new(work_rx));
        let mut pool: Vec<JoinHandle<()>> = Vec::new();
        let mut startup_error: Option<RuntimeError> = None;
        for index in 0..workers {
            let mut executor = match catch_unwind(AssertUnwindSafe(&mut make_executor)) {
                Ok(executor) => executor,
                Err(_) => {
                    startup_error = Some(RuntimeError::HostInvalid(
                        "executor factory panicked during worker startup",
                    ));
                    break;
                }
            };
            let work_rx = Arc::clone(&work_rx);
            let completions = completion_tx.clone();
            match std::thread::Builder::new()
                .name(format!("wc-async-host-worker-{index}"))
                .spawn(move || worker_loop(&mut executor, &work_rx, &completions))
            {
                Ok(handle) => pool.push(handle),
                Err(error) => {
                    startup_error = Some(RuntimeError::Io(error));
                    break;
                }
            }
        }
        if pool.is_empty() && startup_error.is_none() {
            startup_error = Some(RuntimeError::HostInvalid(
                "no worker thread could be started",
            ));
        }
        if let Some(error) = startup_error {
            drop(work_tx);
            for handle in pool {
                let _ = handle.join();
            }
            return Err(error);
        }
        // Keep the work sender and pool handles recoverable
        // if the dispatcher spawn itself fails: the closure
        // takes them out of the shared slot, so on failure
        // `open` can close the work channel and explicitly
        // join every worker instead of detaching their
        // handles with the dropped closure.
        let dispatch_state = Arc::new(Mutex::new(Some((work_tx, pool))));
        let closure_state = Arc::clone(&dispatch_state);
        let dispatcher = match std::thread::Builder::new()
            .name("wc-async-host-dispatch".to_string())
            .spawn(move || {
                let (work_tx, pool) = closure_state
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner())
                    .take()
                    .expect("dispatch state present at spawn");
                dispatch_loop(host, now_ms, command_rx, work_tx, pool);
            }) {
            Ok(dispatcher) => dispatcher,
            Err(error) => {
                if let Some((work_tx, pool)) = dispatch_state
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner())
                    .take()
                {
                    drop(work_tx);
                    for handle in pool {
                        let _ = handle.join();
                    }
                }
                return Err(RuntimeError::Io(error));
            }
        };
        Ok(Self {
            handle: AsyncHostHandle {
                commands: command_tx,
                capacity,
                recovered_running,
            },
            dispatcher: Some(dispatcher),
            stopped: false,
        })
    }

    /// A cloneable handle for submitting from other threads.
    #[must_use]
    pub fn handle(&self) -> AsyncHostHandle {
        self.handle.clone()
    }

    /// Submit a job (see [`AsyncHostHandle::submit`]).
    pub fn submit(&self, job: HostJob, now_ms: u64) -> Result<HostReceipt, RuntimeError> {
        self.handle.submit(job, now_ms)
    }

    /// Cancel a pending job (see [`AsyncHostHandle::cancel`]).
    pub fn cancel(&self, key: &str) -> Result<bool, RuntimeError> {
        self.handle.cancel(key)
    }

    /// Look up one job by idempotency key.
    pub fn get(&self, key: &str) -> Result<Option<HostJobView>, RuntimeError> {
        self.handle.get(key)
    }

    /// Queued plus running jobs.
    pub fn pending_len(&self) -> Result<usize, RuntimeError> {
        self.handle.pending_len()
    }

    /// Crash-left `Running` jobs re-queued at open.
    #[must_use]
    pub fn recovered_running(&self) -> usize {
        self.handle.recovered_running()
    }

    /// Orderly shutdown: cancel every queued job (recorded
    /// `Cancelled`, never executed), wait for running
    /// callbacks to settle and record their outcomes, then
    /// join the worker pool and the dispatcher. Returns how
    /// many queued jobs were cancelled. Never hangs on an
    /// idle pool; a callback that never returns blocks it
    /// (cooperative cancellation only, as documented).
    pub fn shutdown(mut self) -> usize {
        self.stop()
    }

    fn stop(&mut self) -> usize {
        if self.stopped {
            return 0;
        }
        self.stopped = true;
        let (reply_tx, reply_rx) = sync_channel(1);
        let cancelled = if self
            .handle
            .commands
            .send(Command::Shutdown { reply: reply_tx })
            .is_ok()
        {
            reply_rx.recv().unwrap_or(0)
        } else {
            0
        };
        if let Some(dispatcher) = self.dispatcher.take() {
            let _ = dispatcher.join();
        }
        cancelled
    }
}

impl Drop for AsyncExecutorHost {
    fn drop(&mut self) {
        if !self.stopped {
            let _ = self.stop();
        }
    }
}

impl std::fmt::Debug for AsyncExecutorHost {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("AsyncExecutorHost")
            .field("handle", &self.handle)
            .field("stopped", &self.stopped)
            .finish_non_exhaustive()
    }
}

/// Dispatcher: sole owner of the ledger. Claims jobs to free
/// workers, settles completions, and answers commands, so
/// ledger mutations never race however many workers execute.
fn dispatch_loop<S>(
    mut host: ExecutorHost<S>,
    open_now_ms: u64,
    commands: Receiver<Command>,
    work_tx: SyncSender<HostClaim>,
    pool: Vec<JoinHandle<()>>,
) where
    S: Store + Send + 'static,
{
    // Workers were all started synchronously by `open`, so
    // the pool is never empty here.
    let worker_count = pool.len();
    let mut running: HashSet<String> = HashSet::new();
    let mut last_now_ms = open_now_ms;
    // Recovery reconciliation: dispatch whatever the open
    // re-queued (and anything else already pending) at once.
    dispatch_ready(&mut host, &work_tx, worker_count, &mut running, last_now_ms);

    let mut shutdown_reply: Option<SyncSender<usize>> = None;
    let mut cancelled_queued = 0usize;
    loop {
        if shutdown_reply.is_some() && running.is_empty() {
            break;
        }
        match commands.recv_timeout(DISPATCH_TICK) {
            Ok(Command::Submit { job, now_ms, reply }) => {
                last_now_ms = now_ms;
                if shutdown_reply.is_some() {
                    let _ = reply.send(Err(RuntimeError::HostInvalid("host shutting down")));
                    continue;
                }
                let result = host.submit(job, now_ms);
                let _ = reply.send(result);
                dispatch_ready(&mut host, &work_tx, worker_count, &mut running, last_now_ms);
            }
            Ok(Command::Cancel { key, reply }) => {
                let _ = reply.send(host.cancel(&key));
                dispatch_ready(&mut host, &work_tx, worker_count, &mut running, last_now_ms);
            }
            Ok(Command::Get { key, reply }) => {
                let _ = reply.send(host.get(&key));
            }
            Ok(Command::Pending { reply }) => {
                let _ = reply.send(host.pending_len());
            }
            Ok(Command::Completed { key, outcome }) => {
                running.remove(&key);
                // A duplicate/late settlement is refused by the
                // ledger and writes nothing; there is no caller
                // left to report it to, and the recorded outcome
                // stands.
                let _ = host.complete_claimed(&key, outcome);
                if shutdown_reply.is_none() {
                    dispatch_ready(
                        &mut host,
                        &work_tx,
                        worker_count,
                        &mut running,
                        last_now_ms,
                    );
                }
            }
            Ok(Command::Shutdown { reply }) => {
                // Cancel every queued job; running jobs settle
                // through their completions before we break.
                for key in host.pending_keys() {
                    if !running.contains(&key) {
                        if let Ok(true) = host.cancel(&key) {
                            cancelled_queued += 1;
                        }
                    }
                }
                shutdown_reply = Some(reply);
            }
            Err(RecvTimeoutError::Timeout) => {
                if shutdown_reply.is_none() {
                    dispatch_ready(&mut host, &work_tx, worker_count, &mut running, last_now_ms);
                }
            }
            Err(RecvTimeoutError::Disconnected) => break,
        }
    }
    // Close the work channel so idle workers exit, then join
    // every thread: shutdown returns with nothing detached.
    drop(work_tx);
    for handle in pool {
        let _ = handle.join();
    }
    if let Some(reply) = shutdown_reply {
        let _ = reply.send(cancelled_queued);
    }
}

/// Claim queued jobs to free workers. The work channel is
/// bounded by the worker count and a claim is only taken when
/// a worker slot is free, so a claimed (`Running`) job is
/// never left sitting in a channel instead of executing.
fn dispatch_ready<S: Store>(
    host: &mut ExecutorHost<S>,
    work_tx: &SyncSender<HostClaim>,
    worker_count: usize,
    running: &mut HashSet<String>,
    now_ms: u64,
) {
    while running.len() < worker_count {
        match host.claim_next(now_ms) {
            Ok(Some(claim)) => {
                let key = claim.dispatch().key().to_string();
                match work_tx.try_send(claim) {
                    Ok(()) => {
                        running.insert(key);
                    }
                    Err(_) => {
                        // No worker can take it (pool failed to
                        // start): settle it failed rather than
                        // stranding it Running until a restart.
                        let _ = host.complete_claimed(
                            &key,
                            HostOutcome::Failed {
                                error: "no worker available".to_string(),
                            },
                        );
                        break;
                    }
                }
            }
            Ok(None) => break,
            Err(_) => break,
        }
    }
}

fn worker_loop<E: HostExecutor>(
    executor: &mut E,
    work_rx: &Mutex<Receiver<HostClaim>>,
    completions: &SyncSender<Command>,
) {
    loop {
        let claim = {
            let receiver = match work_rx.lock() {
                Ok(receiver) => receiver,
                Err(poisoned) => poisoned.into_inner(),
            };
            receiver.recv()
        };
        let Ok(claim) = claim else {
            return; // work channel closed: shutdown
        };
        let (dispatch, token) = claim.into_parts();
        let key = dispatch.key().to_string();
        let outcome = if token.is_cancelled() {
            HostOutcome::Cancelled
        } else {
            match catch_unwind(AssertUnwindSafe(|| executor.execute(&dispatch, &token))) {
                Ok(Ok(output)) => HostOutcome::Completed { output },
                Ok(Err(error)) => HostOutcome::Failed { error },
                Err(_) => HostOutcome::Failed {
                    error: "executor panicked".to_string(),
                },
            }
        };
        // The completion channel is bounded generously enough
        // for every worker; a blocking send here is the
        // backpressure that keeps settlement ordered.
        if completions
            .send(Command::Completed { key, outcome })
            .is_err()
        {
            return;
        }
    }
}

/// One real TCP connection carrying `wc-protocol` frames.
/// Reads reassemble partial frames and resync past corrupt
/// bytes (counted in [`Self::skipped_bytes`]); writes flush
/// every frame.
pub struct TcpFrameConnection {
    reader: FrameReader<TcpStream>,
    writer: FrameWriter<TcpStream>,
    peer: SocketAddr,
}

impl TcpFrameConnection {
    /// Connect to `addr` and wrap the stream as frame
    /// transport.
    pub fn connect(addr: impl ToSocketAddrs) -> Result<Self, RuntimeError> {
        let stream = TcpStream::connect(addr)?;
        Self::from_stream(stream)
    }

    /// Wrap an already-connected stream (the accept side).
    pub fn from_stream(stream: TcpStream) -> Result<Self, RuntimeError> {
        let peer = stream.peer_addr()?;
        let _ = stream.set_nodelay(true);
        let read_half = stream.try_clone()?;
        Ok(Self {
            reader: FrameReader::new(read_half),
            writer: FrameWriter::new(stream),
            peer,
        })
    }

    /// The peer socket address.
    #[must_use]
    pub fn peer_addr(&self) -> SocketAddr {
        self.peer
    }

    /// Send one frame, flushed.
    pub fn send_frame(&mut self, frame: &Frame) -> Result<(), RuntimeError> {
        self.writer.write_frame(frame)
    }

    /// Next valid frame, `Ok(None)` on clean EOF at a frame
    /// boundary. Corrupt bytes before it are skipped by resync
    /// and counted, not returned as an error.
    pub fn recv_frame(&mut self) -> Result<Option<Frame>, RuntimeError> {
        self.reader.next_frame()
    }

    /// Corrupt/garbage bytes skipped by resync so far.
    #[must_use]
    pub fn skipped_bytes(&self) -> u64 {
        self.reader.skipped_bytes()
    }

    /// Shut down both directions of the socket; a peer blocked
    /// reading sees EOF instead of hanging.
    pub fn shutdown(&self) -> io::Result<()> {
        self.writer.inner_ref().shutdown(Shutdown::Both)
    }
}

impl std::fmt::Debug for TcpFrameConnection {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("TcpFrameConnection")
            .field("peer", &self.peer)
            .field("skipped_bytes", &self.reader.skipped_bytes())
            .finish_non_exhaustive()
    }
}

/// A real `TcpListener` accepting frame connections.
pub struct TcpFrameListener {
    inner: TcpListener,
}

impl TcpFrameListener {
    /// Bind `addr` (use port 0 for an ephemeral loopback port
    /// in tests) and start listening.
    pub fn bind(addr: impl ToSocketAddrs) -> Result<Self, RuntimeError> {
        Ok(Self {
            inner: TcpListener::bind(addr)?,
        })
    }

    /// The bound local address.
    pub fn local_addr(&self) -> Result<SocketAddr, RuntimeError> {
        Ok(self.inner.local_addr()?)
    }

    /// Accept the next connection as frame transport.
    pub fn accept(&self) -> Result<TcpFrameConnection, RuntimeError> {
        let (stream, _) = self.inner.accept()?;
        TcpFrameConnection::from_stream(stream)
    }
}

impl std::fmt::Debug for TcpFrameListener {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("TcpFrameListener")
            .field("local_addr", &self.inner.local_addr().ok())
            .finish_non_exhaustive()
    }
}

/// Accept-loop TCP frame server: connections are read on
/// their own threads and frames forwarded through a bounded
/// channel, so a slow consumer backpressures the sockets
/// instead of buffering without limit. Corrupt bytes on any
/// connection resync and are counted in
/// [`Self::skipped_bytes`].
pub struct TcpFrameServer {
    local_addr: SocketAddr,
    frames: Option<Receiver<Frame>>,
    skipped: Arc<AtomicU64>,
    stopping: Arc<AtomicBool>,
    connections: Arc<Mutex<HashMap<u64, TcpStream>>>,
    connection_threads: Arc<Mutex<Vec<JoinHandle<()>>>>,
    accept_thread: Option<JoinHandle<()>>,
}

impl TcpFrameServer {
    /// Bind `addr` and start accepting. `capacity` bounds the
    /// frame channel (must be positive).
    pub fn bind(addr: impl ToSocketAddrs, capacity: usize) -> Result<Self, RuntimeError> {
        if capacity == 0 {
            return Err(RuntimeError::HostInvalid("capacity must be positive"));
        }
        let listener = TcpListener::bind(addr)?;
        let local_addr = listener.local_addr()?;
        let (frame_tx, frame_rx) = sync_channel::<Frame>(capacity);
        let skipped = Arc::new(AtomicU64::new(0));
        let stopping = Arc::new(AtomicBool::new(false));
        let connections: Arc<Mutex<HashMap<u64, TcpStream>>> = Arc::new(Mutex::new(HashMap::new()));
        let connection_threads: Arc<Mutex<Vec<JoinHandle<()>>>> = Arc::new(Mutex::new(Vec::new()));
        let accept_thread = {
            let skipped = Arc::clone(&skipped);
            let stopping = Arc::clone(&stopping);
            let connections = Arc::clone(&connections);
            let connection_threads = Arc::clone(&connection_threads);
            std::thread::Builder::new()
                .name("wc-tcp-frame-accept".to_string())
                .spawn(move || {
                    accept_loop(
                        listener,
                        frame_tx,
                        skipped,
                        stopping,
                        connections,
                        connection_threads,
                    );
                })
                .map_err(RuntimeError::Io)?
        };
        Ok(Self {
            local_addr,
            frames: Some(frame_rx),
            skipped,
            stopping,
            connections,
            connection_threads,
            accept_thread: Some(accept_thread),
        })
    }

    /// The bound local address.
    #[must_use]
    pub fn local_addr(&self) -> SocketAddr {
        self.local_addr
    }

    /// Next received frame, blocking. `None` once the server
    /// has shut down and every connection thread has ended.
    pub fn recv_frame(&self) -> Option<Frame> {
        self.frames.as_ref()?.recv().ok()
    }

    /// Next received frame within `timeout`; `None` on timeout
    /// or shutdown.
    pub fn recv_frame_timeout(&self, timeout: Duration) -> Option<Frame> {
        self.frames.as_ref()?.recv_timeout(timeout).ok()
    }

    /// Total corrupt/garbage bytes skipped by resync across
    /// every connection so far.
    #[must_use]
    pub fn skipped_bytes(&self) -> u64 {
        self.skipped.load(Ordering::SeqCst)
    }

    /// Connections currently tracked. A connection's record
    /// is removed when its reader thread ends, so this falls
    /// back as peers disconnect instead of only growing.
    #[must_use]
    pub fn connection_count(&self) -> usize {
        self.connections
            .lock()
            .map(|guard| guard.len())
            .unwrap_or(0)
    }

    /// Stop accepting, shut down every tracked connection
    /// socket (idle peers see EOF, blocked readers wake), and
    /// join the accept thread and every connection thread.
    /// Returns total skipped bytes. Never hangs on an idle
    /// connection.
    pub fn shutdown(mut self) -> u64 {
        self.stop();
        self.skipped_bytes()
    }

    fn stop(&mut self) {
        if self.stopping.swap(true, Ordering::SeqCst) {
            return;
        }
        // Wake the blocking accept with a throwaway connection.
        let _ = TcpStream::connect(self.local_addr);
        if let Some(handle) = self.accept_thread.take() {
            let _ = handle.join();
        }
        // No new connections can register now. Shut down every
        // tracked socket so blocked readers wake with EOF.
        if let Ok(connections) = self.connections.lock() {
            for stream in connections.values() {
                let _ = stream.shutdown(Shutdown::Both);
            }
        }
        // Dropping the receiver unblocks connection threads
        // parked on a full frame channel.
        self.frames = None;
        // Join every connection thread: shutdown returns with
        // nothing detached and no socket clone left tracked.
        let threads = self
            .connection_threads
            .lock()
            .map(|mut guard| std::mem::take(&mut *guard))
            .unwrap_or_default();
        for handle in threads {
            let _ = handle.join();
        }
    }
}

impl Drop for TcpFrameServer {
    fn drop(&mut self) {
        self.stop();
    }
}

impl std::fmt::Debug for TcpFrameServer {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("TcpFrameServer")
            .field("local_addr", &self.local_addr)
            .field("skipped_bytes", &self.skipped_bytes())
            .finish_non_exhaustive()
    }
}

fn accept_loop(
    listener: TcpListener,
    frame_tx: SyncSender<Frame>,
    skipped: Arc<AtomicU64>,
    stopping: Arc<AtomicBool>,
    connections: Arc<Mutex<HashMap<u64, TcpStream>>>,
    connection_threads: Arc<Mutex<Vec<JoinHandle<()>>>>,
) {
    let mut next_id = 0u64;
    loop {
        match listener.accept() {
            Ok((stream, _)) => {
                if stopping.load(Ordering::SeqCst) {
                    let _ = stream.shutdown(Shutdown::Both);
                    return;
                }
                // Reap finished connection threads so their
                // handles do not accumulate either.
                if let Ok(mut guard) = connection_threads.lock() {
                    let mut index = 0;
                    while index < guard.len() {
                        if guard[index].is_finished() {
                            let handle = guard.swap_remove(index);
                            let _ = handle.join();
                        } else {
                            index += 1;
                        }
                    }
                }
                let id = next_id;
                next_id += 1;
                if let Ok(tracked) = stream.try_clone() {
                    if let Ok(mut guard) = connections.lock() {
                        guard.insert(id, tracked);
                    }
                }
                // Bounded reads: shutdown joins connection
                // threads, and a socket shutdown does not
                // reliably wake a blocked recv on every
                // platform, so readers poll the stopping flag
                // at least this often.
                let _ = stream.set_read_timeout(Some(Duration::from_millis(100)));
                let frame_tx = frame_tx.clone();
                let skipped = Arc::clone(&skipped);
                let registry = Arc::clone(&connections);
                let conn_stopping = Arc::clone(&stopping);
                let spawned = std::thread::Builder::new()
                    .name("wc-tcp-frame-conn".to_string())
                    .spawn(move || {
                        connection_loop(stream, &frame_tx, &skipped, &conn_stopping);
                        // Recycle this connection's record (and
                        // its socket clone) as soon as it ends.
                        if let Ok(mut guard) = registry.lock() {
                            guard.remove(&id);
                        }
                    });
                match spawned {
                    Ok(handle) => {
                        if let Ok(mut guard) = connection_threads.lock() {
                            guard.push(handle);
                        }
                    }
                    Err(_) => {
                        if let Ok(mut guard) = connections.lock() {
                            if let Some(tracked) = guard.remove(&id) {
                                let _ = tracked.shutdown(Shutdown::Both);
                            }
                        }
                        return;
                    }
                }
            }
            Err(_) => {
                if stopping.load(Ordering::SeqCst) {
                    return;
                }
                // Transient accept failure: brief pause instead
                // of a hot spin, then keep accepting.
                std::thread::sleep(Duration::from_millis(10));
            }
        }
    }
}

fn connection_loop(
    stream: TcpStream,
    frame_tx: &SyncSender<Frame>,
    skipped: &AtomicU64,
    stopping: &AtomicBool,
) {
    let Ok(mut connection) = TcpFrameConnection::from_stream(stream) else {
        return;
    };
    let mut counted = 0u64;
    loop {
        match connection.recv_frame() {
            Ok(Some(frame)) => {
                let total = connection.skipped_bytes();
                skipped.fetch_add(total - counted, Ordering::SeqCst);
                counted = total;
                // Blocking send is the backpressure: a full
                // channel parks this reader, and the socket
                // buffer (then the peer) feels it.
                if frame_tx.send(frame).is_err() {
                    return;
                }
            }
            Ok(None) => {
                let total = connection.skipped_bytes();
                skipped.fetch_add(total - counted, Ordering::SeqCst);
                return;
            }
            Err(RuntimeError::Io(error))
                if matches!(
                    error.kind(),
                    io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut
                ) =>
            {
                // Read timeout tick (buffered partial bytes are
                // kept by the reader): exit promptly once the
                // server is stopping so shutdown can join us.
                if stopping.load(Ordering::SeqCst) {
                    let total = connection.skipped_bytes();
                    skipped.fetch_add(total - counted, Ordering::SeqCst);
                    return;
                }
            }
            Err(_) => {
                let total = connection.skipped_bytes();
                skipped.fetch_add(total - counted, Ordering::SeqCst);
                return;
            }
        }
    }
}
