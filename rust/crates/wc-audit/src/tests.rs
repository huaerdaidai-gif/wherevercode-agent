use crate::*;

fn sample_log() -> AuditLog {
    let mut log = AuditLog::new();
    log.append(1_700_000_000_000, "alice", "login", "from 10.0.0.1");
    log.append(1_700_000_001_000, "alice", "arm", "raw control");
    log.append(1_700_000_002_000, "bob", "logout", "");
    log
}

#[test]
fn empty_chain_verifies() {
    let log = AuditLog::new();
    assert!(log.is_empty());
    assert_eq!(log.len(), 0);
    assert_eq!(log.head_hash(), GENESIS_PREV_HASH);
    assert_eq!(log.verify(), Ok(()));
}

#[test]
fn append_chains_prev_hash_and_hash() {
    let log = sample_log();
    assert_eq!(log.len(), 3);
    let entries = log.entries();
    assert_eq!(entries[0].prev_hash(), GENESIS_PREV_HASH);
    assert_eq!(entries[1].prev_hash(), entries[0].hash());
    assert_eq!(entries[2].prev_hash(), entries[1].hash());
    assert_eq!(log.head_hash(), entries[2].hash());
    for entry in entries {
        assert_eq!(
            entry.hash(),
            compute_entry_hash(
                entry.seq(),
                entry.at(),
                entry.actor(),
                entry.action(),
                entry.detail(),
                entry.prev_hash(),
            )
        );
    }
    assert_eq!(entries[0].actor(), "alice");
    assert_eq!(entries[1].action(), "arm");
    assert_eq!(entries[2].detail(), "");
    assert_eq!(log.verify(), Ok(()));
}

#[test]
fn seq_is_monotonic_from_zero() {
    let mut log = AuditLog::new();
    for expected in 0..5u64 {
        let entry = log.append(expected, "a", "act", "d");
        assert_eq!(entry.seq(), expected);
    }
    let seqs: Vec<u64> = log.entries().iter().map(|e| e.seq()).collect();
    assert_eq!(seqs, vec![0, 1, 2, 3, 4]);
    assert_eq!(log.verify(), Ok(()));
}

#[test]
fn tampered_detail_is_detected_at_its_seq() {
    let mut log = sample_log();
    log.entries[1].detail = "rewritten".to_string();
    assert_eq!(log.verify(), Err(1));
}

#[test]
fn tampered_actor_and_at_are_detected() {
    let mut log = sample_log();
    log.entries[0].actor = "mallory".to_string();
    assert_eq!(log.verify(), Err(0));

    let mut log = sample_log();
    log.entries[2].at += 1;
    assert_eq!(log.verify(), Err(2));
}

#[test]
fn tampered_prev_hash_and_hash_are_detected() {
    let mut log = sample_log();
    log.entries[2].prev_hash ^= 1;
    assert_eq!(log.verify(), Err(2));

    let mut log = sample_log();
    log.entries[1].hash ^= 1;
    assert_eq!(log.verify(), Err(1));
}

#[test]
fn tampered_seq_is_reported_at_expected_position() {
    let mut log = sample_log();
    log.entries[1].seq = 99;
    assert_eq!(log.verify(), Err(1));
}

#[test]
fn verify_reports_first_bad_seq() {
    let mut log = sample_log();
    log.entries[2].detail = "late edit".to_string();
    log.entries[1].detail = "early edit".to_string();
    assert_eq!(log.verify(), Err(1));
}

#[test]
fn field_boundaries_are_unambiguous() {
    let a = compute_entry_hash(0, 1, "ab", "c", "", GENESIS_PREV_HASH);
    let b = compute_entry_hash(0, 1, "a", "bc", "", GENESIS_PREV_HASH);
    assert_ne!(a, b);
}

#[test]
fn restored_entries_verify_and_catch_edits() {
    let log = sample_log();
    let restored = AuditLog::from_entries(log.entries().to_vec());
    assert_eq!(restored.verify(), Ok(()));

    let mut parts: Vec<AuditEntry> = log.entries().to_vec();
    parts[1] = AuditEntry::from_parts(
        parts[1].seq(),
        parts[1].at(),
        parts[1].actor(),
        "disarm",
        parts[1].detail(),
        parts[1].prev_hash(),
        parts[1].hash(),
    );
    assert_eq!(AuditLog::from_entries(parts).verify(), Err(1));
}

#[test]
fn checkpoint_detects_truncation_and_extension() {
    let log = sample_log();
    let (len, head) = (log.len(), log.head_hash());
    assert_eq!(log.verify_checkpoint(len, head), Ok(()));
    // Truncated prefix verifies alone but fails the checkpoint.
    let truncated = AuditLog::from_entries(log.entries()[..2].to_vec());
    assert_eq!(truncated.verify(), Ok(()));
    assert_eq!(
        truncated.verify_checkpoint(len, head),
        Err(CheckpointError::LengthMismatch {
            expected: 3,
            actual: 2
        })
    );
    // Extended chain also fails.
    let mut extended = log.clone();
    extended.append(1_700_000_003_000, "mallory", "login", "");
    assert!(matches!(
        extended.verify_checkpoint(len, head),
        Err(CheckpointError::LengthMismatch { .. })
    ));
    // Same length, wrong head.
    assert!(matches!(
        log.verify_checkpoint(len, head ^ 1),
        Err(CheckpointError::HeadMismatch { .. })
    ));
    // Broken chain reported before checkpoint mismatch.
    let mut broken = log.clone();
    broken.entries[1].detail = "edit".to_string();
    assert_eq!(
        broken.verify_checkpoint(99, 0),
        Err(CheckpointError::BrokenChain(1))
    );
}

#[test]
fn reorder_duplicate_insert_delete_are_detected() {
    let log = sample_log();
    let e = log.entries();
    // Reorder 1<->2.
    assert_eq!(
        AuditLog::from_entries(vec![e[0].clone(), e[2].clone(), e[1].clone()]).verify(),
        Err(1)
    );
    // Duplicate entry 1.
    assert_eq!(
        AuditLog::from_entries(vec![e[0].clone(), e[1].clone(), e[1].clone()]).verify(),
        Err(2)
    );
    // Delete middle entry.
    assert_eq!(
        AuditLog::from_entries(vec![e[0].clone(), e[2].clone()]).verify(),
        Err(1)
    );
    // Insert forged entry with correct seq but wrong prev_hash.
    let forged = AuditEntry::from_parts(1, 5, "mallory", "arm", "", 12345, 67890);
    assert_eq!(
        AuditLog::from_entries(vec![e[0].clone(), forged, e[1].clone(), e[2].clone()]).verify(),
        Err(1)
    );
}

#[test]
fn bytes_round_trip_preserves_chain() {
    for log in [AuditLog::new(), sample_log()] {
        let bytes = log.to_bytes();
        let back = AuditLog::from_bytes(&bytes).expect("round trip");
        assert_eq!(back, log);
        assert_eq!(back.verify(), Ok(()));
    }
    // Unicode and empty fields survive.
    let mut log = AuditLog::new();
    log.append(1, "机主", "武装", "详情✓");
    log.append(2, "", "", "");
    let back = AuditLog::from_bytes(&log.to_bytes()).expect("round trip");
    assert_eq!(back, log);
    assert_eq!(back.verify(), Ok(()));
}

#[test]
fn from_bytes_rejects_garbage() {
    let bytes = sample_log().to_bytes();
    assert_eq!(AuditLog::from_bytes(&[]), Err(DecodeError::Truncated));
    assert_eq!(AuditLog::from_bytes(b"XXXX"), Err(DecodeError::BadMagic));
    // Every strict prefix is rejected.
    for cut in 0..bytes.len() {
        assert!(AuditLog::from_bytes(&bytes[..cut]).is_err(), "cut {cut}");
    }
    // Trailing byte rejected.
    let mut extra = bytes.clone();
    extra.push(0);
    assert_eq!(
        AuditLog::from_bytes(&extra),
        Err(DecodeError::TrailingBytes)
    );
    // Corrupted count rejected, not huge allocation.
    let mut bad_count = bytes.clone();
    bad_count[4..12].copy_from_slice(&u64::MAX.to_le_bytes());
    assert_eq!(
        AuditLog::from_bytes(&bad_count),
        Err(DecodeError::Truncated)
    );
}

#[test]
fn from_bytes_rejects_invalid_utf8() {
    // Corrupt each string field of the first entry in turn with a
    // byte that can never appear in valid UTF-8; decoding must
    // fail closed with InvalidUtf8, not lossy-replace or panic.
    let bytes = sample_log().to_bytes();
    let fields: [&[u8]; 3] = [b"alice", b"login", b"from 10.0.0.1"];
    for needle in fields {
        let mut bad = bytes.clone();
        let pos = bad
            .windows(needle.len())
            .position(|w| w == needle)
            .expect("field present");
        bad[pos] = 0xFF;
        assert_eq!(
            AuditLog::from_bytes(&bad),
            Err(DecodeError::InvalidUtf8),
            "field {needle:?}"
        );
    }
    // A lone continuation byte inside a field is also rejected.
    let mut bad = bytes;
    let pos = bad.windows(5).position(|w| w == b"alice").expect("actor");
    bad[pos + 1] = 0x80;
    assert_eq!(AuditLog::from_bytes(&bad), Err(DecodeError::InvalidUtf8));
}

#[test]
fn decoded_tamper_still_caught_by_verify() {
    let mut bytes = sample_log().to_bytes();
    // Flip a byte inside first entry's actor text ("alice").
    let pos = bytes.windows(5).position(|w| w == b"alice").expect("actor");
    bytes[pos] ^= 1;
    let log = AuditLog::from_bytes(&bytes).expect("still decodes");
    assert_eq!(log.verify(), Err(0));
}
