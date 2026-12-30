//! `ExecutorHost` tests: dispatch -> executor callback ->
//! durable ledger, crash recovery replay, duplicate-delivery
//! idempotency, bounded-queue backpressure, deadline timeout,
//! cooperative cancellation, and two-slot corruption handling.
//! Real-device verification NOT_RUN.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

use wc_runtime::{
    ExecutorHost, HostCancelToken, HostDispatch, HostExecutor, HostJob, HostOutcome, HostState,
    RuntimeError,
};
use wc_storage::{MemoryStore, StorageError, Store};

const NS: &str = "runtime-executor-host";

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

/// Store wrapper whose puts fail (without landing) while armed,
/// to simulate a crash between the executor callback returning
/// and the outcome write landing.
#[derive(Clone)]
struct FailPutStore {
    inner: SharedStore,
    armed: Arc<AtomicBool>,
}

impl Store for FailPutStore {
    fn get(&self, namespace: &str, key: &str) -> Result<Option<Vec<u8>>, StorageError> {
        self.inner.get(namespace, key)
    }
    fn put(&self, namespace: &str, key: &str, value: Vec<u8>) -> Result<(), StorageError> {
        if self.armed.load(Ordering::SeqCst) {
            return Err(StorageError::Io(std::io::Error::other(
                "injected put failure",
            )));
        }
        self.inner.put(namespace, key, value)
    }
    fn delete(&self, namespace: &str, key: &str) -> Result<(), StorageError> {
        self.inner.delete(namespace, key)
    }
    fn list_keys(&self, namespace: &str) -> Result<Vec<String>, StorageError> {
        self.inner.list_keys(namespace)
    }
}

#[derive(Default)]
struct EchoExecutor {
    calls: usize,
    seen: Vec<(String, u32)>,
}

impl HostExecutor for EchoExecutor {
    fn execute(
        &mut self,
        dispatch: &HostDispatch,
        _cancel: &HostCancelToken,
    ) -> Result<Vec<u8>, String> {
        self.calls += 1;
        self.seen
            .push((dispatch.key().to_string(), dispatch.attempt()));
        Ok(dispatch.payload().to_vec())
    }
}

fn job(key: &str, payload: &[u8]) -> HostJob {
    HostJob::new(key, payload.to_vec()).unwrap()
}

#[test]
fn dispatch_executes_persists_and_duplicate_never_reexecutes() {
    let store = SharedStore::default();
    let mut host = ExecutorHost::open(store.clone(), 4).unwrap();
    let receipt = host.submit(job("k1", b"hello"), 100).unwrap();
    assert!(!receipt.duplicate());
    assert_eq!(receipt.state(), HostState::Queued);

    // Duplicate while queued: same receipt identity, no new job.
    let dup = host.submit(job("k1", b"hello"), 110).unwrap();
    assert!(dup.duplicate());
    assert_eq!(host.len(), 1);
    assert_eq!(host.pending_len(), 1);

    let mut executor = EchoExecutor::default();
    let done = host.run_next(120, &mut executor).unwrap().unwrap();
    assert_eq!(done.state(), HostState::Finished);
    assert_eq!(
        done.outcome(),
        Some(&HostOutcome::Completed {
            output: b"hello".to_vec()
        })
    );
    assert_eq!(executor.calls, 1);
    assert_eq!(executor.seen, vec![("k1".to_string(), 1)]);
    assert!(host.run_next(130, &mut executor).unwrap().is_none());
    drop(host);

    // Restart: outcome survives, re-delivery dedupes against the
    // finished record, executor is never called again.
    let mut reopened = ExecutorHost::open(store, 4).unwrap();
    assert_eq!(reopened.recovered_running(), 0);
    let view = reopened.get("k1").unwrap();
    assert_eq!(view.state(), HostState::Finished);
    assert_eq!(view.attempts(), 1);
    let dup = reopened.submit(job("k1", b"hello"), 200).unwrap();
    assert!(dup.duplicate());
    assert_eq!(
        dup.outcome(),
        Some(&HostOutcome::Completed {
            output: b"hello".to_vec()
        })
    );
    let mut executor = EchoExecutor::default();
    assert!(reopened.run_next(210, &mut executor).unwrap().is_none());
    assert_eq!(executor.calls, 0);

    // Same key, different payload: conflict, original stands.
    let err = reopened.submit(job("k1", b"other"), 220).unwrap_err();
    assert!(matches!(err, RuntimeError::HostConflict));
    assert_eq!(reopened.len(), 1);
}

#[test]
fn crash_after_callback_replays_running_job_on_reopen() {
    let inner = SharedStore::default();
    let armed = Arc::new(AtomicBool::new(false));
    let store = FailPutStore {
        inner: inner.clone(),
        armed: armed.clone(),
    };
    let mut host = ExecutorHost::open(store, 4).unwrap();
    host.submit(job("k1", b"work"), 100).unwrap();

    // Executor arms the store failure, then returns: Running is
    // durable, the outcome write fails, the instance poisons.
    struct ArmThenOk(Arc<AtomicBool>);
    impl HostExecutor for ArmThenOk {
        fn execute(
            &mut self,
            _dispatch: &HostDispatch,
            _cancel: &HostCancelToken,
        ) -> Result<Vec<u8>, String> {
            self.0.store(true, Ordering::SeqCst);
            Ok(b"done".to_vec())
        }
    }
    let failed = host.run_next(110, &mut ArmThenOk(armed.clone()));
    assert!(matches!(failed, Err(RuntimeError::Storage(_))));
    assert!(host.needs_reopen());
    // Poisoned: further submits refused until reopen.
    assert!(matches!(
        host.submit(job("k2", b"x"), 120),
        Err(RuntimeError::HostPoisoned)
    ));
    drop(host);

    // Reopen: the crash-left Running job is re-queued (recovery
    // persisted) and replays with attempt 2, same key.
    armed.store(false, Ordering::SeqCst);
    let mut reopened = ExecutorHost::open(
        FailPutStore {
            inner,
            armed: armed.clone(),
        },
        4,
    )
    .unwrap();
    assert_eq!(reopened.recovered_running(), 1);
    let view = reopened.get("k1").unwrap();
    assert_eq!(view.state(), HostState::Queued);
    assert_eq!(view.attempts(), 1);

    let mut executor = EchoExecutor::default();
    let done = reopened.run_next(200, &mut executor).unwrap().unwrap();
    assert_eq!(done.state(), HostState::Finished);
    assert_eq!(executor.seen, vec![("k1".to_string(), 2)]);
    assert_eq!(reopened.get("k1").unwrap().attempts(), 2);
}

#[test]
fn bounded_queue_applies_backpressure() {
    let store = SharedStore::default();
    let mut host = ExecutorHost::open(store, 2).unwrap();
    host.submit(job("a", b"1"), 0).unwrap();
    host.submit(job("b", b"2"), 0).unwrap();
    let generation = host.generation();
    let err = host.submit(job("c", b"3"), 0).unwrap_err();
    assert!(matches!(err, RuntimeError::HostQueueFull { limit: 2 }));
    // Refused submit persisted nothing; duplicates still answer.
    assert_eq!(host.generation(), generation);
    assert_eq!(host.len(), 2);
    assert!(host.submit(job("a", b"1"), 0).unwrap().duplicate());

    // Draining one frees capacity; FIFO order holds.
    let mut executor = EchoExecutor::default();
    let receipts = host.run_all(10, &mut executor, 10).unwrap();
    assert_eq!(receipts.len(), 2);
    assert_eq!(receipts[0].key(), "a");
    assert_eq!(receipts[1].key(), "b");
    assert_eq!(host.pending_len(), 0);
    host.submit(job("c", b"3"), 20).unwrap();
    assert_eq!(host.pending_len(), 1);

    // Zero capacity is invalid, not an always-full queue.
    assert!(matches!(
        ExecutorHost::open(SharedStore::default(), 0),
        Err(RuntimeError::HostInvalid(_))
    ));
}

#[test]
fn timeout_and_cancel_never_execute() {
    let store = SharedStore::default();
    let mut host = ExecutorHost::open(store.clone(), 8).unwrap();

    // Already expired at submit: recorded TimedOut at once.
    let receipt = host
        .submit(job("late", b"x").deadline_ms(100), 100)
        .unwrap();
    assert_eq!(receipt.outcome(), Some(&HostOutcome::TimedOut));

    // Expires while queued: sweep, then dispatch finds nothing.
    host.submit(job("soon", b"x").deadline_ms(150), 100)
        .unwrap();
    host.submit(job("kept", b"x").deadline_ms(1_000), 100)
        .unwrap();
    assert_eq!(host.expire(150).unwrap(), 1);
    assert_eq!(
        host.get("soon").unwrap().outcome(),
        Some(&HostOutcome::TimedOut)
    );

    // Cancel while queued.
    host.submit(job("drop", b"x"), 100).unwrap();
    assert!(host.cancel("drop").unwrap());
    assert!(!host.cancel("drop").unwrap());
    assert!(!host.cancel("missing").unwrap());
    assert_eq!(
        host.get("drop").unwrap().outcome(),
        Some(&HostOutcome::Cancelled)
    );

    // Cancel via token during execution: outcome is Cancelled
    // even though the callback returns Ok.
    host.submit(job("coop", b"x"), 100).unwrap();
    let token = host.cancel_handle("coop").unwrap();
    struct CancelSelf;
    impl HostExecutor for CancelSelf {
        fn execute(
            &mut self,
            _dispatch: &HostDispatch,
            cancel: &HostCancelToken,
        ) -> Result<Vec<u8>, String> {
            cancel.cancel();
            Ok(b"ignored".to_vec())
        }
    }
    // FIFO: "kept" runs first with the echo executor.
    let mut executor = EchoExecutor::default();
    let kept = host.run_next(200, &mut executor).unwrap().unwrap();
    assert_eq!(kept.key(), "kept");
    let coop = host.run_next(200, &mut CancelSelf).unwrap().unwrap();
    assert_eq!(coop.outcome(), Some(&HostOutcome::Cancelled));
    assert!(token.is_cancelled());
    assert!(host.cancel_handle("coop").is_none());

    // Token set before dispatch: never executes.
    host.submit(job("pre", b"x"), 100).unwrap();
    host.cancel_handle("pre").unwrap().cancel();
    let mut executor = EchoExecutor::default();
    let pre = host.run_next(200, &mut executor).unwrap().unwrap();
    assert_eq!(pre.outcome(), Some(&HostOutcome::Cancelled));
    assert_eq!(executor.calls, 0);
    drop(host);

    // All terminal outcomes survive restart.
    let reopened = ExecutorHost::open(store, 8).unwrap();
    assert_eq!(reopened.pending_len(), 0);
    assert_eq!(
        reopened.get("late").unwrap().outcome(),
        Some(&HostOutcome::TimedOut)
    );
    assert_eq!(
        reopened.get("coop").unwrap().outcome(),
        Some(&HostOutcome::Cancelled)
    );
}

#[test]
fn executor_error_is_a_persisted_failed_outcome() {
    let store = SharedStore::default();
    let mut host = ExecutorHost::open(store.clone(), 4).unwrap();
    host.submit(job("bad", b"x"), 0).unwrap();
    struct Fail;
    impl HostExecutor for Fail {
        fn execute(
            &mut self,
            _dispatch: &HostDispatch,
            _cancel: &HostCancelToken,
        ) -> Result<Vec<u8>, String> {
            Err("boom".to_string())
        }
    }
    let receipt = host.run_next(10, &mut Fail).unwrap().unwrap();
    assert_eq!(
        receipt.outcome(),
        Some(&HostOutcome::Failed {
            error: "boom".to_string()
        })
    );
    drop(host);
    let reopened = ExecutorHost::open(store, 4).unwrap();
    assert_eq!(
        reopened.get("bad").unwrap().outcome(),
        Some(&HostOutcome::Failed {
            error: "boom".to_string()
        })
    );
}

#[test]
fn corrupt_slots_fail_closed_and_single_slot_repairs() {
    let store = SharedStore::default();
    let mut host = ExecutorHost::open(store.clone(), 4).unwrap();
    host.submit(job("k1", b"x"), 0).unwrap();
    drop(host);

    // One corrupt slot: the valid slot wins and repairs it.
    store.put(NS, "primary", vec![0xFF; 64]).unwrap();
    let reopened = ExecutorHost::open(store.clone(), 4).unwrap();
    assert!(reopened.recovered_from_backup());
    assert_eq!(reopened.len(), 1);
    drop(reopened);

    // Both corrupt: fail closed, overwrite nothing.
    store.put(NS, "primary", vec![0xFF; 64]).unwrap();
    store.put(NS, "backup", vec![0xFE; 64]).unwrap();
    let before = store.get(NS, "primary").unwrap();
    let err = ExecutorHost::open(store.clone(), 4).unwrap_err();
    assert!(matches!(err, RuntimeError::CorruptHostSlots { .. }));
    assert_eq!(store.get(NS, "primary").unwrap(), before);
}
