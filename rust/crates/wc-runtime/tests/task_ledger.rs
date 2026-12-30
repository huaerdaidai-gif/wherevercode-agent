//! `PersistentTaskService` tests: two-slot crash recovery,
//! generation arbitration, diverged-writer fail-closed,
//! write-failure atomicity, concurrent dispatch dedupe, and a
//! real `FileStore` restart. Real-device verification NOT_RUN.

use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use wc_runtime::{PersistentTaskService, RuntimeError};
use wc_storage::{FileStore, MemoryStore, StorageError, Store};
use wc_task_server::{StartTask, TaskService};

const NAMESPACE: &str = "runtime-task-ledger";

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

/// Store wrapper that fails primary-slot puts while armed, to
/// simulate a crash between the backup and primary writes.
struct FailPrimaryStore {
    inner: SharedStore,
    armed: Arc<AtomicBool>,
}

impl Store for FailPrimaryStore {
    fn get(&self, namespace: &str, key: &str) -> Result<Option<Vec<u8>>, StorageError> {
        self.inner.get(namespace, key)
    }
    fn put(&self, namespace: &str, key: &str, value: Vec<u8>) -> Result<(), StorageError> {
        if key == "primary" && self.armed.load(Ordering::SeqCst) {
            return Err(StorageError::Io(std::io::Error::other(
                "injected primary failure",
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

fn start_req() -> StartTask {
    StartTask::new("dev1", "持久化台账", "proj1")
        .unwrap()
        .reviewer("rev1")
        .unwrap()
        .channel("ch1")
        .unwrap()
        .idempotency_key("key1")
        .unwrap()
}

fn seeded(store: SharedStore) -> PersistentTaskService<SharedStore> {
    let mut ledger = PersistentTaskService::open(store).unwrap();
    ledger
        .mutate(|s| {
            s.register_agent("dev1").unwrap();
            s.register_agent("rev1").unwrap();
        })
        .unwrap();
    ledger
}

#[test]
fn restart_restores_ledger_and_idempotency() {
    let store = SharedStore::default();
    let mut ledger = seeded(store.clone());
    let id = ledger
        .mutate(|s| s.start_task(start_req(), 100))
        .unwrap()
        .unwrap();
    ledger
        .mutate(|s| s.claim_task(&id, "dev1", Some("att-1"), 200))
        .unwrap()
        .unwrap();
    let generation = ledger.generation();
    assert!(generation >= 3);
    drop(ledger);

    let mut reopened = PersistentTaskService::open(store).unwrap();
    assert_eq!(reopened.generation(), generation);
    assert!(!reopened.recovered_from_backup());
    let task = reopened.service().get(&id).unwrap();
    assert_eq!(task.state().as_str(), "claimed");
    assert_eq!(task.claimed_by_id(), Some("dev1"));
    // Dispatch replay after restart dedupes to the same task and
    // writes nothing (generation unchanged).
    let replay = reopened
        .mutate(|s| s.start_task(start_req(), 300))
        .unwrap()
        .unwrap();
    assert_eq!(replay, id);
    assert_eq!(reopened.generation(), generation);
    // Claim replay after restart is a no-op success.
    let version = reopened.service().get(&id).unwrap().version();
    reopened
        .mutate(|s| s.claim_task(&id, "dev1", Some("att-1"), 400))
        .unwrap()
        .unwrap();
    assert_eq!(reopened.service().get(&id).unwrap().version(), version);
    assert_eq!(reopened.generation(), generation);
}

#[test]
fn unchanged_mutation_writes_nothing() {
    let store = SharedStore::default();
    let mut ledger = seeded(store.clone());
    let generation = ledger.generation();
    let primary_before = store.get(NAMESPACE, "primary").unwrap();
    // A rejected operation with no side effects persists nothing.
    let result = ledger
        .mutate(|s| s.claim_task("task_999999", "dev1", None, 100))
        .unwrap();
    assert!(result.is_err());
    assert_eq!(ledger.generation(), generation);
    assert_eq!(store.get(NAMESPACE, "primary").unwrap(), primary_before);
}

#[test]
fn crash_between_slots_recovers_newer_backup() {
    let inner = SharedStore::default();
    let armed = Arc::new(AtomicBool::new(false));
    let store = FailPrimaryStore {
        inner: inner.clone(),
        armed: armed.clone(),
    };
    let mut ledger = PersistentTaskService::open(store).unwrap();
    ledger
        .mutate(|s| {
            s.register_agent("dev1").unwrap();
            s.register_agent("rev1").unwrap();
        })
        .unwrap();
    let generation_before = ledger.generation();

    // Crash window: backup write lands, primary write fails.
    armed.store(true, Ordering::SeqCst);
    let failed = ledger.mutate(|s| s.start_task(start_req(), 100));
    assert!(matches!(failed, Err(RuntimeError::Storage(_))));
    // Memory never moved ahead of the completed writes.
    assert_eq!(ledger.generation(), generation_before);
    assert!(ledger.service().list_all().is_empty());
    // The instance is poisoned: a further mutation from the
    // stale baseline is refused instead of overwriting the
    // backup-recovered state.
    assert!(ledger.needs_reopen());
    let refused = ledger.mutate(|s| s.start_task(start_req(), 150));
    assert!(matches!(refused, Err(RuntimeError::TaskLedgerPoisoned)));
    drop(ledger);

    // Reopen arbitrates by generation: the newer backup wins,
    // the stale primary is repaired, and the dispatch that
    // "failed" is present exactly once (idempotent retry safe).
    armed.store(false, Ordering::SeqCst);
    let mut reopened = PersistentTaskService::open(FailPrimaryStore {
        inner: inner.clone(),
        armed,
    })
    .unwrap();
    assert!(reopened.recovered_from_backup());
    assert_eq!(reopened.generation(), generation_before + 1);
    assert_eq!(reopened.service().list_all().len(), 1);
    let id = reopened.service().list_all()[0].task_id().to_string();
    let retry = reopened
        .mutate(|s| s.start_task(start_req(), 200))
        .unwrap()
        .unwrap();
    assert_eq!(retry, id);
    assert_eq!(reopened.service().list_all().len(), 1);
    // Primary slot was repaired to the recovered bytes.
    assert_eq!(
        inner.get(NAMESPACE, "primary").unwrap(),
        inner.get(NAMESPACE, "backup").unwrap()
    );
}

#[test]
fn corrupt_primary_recovers_from_backup_and_repairs() {
    let store = SharedStore::default();
    let mut ledger = seeded(store.clone());
    let id = ledger
        .mutate(|s| s.start_task(start_req(), 100))
        .unwrap()
        .unwrap();
    drop(ledger);

    store
        .put(NAMESPACE, "primary", b"torn write garbage".to_vec())
        .unwrap();
    let reopened = PersistentTaskService::open(store.clone()).unwrap();
    assert!(reopened.recovered_from_backup());
    assert!(reopened.service().get(&id).is_some());
    assert_eq!(
        store.get(NAMESPACE, "primary").unwrap(),
        store.get(NAMESPACE, "backup").unwrap()
    );
}

#[test]
fn both_slots_corrupt_fails_closed_without_overwriting() {
    let store = SharedStore::default();
    store
        .put(NAMESPACE, "primary", b"garbage-primary".to_vec())
        .unwrap();
    store
        .put(NAMESPACE, "backup", b"garbage-backup".to_vec())
        .unwrap();
    let err = PersistentTaskService::open(store.clone()).unwrap_err();
    assert!(matches!(err, RuntimeError::CorruptTaskLedger { .. }));
    assert_eq!(
        store.get(NAMESPACE, "primary").unwrap(),
        Some(b"garbage-primary".to_vec())
    );
    assert_eq!(
        store.get(NAMESPACE, "backup").unwrap(),
        Some(b"garbage-backup".to_vec())
    );
}

#[test]
fn diverged_equal_generation_writers_fail_closed() {
    // Two writers diverge from the same base generation; mixing
    // their slots must not silently pick a winner.
    let mut a = TaskService::new();
    a.register_agent("dev1").unwrap();
    let mut b = TaskService::new();
    b.register_agent("dev2").unwrap();

    let store = SharedStore::default();
    store
        .put(NAMESPACE, "primary", a.to_snapshot_bytes(1))
        .unwrap();
    store
        .put(NAMESPACE, "backup", b.to_snapshot_bytes(1))
        .unwrap();
    let err = PersistentTaskService::open(store.clone()).unwrap_err();
    assert!(matches!(err, RuntimeError::CorruptTaskLedger { .. }));
    // Nothing was overwritten.
    assert_eq!(
        store.get(NAMESPACE, "primary").unwrap(),
        Some(a.to_snapshot_bytes(1))
    );
    assert_eq!(
        store.get(NAMESPACE, "backup").unwrap(),
        Some(b.to_snapshot_bytes(1))
    );
}

#[test]
fn concurrent_dispatch_dedupes_to_one_task() {
    let store = SharedStore::default();
    let ledger = Arc::new(Mutex::new(seeded(store)));
    let generation_before = ledger.lock().unwrap().generation();

    let mut handles = Vec::new();
    for _ in 0..8 {
        let ledger = ledger.clone();
        handles.push(std::thread::spawn(move || {
            ledger
                .lock()
                .unwrap()
                .mutate(|s| s.start_task(start_req(), 100))
                .unwrap()
                .unwrap()
        }));
    }
    let ids: Vec<String> = handles.into_iter().map(|h| h.join().unwrap()).collect();
    assert!(ids.iter().all(|id| *id == ids[0]));
    let ledger = ledger.lock().unwrap();
    assert_eq!(ledger.service().list_all().len(), 1);
    // Only the winning dispatch persisted; replays wrote nothing.
    assert_eq!(ledger.generation(), generation_before + 1);
}

fn temp_dir(tag: &str) -> PathBuf {
    static N: AtomicU64 = AtomicU64::new(0);
    let dir = std::env::temp_dir().join(format!(
        "wc-runtime-ledger-{tag}-{}-{}",
        std::process::id(),
        N.fetch_add(1, Ordering::SeqCst)
    ));
    let _ = std::fs::remove_dir_all(&dir);
    dir
}

#[test]
fn file_store_restart_continues_claim_flow() {
    let dir = temp_dir("restart");
    let id = {
        let store = FileStore::new(&dir).unwrap();
        let mut ledger = PersistentTaskService::open(store).unwrap();
        ledger
            .mutate(|s| {
                s.register_agent("dev1").unwrap();
                s.register_agent("rev1").unwrap();
            })
            .unwrap();
        ledger
            .mutate(|s| s.start_task(start_req(), 100))
            .unwrap()
            .unwrap()
    };
    {
        let store = FileStore::new(&dir).unwrap();
        let mut ledger = PersistentTaskService::open(store).unwrap();
        assert_eq!(ledger.service().list_all().len(), 1);
        ledger
            .mutate(|s| s.claim_task(&id, "dev1", Some("att-1"), 200))
            .unwrap()
            .unwrap();
        assert_eq!(
            ledger.service().get(&id).unwrap().state().as_str(),
            "claimed"
        );
    }
    let _ = std::fs::remove_dir_all(&dir);
}

/// Store wrapper whose backup-slot put actually lands and then
/// reports an error (ambiguous acknowledgement).
struct AmbiguousBackupStore {
    inner: SharedStore,
    armed: Arc<AtomicBool>,
}

impl Store for AmbiguousBackupStore {
    fn get(&self, namespace: &str, key: &str) -> Result<Option<Vec<u8>>, StorageError> {
        self.inner.get(namespace, key)
    }
    fn put(&self, namespace: &str, key: &str, value: Vec<u8>) -> Result<(), StorageError> {
        self.inner.put(namespace, key, value)?;
        if key == "backup" && self.armed.load(Ordering::SeqCst) {
            return Err(StorageError::Io(std::io::Error::other(
                "injected ambiguous backup failure",
            )));
        }
        Ok(())
    }
    fn delete(&self, namespace: &str, key: &str) -> Result<(), StorageError> {
        self.inner.delete(namespace, key)
    }
    fn list_keys(&self, namespace: &str) -> Result<Vec<String>, StorageError> {
        self.inner.list_keys(namespace)
    }
}

#[test]
fn ambiguous_backup_write_poisons_and_recovers_on_reopen() {
    let inner = SharedStore::default();
    let armed = Arc::new(AtomicBool::new(false));
    let mut ledger = PersistentTaskService::open(AmbiguousBackupStore {
        inner: inner.clone(),
        armed: armed.clone(),
    })
    .unwrap();
    ledger
        .mutate(|s| {
            s.register_agent("dev1").unwrap();
            s.register_agent("rev1").unwrap();
        })
        .unwrap();

    // Backup write lands but reports failure: the instance must
    // poison itself rather than continue from the stale baseline.
    armed.store(true, Ordering::SeqCst);
    let failed = ledger.mutate(|s| s.start_task(start_req(), 100));
    assert!(matches!(failed, Err(RuntimeError::Storage(_))));
    assert!(ledger.needs_reopen());
    assert!(ledger.service().list_all().is_empty());
    let refused = ledger.mutate(|s| s.start_task(start_req(), 150));
    assert!(matches!(refused, Err(RuntimeError::TaskLedgerPoisoned)));
    drop(ledger);

    // Reopen recovers the landed mutation exactly once; the
    // idempotent retry dedupes instead of creating a second task.
    armed.store(false, Ordering::SeqCst);
    let mut reopened = PersistentTaskService::open(AmbiguousBackupStore { inner, armed }).unwrap();
    assert!(reopened.recovered_from_backup());
    assert_eq!(reopened.service().list_all().len(), 1);
    let id = reopened.service().list_all()[0].task_id().to_string();
    let retry = reopened
        .mutate(|s| s.start_task(start_req(), 200))
        .unwrap()
        .unwrap();
    assert_eq!(retry, id);
    assert_eq!(reopened.service().list_all().len(), 1);
}
