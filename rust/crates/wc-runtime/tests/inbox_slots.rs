//! `ChannelInbox` two-slot tests: generation arbitration,
//! crash-between-writes recovery, ambiguous-write poisoning,
//! diverged-writer fail-closed, legacy `WCD1` migration, and
//! concurrent offers. Real-device verification NOT_RUN.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use wc_channel::{DedupKey, DedupVerdict};
use wc_runtime::{ChannelInbox, RuntimeError};
use wc_storage::{MemoryStore, StorageError, Store};

const NS: &str = "runtime-inbox";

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

/// Fails puts to one named key while armed, before delegating:
/// a crash between the backup and primary writes.
struct FailKeyStore {
    inner: SharedStore,
    fail_key: &'static str,
    armed: Arc<AtomicBool>,
}

impl Store for FailKeyStore {
    fn get(&self, namespace: &str, key: &str) -> Result<Option<Vec<u8>>, StorageError> {
        self.inner.get(namespace, key)
    }
    fn put(&self, namespace: &str, key: &str, value: Vec<u8>) -> Result<(), StorageError> {
        if key == self.fail_key && self.armed.load(Ordering::SeqCst) {
            return Err(StorageError::Io(std::io::Error::other("injected failure")));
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

/// Lands the put, then reports failure once while armed: the
/// ambiguous commit a poisoned instance must not overwrite.
struct AmbiguousStore {
    inner: SharedStore,
    armed: Arc<AtomicBool>,
}

impl Store for AmbiguousStore {
    fn get(&self, namespace: &str, key: &str) -> Result<Option<Vec<u8>>, StorageError> {
        self.inner.get(namespace, key)
    }
    fn put(&self, namespace: &str, key: &str, value: Vec<u8>) -> Result<(), StorageError> {
        self.inner.put(namespace, key, value)?;
        if key == "backup" && self.armed.swap(false, Ordering::SeqCst) {
            return Err(StorageError::Io(std::io::Error::other(
                "injected ambiguous failure",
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

fn key(message: &str) -> DedupKey {
    DedupKey::new("chan-1", message, "chatgpt").unwrap()
}

fn fnv1a(bytes: &[u8]) -> u64 {
    let mut hash = 0xcbf2_9ce4_8422_2325u64;
    for byte in bytes {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

/// Hand-craft a `WCD2` record (messages must be sorted).
fn wcd2_record(generation: u64, messages: &[&str]) -> Vec<u8> {
    let mut out = Vec::new();
    out.extend_from_slice(b"WCD2");
    out.extend_from_slice(&generation.to_le_bytes());
    out.extend_from_slice(&(messages.len() as u32).to_le_bytes());
    for message in messages {
        for field in ["chan-1", message, "chatgpt"] {
            out.extend_from_slice(&(field.len() as u32).to_le_bytes());
            out.extend_from_slice(field.as_bytes());
        }
    }
    let checksum = fnv1a(&out);
    out.extend_from_slice(&checksum.to_le_bytes());
    out
}

fn legacy_record(messages: &[&str]) -> Vec<u8> {
    let mut out = Vec::new();
    out.extend_from_slice(b"WCD1");
    out.extend_from_slice(&(messages.len() as u32).to_le_bytes());
    for message in messages {
        for field in ["chan-1", message, "chatgpt"] {
            out.extend_from_slice(&(field.len() as u32).to_le_bytes());
            out.extend_from_slice(field.as_bytes());
        }
    }
    out
}

#[test]
fn corrupt_slot_recovers_from_the_other_and_repairs() {
    for corrupt in ["primary", "backup"] {
        let store = SharedStore::default();
        let mut inbox = ChannelInbox::open(store.clone()).unwrap();
        assert_eq!(inbox.offer(key("msg-1")).unwrap(), DedupVerdict::Fresh);
        assert_eq!(inbox.generation(), 1);
        drop(inbox);
        store.put(NS, corrupt, b"not a ledger".to_vec()).unwrap();
        let mut reopened = ChannelInbox::open(store.clone()).unwrap();
        assert_eq!(reopened.recovered_from_backup(), corrupt == "primary");
        assert_eq!(reopened.len(), 1);
        assert_eq!(
            reopened.offer(key("msg-1")).unwrap(),
            DedupVerdict::Duplicate
        );
        // Both slots repaired to identical bytes; next open is clean.
        assert_eq!(
            store.get(NS, "primary").unwrap(),
            store.get(NS, "backup").unwrap()
        );
        drop(reopened);
        let reopened = ChannelInbox::open(store).unwrap();
        assert!(!reopened.recovered_from_backup());
        assert_eq!(reopened.len(), 1);
    }
}

#[test]
fn crash_between_slot_writes_poisons_then_reopen_recovers() {
    let inner = SharedStore::default();
    let armed = Arc::new(AtomicBool::new(false));
    let store = FailKeyStore {
        inner: inner.clone(),
        fail_key: "primary",
        armed: armed.clone(),
    };
    let mut inbox = ChannelInbox::open(store).unwrap();
    assert_eq!(inbox.offer(key("msg-1")).unwrap(), DedupVerdict::Fresh);
    armed.store(true, Ordering::SeqCst);
    // Backup lands at generation 2, primary write fails.
    assert!(inbox.offer(key("msg-2")).is_err());
    assert_eq!(inbox.len(), 1);
    assert!(inbox.needs_reopen());
    // Known duplicates stay answerable; fresh offers are refused
    // instead of overwriting the recovered generation-2 state.
    assert_eq!(inbox.offer(key("msg-1")).unwrap(), DedupVerdict::Duplicate);
    match inbox.offer(key("msg-3")) {
        Err(RuntimeError::InboxPoisoned) => {}
        other => panic!("expected InboxPoisoned, got {other:?}"),
    }
    armed.store(false, Ordering::SeqCst);
    drop(inbox);
    let mut reopened = ChannelInbox::open(inner).unwrap();
    assert!(reopened.recovered_from_backup());
    assert_eq!(reopened.generation(), 2);
    assert_eq!(reopened.len(), 2);
    assert_eq!(
        reopened.offer(key("msg-2")).unwrap(),
        DedupVerdict::Duplicate
    );
    assert_eq!(reopened.offer(key("msg-3")).unwrap(), DedupVerdict::Fresh);
    assert_eq!(reopened.generation(), 3);
}

#[test]
fn ambiguous_backup_write_poisons_and_recovers_on_reopen() {
    let inner = SharedStore::default();
    let armed = Arc::new(AtomicBool::new(false));
    let store = AmbiguousStore {
        inner: inner.clone(),
        armed: armed.clone(),
    };
    let mut inbox = ChannelInbox::open(store).unwrap();
    assert_eq!(inbox.offer(key("msg-1")).unwrap(), DedupVerdict::Fresh);
    armed.store(true, Ordering::SeqCst);
    // Backup put lands, then reports failure.
    assert!(inbox.offer(key("msg-2")).is_err());
    assert!(inbox.needs_reopen());
    assert_eq!(inbox.len(), 1);
    drop(inbox);
    let mut reopened = ChannelInbox::open(inner).unwrap();
    assert!(reopened.recovered_from_backup());
    assert_eq!(reopened.len(), 2);
    assert_eq!(
        reopened.offer(key("msg-2")).unwrap(),
        DedupVerdict::Duplicate
    );
}

#[test]
fn both_slots_corrupt_fails_closed_without_overwriting() {
    let store = SharedStore::default();
    store.put(NS, "primary", b"junk-a".to_vec()).unwrap();
    store.put(NS, "backup", b"junk-b".to_vec()).unwrap();
    match ChannelInbox::open(store.clone()) {
        Err(RuntimeError::CorruptInboxSlots { .. }) => {}
        Err(e) => panic!("expected CorruptInboxSlots, got {e}"),
        Ok(_) => panic!("expected CorruptInboxSlots, opened ok"),
    }
    assert_eq!(store.get(NS, "primary").unwrap(), Some(b"junk-a".to_vec()));
    assert_eq!(store.get(NS, "backup").unwrap(), Some(b"junk-b".to_vec()));
}

#[test]
fn equal_generation_divergence_fails_closed() {
    // Two writers each persist a different first key at
    // generation 1; transplanting one's backup beside the
    // other's primary must not silently pick a winner.
    let a = SharedStore::default();
    let mut inbox_a = ChannelInbox::open(a.clone()).unwrap();
    inbox_a.offer(key("msg-a")).unwrap();
    drop(inbox_a);
    let b = SharedStore::default();
    let mut inbox_b = ChannelInbox::open(b.clone()).unwrap();
    inbox_b.offer(key("msg-b")).unwrap();
    drop(inbox_b);
    a.put(NS, "backup", b.get(NS, "backup").unwrap().unwrap())
        .unwrap();
    match ChannelInbox::open(a.clone()) {
        Err(RuntimeError::CorruptInboxSlots { .. }) => {}
        Err(e) => panic!("expected CorruptInboxSlots, got {e}"),
        Ok(_) => panic!("expected CorruptInboxSlots, opened ok"),
    }
}

#[test]
fn interrupted_legacy_migration_finishes_on_next_open() {
    // Migration wrote the backup slot, then crashed before the
    // primary write and the legacy delete.
    let donor = SharedStore::default();
    let mut inbox = ChannelInbox::open(donor.clone()).unwrap();
    inbox.offer(key("msg-1")).unwrap();
    drop(inbox);
    let store = SharedStore::default();
    store
        .put(NS, "backup", donor.get(NS, "backup").unwrap().unwrap())
        .unwrap();
    store
        .put(NS, "dedup-ledger", legacy_record(&["msg-1"]))
        .unwrap();
    let mut reopened = ChannelInbox::open(store.clone()).unwrap();
    assert!(reopened.migrated_from_legacy());
    assert!(reopened.recovered_from_backup());
    assert_eq!(reopened.len(), 1);
    assert_eq!(
        reopened.offer(key("msg-1")).unwrap(),
        DedupVerdict::Duplicate
    );
    assert_eq!(store.get(NS, "dedup-ledger").unwrap(), None);
    assert_eq!(
        store.get(NS, "primary").unwrap(),
        store.get(NS, "backup").unwrap()
    );
}

#[test]
fn legacy_keys_missing_from_slots_fail_closed() {
    // Legacy holds a key the slots do not: finishing the
    // migration would drop dedup state, so open refuses and
    // overwrites nothing.
    let store = SharedStore::default();
    let mut inbox = ChannelInbox::open(store.clone()).unwrap();
    inbox.offer(key("msg-1")).unwrap();
    drop(inbox);
    let primary_before = store.get(NS, "primary").unwrap();
    store
        .put(NS, "dedup-ledger", legacy_record(&["msg-1", "msg-2"]))
        .unwrap();
    match ChannelInbox::open(store.clone()) {
        Err(RuntimeError::CorruptInbox(_)) => {}
        Err(e) => panic!("expected CorruptInbox, got {e}"),
        Ok(_) => panic!("expected CorruptInbox, opened ok"),
    }
    assert_eq!(store.get(NS, "primary").unwrap(), primary_before);
    assert!(store.get(NS, "dedup-ledger").unwrap().is_some());
}

#[test]
fn legacy_unsorted_record_migrates_and_canonicalises() {
    // The old decoder accepted any key order; migration keeps
    // those inboxes readable and writes canonical WCD2.
    let store = SharedStore::default();
    store
        .put(NS, "dedup-ledger", legacy_record(&["msg-2", "msg-1"]))
        .unwrap();
    let mut inbox = ChannelInbox::open(store.clone()).unwrap();
    assert!(inbox.migrated_from_legacy());
    assert_eq!(inbox.len(), 2);
    assert_eq!(inbox.offer(key("msg-1")).unwrap(), DedupVerdict::Duplicate);
    assert_eq!(inbox.offer(key("msg-3")).unwrap(), DedupVerdict::Fresh);
    drop(inbox);
    let reopened = ChannelInbox::open(store).unwrap();
    assert_eq!(reopened.len(), 3);
    assert_eq!(reopened.generation(), 2);
}

#[test]
fn corrupt_legacy_record_fails_closed_untouched() {
    let store = SharedStore::default();
    store.put(NS, "dedup-ledger", b"WCD1junk".to_vec()).unwrap();
    match ChannelInbox::open(store.clone()) {
        Err(RuntimeError::CorruptInbox(_)) => {}
        Err(e) => panic!("expected CorruptInbox, got {e}"),
        Ok(_) => panic!("expected CorruptInbox, opened ok"),
    }
    assert_eq!(
        store.get(NS, "dedup-ledger").unwrap(),
        Some(b"WCD1junk".to_vec())
    );
    assert_eq!(store.get(NS, "primary").unwrap(), None);
    assert_eq!(store.get(NS, "backup").unwrap(), None);
}

#[test]
fn generation_exhaustion_refuses_before_persisting() {
    let record = wcd2_record(u64::MAX, &[]);
    let store = SharedStore::default();
    store.put(NS, "primary", record.clone()).unwrap();
    store.put(NS, "backup", record).unwrap();
    let mut inbox = ChannelInbox::open(store).unwrap();
    assert_eq!(inbox.generation(), u64::MAX);
    match inbox.offer(key("msg-1")) {
        Err(RuntimeError::InboxGenerationExhausted) => {}
        other => panic!("expected InboxGenerationExhausted, got {other:?}"),
    }
    assert_eq!(inbox.len(), 0);
    assert!(!inbox.needs_reopen());
}

#[test]
fn concurrent_offers_dedupe_exactly_once_per_key() {
    let store = SharedStore::default();
    let inbox = Arc::new(Mutex::new(ChannelInbox::open(store.clone()).unwrap()));
    let mut handles = Vec::new();
    for _ in 0..8 {
        let inbox = inbox.clone();
        handles.push(std::thread::spawn(move || {
            let mut fresh = 0;
            for i in 0..16 {
                let verdict = inbox
                    .lock()
                    .unwrap()
                    .offer(key(&format!("msg-{i}")))
                    .unwrap();
                if verdict == DedupVerdict::Fresh {
                    fresh += 1;
                }
            }
            fresh
        }));
    }
    let total_fresh: usize = handles.into_iter().map(|h| h.join().unwrap()).sum();
    assert_eq!(total_fresh, 16);
    drop(inbox);
    let reopened = ChannelInbox::open(store).unwrap();
    assert_eq!(reopened.len(), 16);
    assert_eq!(reopened.generation(), 16);
}

#[test]
fn higher_generation_missing_older_keys_fails_closed_both_directions() {
    // Forked/rolled-back slots: the higher generation does not
    // contain every older key. Picking it would silently drop
    // dedup state, so open refuses and overwrites nothing —
    // including a legacy record sitting beside the slots.
    for (primary, backup) in [
        (
            wcd2_record(4, &["msg-a", "msg-b", "msg-c"]),
            wcd2_record(5, &["msg-a", "msg-b", "msg-d"]),
        ),
        (
            wcd2_record(5, &["msg-a", "msg-b", "msg-d"]),
            wcd2_record(4, &["msg-a", "msg-b", "msg-c"]),
        ),
    ] {
        let store = SharedStore::default();
        store.put(NS, "primary", primary.clone()).unwrap();
        store.put(NS, "backup", backup.clone()).unwrap();
        store
            .put(NS, "dedup-ledger", legacy_record(&["msg-a"]))
            .unwrap();
        match ChannelInbox::open(store.clone()) {
            Err(RuntimeError::CorruptInboxSlots { .. }) => {}
            Err(e) => panic!("expected CorruptInboxSlots, got {e}"),
            Ok(_) => panic!("expected CorruptInboxSlots, opened ok"),
        }
        assert_eq!(store.get(NS, "primary").unwrap(), Some(primary));
        assert_eq!(store.get(NS, "backup").unwrap(), Some(backup));
        assert_eq!(
            store.get(NS, "dedup-ledger").unwrap(),
            Some(legacy_record(&["msg-a"]))
        );
    }
    // Normal crash window still recovers: higher generation is a
    // superset of the older slot.
    let store = SharedStore::default();
    store
        .put(NS, "primary", wcd2_record(4, &["msg-a", "msg-b"]))
        .unwrap();
    store
        .put(NS, "backup", wcd2_record(5, &["msg-a", "msg-b", "msg-c"]))
        .unwrap();
    let mut reopened = ChannelInbox::open(store).unwrap();
    assert!(reopened.recovered_from_backup());
    assert_eq!(reopened.generation(), 5);
    assert_eq!(reopened.len(), 3);
    assert_eq!(
        reopened.offer(key("msg-c")).unwrap(),
        DedupVerdict::Duplicate
    );
}
