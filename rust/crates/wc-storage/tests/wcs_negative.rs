//! Negative cases for the reserved `WCS<digit>` envelope prefix,
//! exercised through the public API only: near-miss magic is legacy
//! raw data, every other corruption shape fails closed (named key,
//! no writes), and the `WCS1` byte format / public surface stay
//! exactly as pinned. Complements the unit tests in
//! `src/migrate/tests/`; nothing here reaches into crate internals.

use wc_storage::{
    decode_envelope, encode_envelope, get_versioned, migrate_namespace,
    migrate_namespace_marking_legacy, put_versioned, rollback_namespace,
    rollback_namespace_marking_legacy, EnvelopeError, MemoryStore, MigrationError, Store,
    ENVELOPE_HEADER_LEN, ENVELOPE_MAGIC,
};

#[test]
fn envelope_constants_are_pinned() {
    assert_eq!(ENVELOPE_MAGIC, b"WCS1");
    assert_eq!(ENVELOPE_HEADER_LEN, 20);
    assert_eq!(encode_envelope(b"").len(), ENVELOPE_HEADER_LEN);
}

#[test]
fn near_miss_magic_is_bad_magic_not_an_envelope() {
    // Anything that is not exactly `WCS` + ASCII digit at offset 0
    // is not an envelope at all: no version is invented for it.
    let good_tail = &encode_envelope(b"hello")[4..];
    let mut lowercase = b"wcs1".to_vec();
    lowercase.extend_from_slice(good_tail);
    let mut shifted = b" WCS1".to_vec();
    shifted.extend_from_slice(good_tail);
    for bytes in [
        &b""[..],
        b"W",
        b"WC",
        b"WCS",
        b"WCSx....",
        b"WCS ....",
        b"WCS-1...",
        b"WCA1....",
        b"WC11....",
        &lowercase,
        &shifted,
    ] {
        assert_eq!(
            decode_envelope(bytes),
            Err(EnvelopeError::BadMagic),
            "{bytes:?}"
        );
    }
}

#[test]
fn every_unsupported_digit_is_named_even_when_truncated() {
    // Version is judged before length: a bare `WCS<digit>` of an
    // unknown version is UnsupportedVersion, never Truncated and
    // never legacy raw.
    for digit in b'0'..=b'9' {
        if digit == b'1' {
            continue;
        }
        let version = digit - b'0';
        assert_eq!(
            decode_envelope(&[b'W', b'C', b'S', digit]),
            Err(EnvelopeError::UnsupportedVersion(version))
        );
        let mut future = encode_envelope(b"hello");
        future[3] = digit;
        assert_eq!(
            decode_envelope(&future),
            Err(EnvelopeError::UnsupportedVersion(version))
        );
    }
}

#[test]
fn every_truncated_header_length_is_rejected() {
    let good = encode_envelope(b"hello");
    for len in 4..ENVELOPE_HEADER_LEN {
        assert_eq!(
            decode_envelope(&good[..len]),
            Err(EnvelopeError::Truncated),
            "header prefix of {len} bytes"
        );
    }
    for len in ENVELOPE_HEADER_LEN..good.len() {
        assert_eq!(
            decode_envelope(&good[..len]),
            Err(EnvelopeError::Truncated),
            "payload prefix of {len} bytes"
        );
    }
}

#[test]
fn declared_length_lies_are_rejected_before_checksum() {
    let good = encode_envelope(b"hello");
    let with_declared = |declared: u64| {
        let mut bytes = good.clone();
        bytes[4..12].copy_from_slice(&declared.to_le_bytes());
        bytes
    };
    // Declared longer than the buffer (including overflow-scale
    // lengths) is Truncated; declared shorter leaves TrailingBytes.
    // Neither is rescued or reclassified by the checksum field.
    for declared in [6, 1_000_000, u64::MAX] {
        assert_eq!(
            decode_envelope(&with_declared(declared)),
            Err(EnvelopeError::Truncated),
            "declared {declared}"
        );
    }
    for declared in [0, 1, 4] {
        assert_eq!(
            decode_envelope(&with_declared(declared)),
            Err(EnvelopeError::TrailingBytes),
            "declared {declared}"
        );
    }
    // A flipped checksum byte, and a flipped payload byte in an
    // otherwise empty-payload envelope's neighbour shapes.
    let mut bad_checksum = good.clone();
    bad_checksum[12] ^= 1;
    assert_eq!(
        decode_envelope(&bad_checksum),
        Err(EnvelopeError::ChecksumMismatch)
    );
    let mut empty_trailing = encode_envelope(b"");
    empty_trailing.push(0);
    assert_eq!(
        decode_envelope(&empty_trailing),
        Err(EnvelopeError::TrailingBytes)
    );
    assert_eq!(
        decode_envelope(&encode_envelope(b"")[..ENVELOPE_HEADER_LEN - 1]),
        Err(EnvelopeError::Truncated)
    );
}

/// Corrupt reserved-prefix shapes with the error each must produce.
fn corrupt_shapes() -> Vec<(&'static str, Vec<u8>, EnvelopeError)> {
    let good = encode_envelope(b"payload");
    let mut checksum = good.clone();
    let last = checksum.len() - 1;
    checksum[last] ^= 1;
    let mut trailing = good.clone();
    trailing.push(0xff);
    let mut huge = good.clone();
    huge[4..12].copy_from_slice(&u64::MAX.to_le_bytes());
    let mut future0 = good.clone();
    future0[3] = b'0';
    let mut future9 = good.clone();
    future9[3] = b'9';
    vec![
        (
            "truncated-header",
            good[..10].to_vec(),
            EnvelopeError::Truncated,
        ),
        (
            "truncated-payload",
            good[..good.len() - 1].to_vec(),
            EnvelopeError::Truncated,
        ),
        ("trailing", trailing, EnvelopeError::TrailingBytes),
        ("checksum", checksum, EnvelopeError::ChecksumMismatch),
        ("declared-huge", huge, EnvelopeError::Truncated),
        (
            "unsupported-0",
            future0,
            EnvelopeError::UnsupportedVersion(0),
        ),
        (
            "unsupported-9",
            future9,
            EnvelopeError::UnsupportedVersion(9),
        ),
    ]
}

#[test]
fn corrupt_shapes_fail_closed_everywhere_and_write_nothing() {
    for (label, corrupt, expected) in corrupt_shapes() {
        let store = MemoryStore::new();
        store.put("ns", "aaa-legacy", b"raw".to_vec()).unwrap();
        store.put("ns", "zzz-corrupt", corrupt.clone()).unwrap();

        for result in [
            migrate_namespace(&store, "ns").map(|_| ()),
            rollback_namespace(&store, "ns").map(|_| ()),
        ] {
            assert!(
                matches!(
                    result,
                    Err(MigrationError::Envelope { ref key, error })
                        if key == "zzz-corrupt" && error == expected
                ),
                "{label}: {result:?}"
            );
        }
        assert!(
            matches!(
                get_versioned(&store, "ns", "zzz-corrupt"),
                Err(MigrationError::Envelope { ref key, error })
                    if key == "zzz-corrupt" && error == expected
            ),
            "{label}"
        );
        // Two-phase: the legacy sibling sorted before the corrupt
        // key was not wrapped or unwrapped either, and the corrupt
        // bytes are byte-identical.
        assert_eq!(
            store.get("ns", "aaa-legacy").unwrap(),
            Some(b"raw".to_vec()),
            "{label}"
        );
        assert_eq!(
            store.get("ns", "zzz-corrupt").unwrap(),
            Some(corrupt),
            "{label}"
        );
    }
}

#[test]
fn near_miss_legacy_values_migrate_and_roll_back_unmarked() {
    // Near misses are ordinary legacy raw data: readable before
    // migration, wrapped losslessly without any marking, and
    // restored byte-for-byte on rollback.
    let originals: Vec<(&str, Vec<u8>)> = vec![
        ("bare", b"WCS".to_vec()),
        ("nondigit", b"WCSx-not-an-envelope".to_vec()),
        ("lowercase", b"wcs1-not-an-envelope".to_vec()),
        ("shifted", b" WCS1-not-an-envelope".to_vec()),
        ("other-magic", b"WCA1-legacy".to_vec()),
        ("nul-digit", b"WCS\x00legacy".to_vec()),
    ];
    let store = MemoryStore::new();
    for (key, value) in &originals {
        store.put("ns", key, value.clone()).unwrap();
        assert_eq!(
            get_versioned(&store, "ns", key).unwrap(),
            Some(value.clone())
        );
    }
    let report = migrate_namespace(&store, "ns").unwrap();
    assert_eq!(report.migrated, originals.len());
    assert_eq!(report.legacy_marked, 0);
    for (key, value) in &originals {
        assert_eq!(
            get_versioned(&store, "ns", key).unwrap(),
            Some(value.clone())
        );
    }
    let report = rollback_namespace(&store, "ns").unwrap();
    assert_eq!(report.rolled_back, originals.len());
    for (key, value) in &originals {
        assert_eq!(store.get("ns", key).unwrap().as_ref(), Some(value));
    }
}

#[test]
fn marked_corrupt_envelope_is_the_only_escape_hatch() {
    // A checksum-corrupt `WCS1` value fails closed unmarked; only
    // the explicit operator marking (asserting it is legacy raw)
    // migrates it, and the same marking rolls it back exactly.
    let (_, corrupt, _) = corrupt_shapes()
        .into_iter()
        .find(|(label, _, _)| *label == "checksum")
        .unwrap();
    let store = MemoryStore::new();
    store.put("ns", "conflict", corrupt.clone()).unwrap();
    assert!(migrate_namespace(&store, "ns").is_err());
    assert_eq!(store.get("ns", "conflict").unwrap(), Some(corrupt.clone()));

    let report = migrate_namespace_marking_legacy(&store, "ns", &["conflict"]).unwrap();
    assert_eq!(report.migrated, 1);
    assert_eq!(report.legacy_marked, 1);
    assert_eq!(
        get_versioned(&store, "ns", "conflict").unwrap(),
        Some(corrupt.clone())
    );
    let report = rollback_namespace_marking_legacy(&store, "ns", &["conflict"]).unwrap();
    assert_eq!(report.rolled_back, 1);
    assert_eq!(store.get("ns", "conflict").unwrap(), Some(corrupt));
}

#[test]
fn reserved_prefix_payloads_round_trip_without_double_unwrap() {
    // Payloads that themselves start with the reserved prefix (or
    // are a whole valid envelope) are data once enveloped: one
    // decode / one rollback returns them exactly, never unwraps
    // a second layer.
    let inner = encode_envelope(b"inner");
    for payload in [
        b"WCS1-legacy-looking".to_vec(),
        b"WCS9-from-the-future".to_vec(),
        inner.clone(),
    ] {
        assert_eq!(
            decode_envelope(&encode_envelope(&payload)).unwrap(),
            payload
        );
        let store = MemoryStore::new();
        put_versioned(&store, "ns", "k", &payload).unwrap();
        assert_eq!(
            get_versioned(&store, "ns", "k").unwrap(),
            Some(payload.clone())
        );
        assert_eq!(rollback_namespace(&store, "ns").unwrap().rolled_back, 1);
        assert_eq!(store.get("ns", "k").unwrap(), Some(payload));
    }
}
