//! Runtime data-migration compatibility across crates.
//!
//! The frozen `WCA1` audit bytes (the compat-golden contract) start
//! life as a legacy raw value in `wc-storage`, exactly as an old
//! build would have written them. Migrating the namespace to the
//! versioned envelope, reopening the store from disk, and rolling
//! back must all preserve those bytes exactly, and the audit chain
//! must verify at every stage: migration is lossless or it does
//! not ship.

use std::path::PathBuf;
use std::time::{SystemTime, UNIX_EPOCH};

use wc_audit::AuditLog;
use wc_storage::{
    get_versioned, migrate_namespace, migrate_namespace_marking_legacy, put_versioned,
    rollback_namespace, rollback_namespace_marking_legacy, FileStore, Store,
};

struct TempDir(PathBuf);

impl TempDir {
    fn new(tag: &str) -> Self {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let dir = std::env::temp_dir().join(format!(
            "wc-integration-{tag}-{}-{nanos}",
            std::process::id()
        ));
        std::fs::create_dir_all(&dir).expect("create temp dir");
        Self(dir)
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

/// The golden audit log pinned in `crates/wc-audit/tests/golden.rs`.
fn golden_log() -> AuditLog {
    let mut log = AuditLog::new();
    log.append(1_700_000_000_000, "muse", "claim", "task-1");
    log.append(1_700_000_001_000, "chatgpt", "verdict", "approve");
    log
}

#[test]
fn legacy_audit_bytes_migrate_reopen_and_roll_back_losslessly() {
    let dir = TempDir::new("migration");
    let golden = golden_log();
    let legacy_bytes = golden.to_bytes();
    assert!(legacy_bytes.starts_with(b"WCA1"));

    {
        // An old build writes raw, unversioned values.
        let store = FileStore::new(&dir.0).expect("open store");
        store
            .put("audit", "hand.log", legacy_bytes.clone())
            .expect("write legacy audit bytes");
        store
            .put("audit", "empty", Vec::new())
            .expect("write legacy empty value");
        // New data already lands enveloped; migration must skip it.
        put_versioned(&store, "audit", "note", b"written by new build")
            .expect("write enveloped value");

        // Mixed namespace is readable before migration runs.
        assert_eq!(
            get_versioned(&store, "audit", "hand.log").unwrap(),
            Some(legacy_bytes.clone())
        );

        let report = migrate_namespace(&store, "audit").expect("migrate namespace");
        assert_eq!(report.scanned, 3);
        assert_eq!(report.migrated, 2);
        assert_eq!(report.already_enveloped, 1);
    }

    {
        // A restarted process reopens the migrated directory: the
        // audit payload unwraps to the exact golden bytes and the
        // chain still verifies against its checkpoint.
        let store = FileStore::new(&dir.0).expect("reopen store");
        let bytes = get_versioned(&store, "audit", "hand.log")
            .expect("read migrated audit bytes")
            .expect("audit value present");
        assert_eq!(bytes, legacy_bytes);
        let log = AuditLog::from_bytes(&bytes).expect("decode migrated audit log");
        assert_eq!(log, golden);
        assert_eq!(log.verify(), Ok(()));
        assert_eq!(log.verify_checkpoint(2, 0xaa73_f6f7_08d8_f0e6), Ok(()));

        // Re-running migration after restart is a no-op.
        let again = migrate_namespace(&store, "audit").expect("re-migrate");
        assert_eq!(again.migrated, 0);
        assert_eq!(again.already_enveloped, 3);

        // Rollback restores the legacy raw bytes byte-for-byte, so
        // an old build could read the directory again.
        let rollback = rollback_namespace(&store, "audit").expect("roll back namespace");
        assert_eq!(rollback.rolled_back, 3);
        assert_eq!(rollback.already_legacy, 0);
        assert_eq!(
            store.get("audit", "hand.log").unwrap(),
            Some(legacy_bytes.clone())
        );
        assert_eq!(store.get("audit", "empty").unwrap(), Some(Vec::new()));
        assert_eq!(
            store.get("audit", "note").unwrap(),
            Some(b"written by new build".to_vec())
        );
        let log = AuditLog::from_bytes(&legacy_bytes).expect("decode rolled-back log");
        assert_eq!(log.verify(), Ok(()));
    }
}

#[test]
fn marked_conflict_and_unmarked_fail_closed_survive_reopen() {
    let dir = TempDir::new("migration-marked");
    // Historical raw bytes colliding with the reserved WCS<digit>
    // prefix, a plain raw value, and an already-enveloped value:
    // the full mixed namespace, on disk.
    let conflict = b"WCS7\x00\xffhistorical-raw".to_vec();
    {
        let store = FileStore::new(&dir.0).expect("open store");
        store
            .put("audit", "conflict", conflict.clone())
            .expect("write conflict raw");
        store
            .put("audit", "plain", b"raw".to_vec())
            .expect("write plain raw");
        put_versioned(&store, "audit", "already", b"new-format").expect("write enveloped value");

        // Unmarked, the conflict fails closed before any write.
        assert!(migrate_namespace(&store, "audit").is_err());
        assert_eq!(
            store.get("audit", "conflict").unwrap(),
            Some(conflict.clone())
        );
        assert_eq!(store.get("audit", "plain").unwrap(), Some(b"raw".to_vec()));

        // Explicitly marked, it migrates byte-for-byte.
        let report = migrate_namespace_marking_legacy(&store, "audit", &["conflict"])
            .expect("marked migration");
        assert_eq!(report.scanned, 3);
        assert_eq!(report.migrated, 2);
        assert_eq!(report.already_enveloped, 1);
        assert_eq!(report.legacy_marked, 1);
    }
    {
        // After reopen the conflict payload is exact, re-running
        // with the same marking is a no-op, and marked rollback
        // restores the historical raw bytes byte-for-byte.
        let store = FileStore::new(&dir.0).expect("reopen store");
        assert_eq!(
            get_versioned(&store, "audit", "conflict").unwrap(),
            Some(conflict.clone())
        );
        let again = migrate_namespace_marking_legacy(&store, "audit", &["conflict"])
            .expect("re-migrate marked");
        assert_eq!(again.migrated, 0);
        assert_eq!(again.already_enveloped, 3);

        let rollback = rollback_namespace_marking_legacy(&store, "audit", &["conflict"])
            .expect("marked rollback");
        assert_eq!(rollback.rolled_back, 3);
        assert_eq!(rollback.already_legacy, 0);
        assert_eq!(
            store.get("audit", "conflict").unwrap(),
            Some(conflict.clone())
        );
        assert_eq!(store.get("audit", "plain").unwrap(), Some(b"raw".to_vec()));
        assert_eq!(
            store.get("audit", "already").unwrap(),
            Some(b"new-format".to_vec())
        );
        let again = rollback_namespace_marking_legacy(&store, "audit", &["conflict"])
            .expect("re-rollback marked");
        assert_eq!(again.rolled_back, 0);
        assert_eq!(again.already_legacy, 3);
    }
}
