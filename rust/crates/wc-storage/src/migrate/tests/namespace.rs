use std::fs;

use super::super::*;
use super::temp_dir;
use crate::{FileStore, MemoryStore, Store};

#[test]
fn migrate_mixed_namespace_is_lossless_and_idempotent() {
    let store = MemoryStore::new();
    store.put("ns", "empty", Vec::new()).unwrap();
    store.put("ns", "binary", vec![0, 0xff, 0xfe, 1]).unwrap();
    store
        .put("ns", "nested-magic", b"prefix WCS1 inside".to_vec())
        .unwrap();
    put_versioned(&store, "ns", "already", b"new-format").unwrap();

    let report = migrate_namespace(&store, "ns").unwrap();
    assert_eq!(
        report,
        MigrationReport {
            scanned: 4,
            migrated: 3,
            already_enveloped: 1,
            legacy_marked: 0
        }
    );
    // Every value reads back as its original payload.
    assert_eq!(get_versioned(&store, "ns", "empty").unwrap(), Some(vec![]));
    assert_eq!(
        get_versioned(&store, "ns", "binary").unwrap(),
        Some(vec![0, 0xff, 0xfe, 1])
    );
    assert_eq!(
        get_versioned(&store, "ns", "nested-magic").unwrap(),
        Some(b"prefix WCS1 inside".to_vec())
    );
    assert_eq!(
        get_versioned(&store, "ns", "already").unwrap(),
        Some(b"new-format".to_vec())
    );
    assert_eq!(get_versioned(&store, "ns", "absent").unwrap(), None);

    // Second run migrates nothing and changes no bytes.
    let before: Vec<_> = store
        .list_keys("ns")
        .unwrap()
        .iter()
        .map(|k| store.get("ns", k).unwrap())
        .collect();
    let again = migrate_namespace(&store, "ns").unwrap();
    assert_eq!(
        again,
        MigrationReport {
            scanned: 4,
            migrated: 0,
            already_enveloped: 4,
            legacy_marked: 0
        }
    );
    let after: Vec<_> = store
        .list_keys("ns")
        .unwrap()
        .iter()
        .map(|k| store.get("ns", k).unwrap())
        .collect();
    assert_eq!(before, after);
}

#[test]
fn rollback_restores_exact_legacy_bytes() {
    let store = MemoryStore::new();
    let originals: Vec<(&str, Vec<u8>)> = vec![
        ("a", b"hello".to_vec()),
        ("b", Vec::new()),
        ("c", vec![0, 1, 2, 0xff]),
    ];
    for (key, value) in &originals {
        store.put("ns", key, value.clone()).unwrap();
    }
    migrate_namespace(&store, "ns").unwrap();
    let report = rollback_namespace(&store, "ns").unwrap();
    assert_eq!(
        report,
        RollbackReport {
            scanned: 3,
            rolled_back: 3,
            already_legacy: 0,
            legacy_marked: 0
        }
    );
    for (key, value) in &originals {
        assert_eq!(store.get("ns", key).unwrap().as_ref(), Some(value));
    }
    // Rollback is idempotent too.
    let again = rollback_namespace(&store, "ns").unwrap();
    assert_eq!(
        again,
        RollbackReport {
            scanned: 3,
            rolled_back: 0,
            already_legacy: 3,
            legacy_marked: 0
        }
    );
}

#[test]
fn corrupt_envelope_aborts_before_any_write() {
    let store = MemoryStore::new();
    store.put("ns", "aaa-legacy", b"raw".to_vec()).unwrap();
    let mut corrupt = encode_envelope(b"payload");
    let last = corrupt.len() - 1;
    corrupt[last] ^= 1;
    store.put("ns", "zzz-corrupt", corrupt.clone()).unwrap();

    let err = migrate_namespace(&store, "ns").unwrap_err();
    assert!(matches!(
        err,
        MigrationError::Envelope {
            ref key,
            error: EnvelopeError::ChecksumMismatch
        } if key == "zzz-corrupt"
    ));
    // Two-phase: the legacy value sorted before the corrupt one
    // was not wrapped either.
    assert_eq!(
        store.get("ns", "aaa-legacy").unwrap(),
        Some(b"raw".to_vec())
    );
    assert_eq!(store.get("ns", "zzz-corrupt").unwrap(), Some(corrupt));
    // Rollback fails closed the same way.
    assert!(rollback_namespace(&store, "ns").is_err());
    // And a versioned read names the corruption instead of
    // returning the raw envelope bytes as if they were data.
    assert!(matches!(
        get_versioned(&store, "ns", "zzz-corrupt"),
        Err(MigrationError::Envelope { .. })
    ));
}

#[test]
fn reserved_prefix_legacy_value_fails_closed_unmarked() {
    let store = MemoryStore::new();
    // Raw legacy bytes that collide with the reserved prefix are
    // never guessed at: unmarked, migration fails closed and
    // writes nothing.
    store
        .put("ns", "k", b"WCS1-not-really-an-envelope".to_vec())
        .unwrap();
    assert!(migrate_namespace(&store, "ns").is_err());
    assert!(rollback_namespace(&store, "ns").is_err());
    assert_eq!(
        store.get("ns", "k").unwrap(),
        Some(b"WCS1-not-really-an-envelope".to_vec())
    );
}

#[test]
fn marked_reserved_prefix_legacy_values_migrate_and_roll_back_losslessly() {
    let store = MemoryStore::new();
    // Mixed namespace: plain raw, a valid envelope, and legacy
    // raw values colliding with WCS1 and other WCS<digit>
    // prefixes.
    store.put("ns", "plain", b"raw".to_vec()).unwrap();
    put_versioned(&store, "ns", "already", b"new-format").unwrap();
    let conflicts: Vec<(&str, Vec<u8>)> = vec![
        ("wcs1", b"WCS1-not-really-an-envelope".to_vec()),
        ("wcs2", b"WCS2legacy".to_vec()),
        ("wcs7", b"WCS7\x00\xffbinary".to_vec()),
    ];
    for (key, value) in &conflicts {
        store.put("ns", key, value.clone()).unwrap();
    }
    let marked = ["wcs1", "wcs2", "wcs7"];

    // Unmarked migration aborts before any write.
    assert!(migrate_namespace(&store, "ns").is_err());
    assert_eq!(store.get("ns", "plain").unwrap(), Some(b"raw".to_vec()));

    // Marked migration wraps the conflict values byte-for-byte.
    let report = migrate_namespace_marking_legacy(&store, "ns", &marked).unwrap();
    assert_eq!(
        report,
        MigrationReport {
            scanned: 5,
            migrated: 4,
            already_enveloped: 1,
            legacy_marked: 3
        }
    );
    for (key, value) in &conflicts {
        assert_eq!(
            get_versioned(&store, "ns", key).unwrap(),
            Some(value.clone())
        );
    }
    assert_eq!(
        get_versioned(&store, "ns", "plain").unwrap(),
        Some(b"raw".to_vec())
    );
    assert_eq!(
        get_versioned(&store, "ns", "already").unwrap(),
        Some(b"new-format".to_vec())
    );

    // Re-running with the same marking (interruption resume)
    // double-wraps nothing and changes no bytes.
    let snapshot: Vec<_> = store
        .list_keys("ns")
        .unwrap()
        .iter()
        .map(|k| store.get("ns", k).unwrap())
        .collect();
    let again = migrate_namespace_marking_legacy(&store, "ns", &marked).unwrap();
    assert_eq!(again.migrated, 0);
    assert_eq!(again.already_enveloped, 5);
    let after: Vec<_> = store
        .list_keys("ns")
        .unwrap()
        .iter()
        .map(|k| store.get("ns", k).unwrap())
        .collect();
    assert_eq!(snapshot, after);

    // Rollback with the same marking restores every original
    // byte, conflict values included, and is idempotent.
    let report = rollback_namespace_marking_legacy(&store, "ns", &marked).unwrap();
    assert_eq!(
        report,
        RollbackReport {
            scanned: 5,
            rolled_back: 5,
            already_legacy: 0,
            legacy_marked: 3
        }
    );
    for (key, value) in &conflicts {
        assert_eq!(store.get("ns", key).unwrap().as_ref(), Some(value));
    }
    assert_eq!(store.get("ns", "plain").unwrap(), Some(b"raw".to_vec()));
    assert_eq!(
        store.get("ns", "already").unwrap(),
        Some(b"new-format".to_vec())
    );
    let again = rollback_namespace_marking_legacy(&store, "ns", &marked).unwrap();
    assert_eq!(again.rolled_back, 0);
    assert_eq!(again.already_legacy, 5);
}

#[test]
fn marking_other_keys_does_not_swallow_corrupt_or_unknown_envelopes() {
    let store = MemoryStore::new();
    store.put("ns", "conflict", b"WCS3legacy".to_vec()).unwrap();
    let mut corrupt = encode_envelope(b"payload");
    let last = corrupt.len() - 1;
    corrupt[last] ^= 1;
    store.put("ns", "corrupt", corrupt).unwrap();
    // Marking the genuine conflict key does not excuse the
    // unmarked corrupt envelope.
    assert!(matches!(
        migrate_namespace_marking_legacy(&store, "ns", &["conflict"]),
        Err(MigrationError::Envelope {
            ref key,
            error: EnvelopeError::ChecksumMismatch
        }) if key == "corrupt"
    ));
    assert_eq!(
        store.get("ns", "conflict").unwrap(),
        Some(b"WCS3legacy".to_vec())
    );

    let store = MemoryStore::new();
    store.put("ns", "conflict", b"WCS3legacy".to_vec()).unwrap();
    let mut future = encode_envelope(b"from-the-future");
    future[3] = b'9';
    store.put("ns", "future", future).unwrap();
    assert!(matches!(
        migrate_namespace_marking_legacy(&store, "ns", &["conflict"]),
        Err(MigrationError::Envelope {
            error: EnvelopeError::UnsupportedVersion(9),
            ..
        })
    ));
    assert!(rollback_namespace_marking_legacy(&store, "ns", &["conflict"]).is_err());
}

#[test]
fn unsupported_version_is_not_migrated_or_rolled_back() {
    let store = MemoryStore::new();
    let mut future = encode_envelope(b"from-the-future");
    future[3] = b'9';
    store.put("ns", "k", future.clone()).unwrap();
    assert!(matches!(
        migrate_namespace(&store, "ns"),
        Err(MigrationError::Envelope {
            error: EnvelopeError::UnsupportedVersion(9),
            ..
        })
    ));
    assert!(rollback_namespace(&store, "ns").is_err());
    assert_eq!(store.get("ns", "k").unwrap(), Some(future));
}

#[test]
fn file_store_migration_survives_reopen() {
    let dir = temp_dir(1);
    {
        let store = FileStore::new(&dir).unwrap();
        store
            .put("audit", "log", b"WCA1-legacy-bytes".to_vec())
            .unwrap();
        store.put("audit", "empty", Vec::new()).unwrap();
        assert_eq!(migrate_namespace(&store, "audit").unwrap().migrated, 2);
    }
    {
        // A fresh process opening the same directory reads the
        // migrated values and can still roll them back.
        let store = FileStore::new(&dir).unwrap();
        assert_eq!(
            get_versioned(&store, "audit", "log").unwrap(),
            Some(b"WCA1-legacy-bytes".to_vec())
        );
        assert_eq!(rollback_namespace(&store, "audit").unwrap().rolled_back, 2);
        assert_eq!(
            store.get("audit", "log").unwrap(),
            Some(b"WCA1-legacy-bytes".to_vec())
        );
    }
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn empty_namespace_and_invalid_names() {
    let store = MemoryStore::new();
    assert_eq!(
        migrate_namespace(&store, "nothing-here").unwrap(),
        MigrationReport::default()
    );
    assert_eq!(
        rollback_namespace(&store, "nothing-here").unwrap(),
        RollbackReport::default()
    );
    assert!(matches!(
        migrate_namespace(&store, ""),
        Err(MigrationError::Storage(_))
    ));
    assert!(matches!(
        get_versioned(&store, "ns", "a/b"),
        Err(MigrationError::Storage(_))
    ));
    assert!(matches!(
        put_versioned(&store, "ns", "", b"x"),
        Err(MigrationError::Storage(_))
    ));
}

#[test]
fn absent_marked_key_is_ignored_but_a_typo_still_fails_closed() {
    // Marking a key that does not exist is a no-op, counted as
    // zero marked keys present.
    let store = MemoryStore::new();
    store.put("ns", "plain", b"raw".to_vec()).unwrap();
    let report = migrate_namespace_marking_legacy(&store, "ns", &["absent"]).unwrap();
    assert_eq!(report.legacy_marked, 0);
    assert_eq!(report.migrated, 1);

    // A typo in the marking does not excuse the real conflict:
    // it stays unmarked, migration fails closed, nothing writes.
    let store = MemoryStore::new();
    store.put("ns", "conflict", b"WCS1legacy".to_vec()).unwrap();
    assert!(migrate_namespace_marking_legacy(&store, "ns", &["conflcit"]).is_err());
    assert_eq!(
        store.get("ns", "conflict").unwrap(),
        Some(b"WCS1legacy".to_vec())
    );
}
