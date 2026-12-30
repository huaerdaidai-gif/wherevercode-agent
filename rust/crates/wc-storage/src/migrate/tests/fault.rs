use super::super::*;
use crate::{MemoryStore, StorageError, Store};

/// Fault-injecting wrapper: fails the Nth `put` (1-based), or
/// corrupts read-backs of one key after the first write, to
/// prove interruption resume and read-back verification.
struct FaultStore {
    inner: MemoryStore,
    puts: std::cell::Cell<usize>,
    fail_put_at: std::cell::Cell<Option<usize>>,
    corrupt_read_key: std::cell::Cell<Option<&'static str>>,
}

impl FaultStore {
    fn new() -> Self {
        Self {
            inner: MemoryStore::new(),
            puts: std::cell::Cell::new(0),
            fail_put_at: std::cell::Cell::new(None),
            corrupt_read_key: std::cell::Cell::new(None),
        }
    }
}

impl Store for FaultStore {
    fn get(&self, namespace: &str, key: &str) -> Result<Option<Vec<u8>>, StorageError> {
        let value = self.inner.get(namespace, key)?;
        if self.puts.get() > 0 && self.corrupt_read_key.get() == Some(key) {
            return Ok(value.map(|mut bytes| {
                bytes.push(0);
                bytes
            }));
        }
        Ok(value)
    }

    fn put(&self, namespace: &str, key: &str, value: Vec<u8>) -> Result<(), StorageError> {
        let attempt = self.puts.get() + 1;
        self.puts.set(attempt);
        if self.fail_put_at.get() == Some(attempt) {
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

#[test]
fn interrupted_migration_resumes_without_double_wrap() {
    let store = FaultStore::new();
    let originals: Vec<(&str, Vec<u8>)> = vec![
        ("a", b"alpha".to_vec()),
        ("b", b"WCS7legacy-conflict".to_vec()),
        ("c", Vec::new()),
    ];
    for (key, value) in &originals {
        store.inner.put("ns", key, value.clone()).unwrap();
    }
    // Second write fails: the namespace is left mixed, but every
    // value still reads correctly through get_versioned (the
    // not-yet-migrated conflict value is the marked raw bytes,
    // read here via the raw store because get_versioned fails
    // closed on reserved-prefix raw data by design).
    store.fail_put_at.set(Some(2));
    assert!(matches!(
        migrate_namespace_marking_legacy(&store, "ns", &["b"]),
        Err(MigrationError::Storage(_))
    ));
    assert_eq!(
        get_versioned(&store, "ns", "a").unwrap(),
        Some(b"alpha".to_vec())
    );
    assert_eq!(
        store.inner.get("ns", "b").unwrap(),
        Some(b"WCS7legacy-conflict".to_vec())
    );
    // Resume with the same marking finishes the rest; nothing is
    // wrapped twice and rollback restores the exact originals.
    store.fail_put_at.set(None);
    let report = migrate_namespace_marking_legacy(&store, "ns", &["b"]).unwrap();
    assert_eq!(report.migrated, 2);
    assert_eq!(report.already_enveloped, 1);
    for (key, value) in &originals {
        assert_eq!(
            get_versioned(&store, "ns", key).unwrap(),
            Some(value.clone())
        );
    }
    let report = rollback_namespace_marking_legacy(&store, "ns", &["b"]).unwrap();
    assert_eq!(report.rolled_back, 3);
    for (key, value) in &originals {
        assert_eq!(store.inner.get("ns", key).unwrap().as_ref(), Some(value));
    }
}

#[test]
fn interrupted_rollback_resumes_byte_exact() {
    let store = FaultStore::new();
    let originals: Vec<(&str, Vec<u8>)> = vec![
        ("a", b"alpha".to_vec()),
        ("b", vec![0, 0xff, 1]),
        ("c", b"gamma".to_vec()),
    ];
    for (key, value) in &originals {
        store.inner.put("ns", key, value.clone()).unwrap();
    }
    migrate_namespace(&store, "ns").unwrap();
    // Fail the second rollback write (puts already counted the
    // three migration writes).
    store.fail_put_at.set(Some(store.puts.get() + 2));
    assert!(rollback_namespace(&store, "ns").is_err());
    // Mixed state still reads every original payload.
    for (key, value) in &originals {
        assert_eq!(
            get_versioned(&store, "ns", key).unwrap(),
            Some(value.clone())
        );
    }
    store.fail_put_at.set(None);
    let report = rollback_namespace(&store, "ns").unwrap();
    assert_eq!(report.rolled_back, 2);
    assert_eq!(report.already_legacy, 1);
    for (key, value) in &originals {
        assert_eq!(store.inner.get("ns", key).unwrap().as_ref(), Some(value));
    }
    assert_eq!(rollback_namespace(&store, "ns").unwrap().rolled_back, 0);
}

#[test]
fn read_back_mismatch_is_reported_and_resumable() {
    let store = FaultStore::new();
    store.inner.put("ns", "k", b"raw".to_vec()).unwrap();
    store.corrupt_read_key.set(Some("k"));
    assert!(matches!(
        migrate_namespace(&store, "ns"),
        Err(MigrationError::VerifyMismatch { ref key }) if key == "k"
    ));
    // The envelope itself landed; once reads are honest again a
    // re-run sees it as already enveloped and changes nothing.
    store.corrupt_read_key.set(None);
    let report = migrate_namespace(&store, "ns").unwrap();
    assert_eq!(report.migrated, 0);
    assert_eq!(report.already_enveloped, 1);
    assert_eq!(
        get_versioned(&store, "ns", "k").unwrap(),
        Some(b"raw".to_vec())
    );
}
