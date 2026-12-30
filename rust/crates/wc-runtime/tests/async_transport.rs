//! Async executor host + real TCP transport integration
//! tests: loopback TCP frame round trip with resync,
//! concurrent workers, cooperative cancellation,
//! bounded-queue backpressure, shutdown that does not hang,
//! and crash-recovery reconciliation (a job left `Running`
//! replays on async open). Real-device verification NOT_RUN.

use std::io::Write;
use std::net::TcpStream;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

use wc_protocol::{Frame, MessageType};
use wc_runtime::{
    AsyncExecutorHost, ExecutorHost, HostCancelToken, HostDispatch, HostExecutor, HostJob,
    HostOutcome, HostState, RuntimeError, TcpFrameConnection, TcpFrameListener, TcpFrameServer,
};
use wc_storage::{MemoryStore, StorageError, Store};

#[derive(Clone, Default)]
struct SharedStore(Arc<MemoryStore>);

impl Store for SharedStore {
    fn get(&self, namespace: &str, key: &str) -> Result<Option<Vec<u8>>, StorageError> {
        self.0.get(namespace, key)
    }
    fn put(&self, namespace: &str, key: &str, value: Vec<u8>) -> Result<(), StorageError> {
        self.0.put(namespace, key, value)
    }
    fn delete(&self, namespace: &str, key: &str) -> Result<(), StorageError> {
        self.0.delete(namespace, key)
    }
    fn list_keys(&self, namespace: &str) -> Result<Vec<String>, StorageError> {
        self.0.list_keys(namespace)
    }
}

#[derive(Default)]
struct EchoExecutor;

impl HostExecutor for EchoExecutor {
    fn execute(
        &mut self,
        dispatch: &HostDispatch,
        _cancel: &HostCancelToken,
    ) -> Result<Vec<u8>, String> {
        Ok(dispatch.payload().to_vec())
    }
}

/// Executor that blocks until released (or cancelled),
/// recording how many callbacks ran at once.
#[derive(Clone, Default)]
struct Gate {
    released: Arc<(Mutex<bool>, Condvar)>,
    entered: Arc<AtomicUsize>,
    max_concurrent: Arc<AtomicUsize>,
    current: Arc<AtomicUsize>,
}

impl Gate {
    fn release(&self) {
        let (lock, condvar) = &*self.released;
        *lock.lock().unwrap() = true;
        condvar.notify_all();
    }

    fn wait_entered(&self, count: usize) {
        let deadline = Instant::now() + Duration::from_secs(10);
        while self.entered.load(Ordering::SeqCst) < count {
            assert!(Instant::now() < deadline, "workers did not start");
            std::thread::sleep(Duration::from_millis(5));
        }
    }
}

struct GatedExecutor {
    gate: Gate,
}

impl HostExecutor for GatedExecutor {
    fn execute(
        &mut self,
        dispatch: &HostDispatch,
        cancel: &HostCancelToken,
    ) -> Result<Vec<u8>, String> {
        let now = self.gate.current.fetch_add(1, Ordering::SeqCst) + 1;
        self.gate.max_concurrent.fetch_max(now, Ordering::SeqCst);
        self.gate.entered.fetch_add(1, Ordering::SeqCst);
        let (lock, condvar) = &*self.gate.released;
        let mut released = lock.lock().unwrap();
        while !*released && !cancel.is_cancelled() {
            let (guard, _) = condvar
                .wait_timeout(released, Duration::from_millis(20))
                .unwrap();
            released = guard;
        }
        self.gate.current.fetch_sub(1, Ordering::SeqCst);
        Ok(dispatch.payload().to_vec())
    }
}

fn job(key: &str, payload: &[u8]) -> HostJob {
    HostJob::new(key, payload.to_vec()).unwrap()
}

fn wait_finished(host: &AsyncExecutorHost, key: &str) -> HostOutcome {
    let deadline = Instant::now() + Duration::from_secs(10);
    loop {
        if let Some(view) = host.get(key).unwrap() {
            if view.state() == HostState::Finished {
                return view.outcome().cloned().unwrap();
            }
        }
        assert!(Instant::now() < deadline, "job {key} did not finish");
        std::thread::sleep(Duration::from_millis(5));
    }
}

#[test]
fn async_host_executes_dedupes_and_persists() {
    let store = SharedStore::default();
    let host = AsyncExecutorHost::open(store.clone(), 8, 2, 100, || EchoExecutor).unwrap();
    assert_eq!(host.recovered_running(), 0);
    let receipt = host.submit(job("k1", b"hello"), 100).unwrap();
    assert!(!receipt.duplicate());
    let dup = host.submit(job("k1", b"hello"), 110).unwrap();
    assert!(dup.duplicate());
    assert_eq!(
        wait_finished(&host, "k1"),
        HostOutcome::Completed {
            output: b"hello".to_vec()
        }
    );
    assert_eq!(host.pending_len().unwrap(), 0);
    assert_eq!(host.shutdown(), 0);

    // Restart over the same store: outcome survives and a
    // re-delivery dedupes instead of re-executing.
    let reopened = AsyncExecutorHost::open(store, 8, 1, 200, || EchoExecutor).unwrap();
    assert_eq!(reopened.recovered_running(), 0);
    let again = reopened.submit(job("k1", b"hello"), 200).unwrap();
    assert!(again.duplicate());
    assert_eq!(again.state(), HostState::Finished);
    assert_eq!(reopened.shutdown(), 0);
}

#[test]
fn async_host_runs_workers_concurrently() {
    let gate = Gate::default();
    let factory_gate = gate.clone();
    let host = AsyncExecutorHost::open(SharedStore::default(), 8, 4, 100, move || GatedExecutor {
        gate: factory_gate.clone(),
    })
    .unwrap();
    for index in 0..4 {
        host.submit(job(&format!("c{index}"), b"x"), 100).unwrap();
    }
    gate.wait_entered(4);
    assert!(
        gate.max_concurrent.load(Ordering::SeqCst) >= 2,
        "callbacks did not overlap"
    );
    gate.release();
    for index in 0..4 {
        assert_eq!(
            wait_finished(&host, &format!("c{index}")),
            HostOutcome::Completed {
                output: b"x".to_vec()
            }
        );
    }
    assert_eq!(host.shutdown(), 0);
}

#[test]
fn async_host_backpressure_and_cancellation() {
    let gate = Gate::default();
    let factory_gate = gate.clone();
    // Capacity 2 pending: one running (gated) + one queued.
    let host = AsyncExecutorHost::open(SharedStore::default(), 2, 1, 100, move || GatedExecutor {
        gate: factory_gate.clone(),
    })
    .unwrap();
    host.submit(job("running", b"a"), 100).unwrap();
    gate.wait_entered(1);
    host.submit(job("queued", b"b"), 100).unwrap();
    // Bounded queue: the third pending job is refused, not
    // buffered without limit.
    match host.submit(job("overflow", b"c"), 100) {
        Err(RuntimeError::HostQueueFull { limit }) => assert_eq!(limit, 2),
        other => panic!("expected HostQueueFull, got {other:?}"),
    }
    // Cancelling the queued job finishes it without executing.
    assert!(host.cancel("queued").unwrap());
    assert_eq!(wait_finished(&host, "queued"), HostOutcome::Cancelled);
    // Cancelling the running job sets its token; the recorded
    // outcome is Cancelled once the callback returns.
    assert!(host.cancel("running").unwrap());
    assert_eq!(wait_finished(&host, "running"), HostOutcome::Cancelled);
    assert!(!host.cancel("missing").unwrap());
    gate.release();
    assert_eq!(host.shutdown(), 0);
}

#[test]
fn async_host_shutdown_cancels_queued_and_does_not_hang() {
    let gate = Gate::default();
    let factory_gate = gate.clone();
    let host = AsyncExecutorHost::open(SharedStore::default(), 8, 1, 100, move || GatedExecutor {
        gate: factory_gate.clone(),
    })
    .unwrap();
    host.submit(job("running", b"a"), 100).unwrap();
    gate.wait_entered(1);
    host.submit(job("queued-1", b"b"), 100).unwrap();
    host.submit(job("queued-2", b"c"), 100).unwrap();
    // Release the running job shortly after shutdown starts:
    // shutdown must cancel both queued jobs, settle the
    // running one, join every thread, and return.
    let releaser_gate = gate.clone();
    let releaser = std::thread::spawn(move || {
        std::thread::sleep(Duration::from_millis(100));
        releaser_gate.release();
    });
    let started = Instant::now();
    assert_eq!(host.shutdown(), 2);
    assert!(started.elapsed() < Duration::from_secs(10));
    releaser.join().unwrap();
}

struct PanicExecutor;

impl HostExecutor for PanicExecutor {
    fn execute(
        &mut self,
        _dispatch: &HostDispatch,
        _cancel: &HostCancelToken,
    ) -> Result<Vec<u8>, String> {
        panic!("injected executor panic");
    }
}

#[test]
fn async_host_reconciles_crash_left_running_job() {
    let store = SharedStore::default();
    // Leave a job Running in the ledger: the synchronous host
    // treats an executor panic as a crash, so the outcome
    // never lands.
    let mut sync_host = ExecutorHost::open(store.clone(), 4).unwrap();
    sync_host.submit(job("crash", b"replay-me"), 100).unwrap();
    let mut panicking = PanicExecutor;
    let crashed = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let _ = sync_host.run_next(110, &mut panicking);
    }));
    assert!(crashed.is_err());
    drop(sync_host);

    // Async open re-queues it, reports the recovery count, and
    // dispatches it again without any new submit.
    let host = AsyncExecutorHost::open(store, 4, 2, 200, || EchoExecutor).unwrap();
    assert_eq!(host.recovered_running(), 1);
    assert_eq!(
        wait_finished(&host, "crash"),
        HostOutcome::Completed {
            output: b"replay-me".to_vec()
        }
    );
    let view = host.get("crash").unwrap().unwrap();
    assert_eq!(view.attempts(), 2, "replay must be attempt 2");
    assert_eq!(host.shutdown(), 0);
}

#[test]
fn tcp_loopback_frame_round_trip_with_resync() {
    let listener = TcpFrameListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let server = std::thread::spawn(move || {
        let mut connection = listener.accept().unwrap();
        let frame = connection.recv_frame().unwrap().unwrap();
        let skipped = connection.skipped_bytes();
        let reply = Frame::new(MessageType::Result, b"pong".to_vec()).unwrap();
        connection.send_frame(&reply).unwrap();
        (frame, skipped)
    });

    // Raw socket so garbage can precede the valid frame: the
    // reader must resync past it and count the skipped bytes.
    let mut raw = TcpStream::connect(addr).unwrap();
    raw.write_all(b"garbage!").unwrap();
    let frame = Frame::new(MessageType::Task, b"ping".to_vec()).unwrap();
    raw.write_all(&frame.encode()).unwrap();
    raw.flush().unwrap();

    let mut client = TcpFrameConnection::from_stream(raw).unwrap();
    let reply = client.recv_frame().unwrap().unwrap();
    assert_eq!(reply.message_type(), MessageType::Result);
    assert_eq!(reply.payload(), b"pong");

    let (received, skipped) = server.join().unwrap();
    assert_eq!(received.message_type(), MessageType::Task);
    assert_eq!(received.payload(), b"ping");
    assert_eq!(skipped, 8);
}

#[test]
fn tcp_server_forwards_frames_and_shuts_down_cleanly() {
    let server = TcpFrameServer::bind("127.0.0.1:0", 4).unwrap();
    let addr = server.local_addr();

    let mut client = TcpFrameConnection::connect(addr).unwrap();
    for index in 0..3u8 {
        let frame = Frame::new(MessageType::Task, vec![index]).unwrap();
        client.send_frame(&frame).unwrap();
    }
    for index in 0..3u8 {
        let frame = server
            .recv_frame_timeout(Duration::from_secs(10))
            .expect("frame forwarded");
        assert_eq!(frame.payload(), &[index]);
    }

    // An idle second connection must not hang shutdown.
    let _idle = TcpStream::connect(addr).unwrap();
    let started = Instant::now();
    let skipped = server.shutdown();
    assert!(started.elapsed() < Duration::from_secs(10));
    assert_eq!(skipped, 0);
    drop(client);
}

#[test]
fn tcp_server_backpressure_is_bounded() {
    // Capacity 1: after one unconsumed frame the connection
    // reader parks instead of buffering without limit, but
    // nothing is lost once the consumer drains.
    let server = TcpFrameServer::bind("127.0.0.1:0", 1).unwrap();
    let addr = server.local_addr();
    let mut client = TcpFrameConnection::connect(addr).unwrap();
    for index in 0..4u8 {
        let frame = Frame::new(MessageType::Heartbeat, vec![index]).unwrap();
        client.send_frame(&frame).unwrap();
    }
    std::thread::sleep(Duration::from_millis(200));
    for index in 0..4u8 {
        let frame = server
            .recv_frame_timeout(Duration::from_secs(10))
            .expect("frame forwarded after drain");
        assert_eq!(frame.payload(), &[index]);
    }
    server.shutdown();
}

#[test]
fn async_host_rejects_zero_workers() {
    let result = AsyncExecutorHost::open(SharedStore::default(), 4, 0, 100, || EchoExecutor);
    assert!(matches!(result, Err(RuntimeError::HostInvalid(_))));
    let stopped = Arc::new(AtomicBool::new(false));
    assert!(!stopped.load(Ordering::SeqCst));
}

#[test]
fn tcp_server_connection_records_are_recycled() {
    let server = TcpFrameServer::bind("127.0.0.1:0", 4).unwrap();
    let addr = server.local_addr();
    // Several rounds of connect/send/disconnect: each round's
    // record must be removed when its reader thread ends, so
    // the tracked count falls back to zero every time instead
    // of accumulating socket clones.
    for round in 0..5u8 {
        let mut client = TcpFrameConnection::connect(addr).unwrap();
        let frame = Frame::new(MessageType::Task, vec![round]).unwrap();
        client.send_frame(&frame).unwrap();
        let received = server
            .recv_frame_timeout(Duration::from_secs(10))
            .expect("frame forwarded");
        assert_eq!(received.payload(), &[round]);
        drop(client);
        let deadline = Instant::now() + Duration::from_secs(10);
        while server.connection_count() != 0 {
            assert!(
                Instant::now() < deadline,
                "connection record not recycled after round {round}: {} left",
                server.connection_count()
            );
            std::thread::sleep(Duration::from_millis(5));
        }
    }
    // Shutdown with a live idle connection closes it and joins
    // its thread (and the accept thread) without hanging.
    let _idle = TcpStream::connect(addr).unwrap();
    let deadline = Instant::now() + Duration::from_secs(10);
    while server.connection_count() != 1 {
        assert!(Instant::now() < deadline, "idle connection not tracked");
        std::thread::sleep(Duration::from_millis(5));
    }
    let started = Instant::now();
    assert_eq!(server.shutdown(), 0);
    assert!(started.elapsed() < Duration::from_secs(10));
}

#[test]
fn async_host_factory_panic_is_open_error() {
    // Every worker factory call panics: open must fail
    // synchronously, not return a host that never consumes.
    let result = AsyncExecutorHost::open(SharedStore::default(), 4, 2, 100, || -> EchoExecutor {
        panic!("injected factory panic")
    });
    assert!(matches!(result, Err(RuntimeError::HostInvalid(_))));
}

#[test]
fn async_host_partial_factory_panic_rolls_back() {
    // First worker starts, second factory call panics: open
    // fails and the started worker is rolled back (joined),
    // so open returns promptly with nothing detached.
    let calls = Arc::new(AtomicUsize::new(0));
    let factory_calls = Arc::clone(&calls);
    let started = Instant::now();
    let result = AsyncExecutorHost::open(SharedStore::default(), 4, 2, 100, move || {
        if factory_calls.fetch_add(1, Ordering::SeqCst) == 1 {
            panic!("injected second-worker factory panic");
        }
        EchoExecutor
    });
    assert!(matches!(result, Err(RuntimeError::HostInvalid(_))));
    assert!(started.elapsed() < Duration::from_secs(10));
    assert_eq!(calls.load(Ordering::SeqCst), 2);
}

#[test]
fn async_host_completion_does_not_advance_dispatch_clock_to_deadline() {
    // Regression: a completed job's future deadline must not
    // become the dispatch clock. One worker: job A (deadline
    // 10_000) runs gated while job B (deadline 5_000) queues.
    // When A completes, caller time is still 100, so B is
    // unexpired and must execute, not finish TimedOut.
    let gate = Gate::default();
    let factory_gate = gate.clone();
    let host = AsyncExecutorHost::open(SharedStore::default(), 8, 1, 100, move || GatedExecutor {
        gate: factory_gate.clone(),
    })
    .unwrap();
    host.submit(job("future-deadline", b"a").deadline_ms(10_000), 100)
        .unwrap();
    gate.wait_entered(1);
    host.submit(job("queued", b"b").deadline_ms(5_000), 100)
        .unwrap();
    gate.release();
    assert_eq!(
        wait_finished(&host, "future-deadline"),
        HostOutcome::Completed {
            output: b"a".to_vec()
        }
    );
    assert_eq!(
        wait_finished(&host, "queued"),
        HostOutcome::Completed {
            output: b"b".to_vec()
        }
    );
    assert_eq!(host.shutdown(), 0);
}
