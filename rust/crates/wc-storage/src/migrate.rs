//! Versioned value envelope plus lossless migration and rollback.
//!
//! Historically every value in a [`Store`] is raw, unversioned bytes:
//! nothing on disk says which format a value is in, and a corrupted
//! value is indistinguishable from a valid one. The envelope defined
//! here is the migration target that fixes both without changing the
//! raw [`Store`] semantics (existing readers keep working, and
//! rollback is a byte-exact unwrap):
//!
//! ```text
//! offset  size  field
//! 0       4     magic "WCS1" (the trailing digit is the version)
//! 4       8     payload length, u64 little-endian
//! 12      8     FNV-1a 64-bit checksum of bytes [0, 12) + payload,
//!               u64 little-endian
//! 20      N     payload, byte-for-byte the legacy raw value
//! ```
//!
//! FNV-1a is the same zero-dependency checksum `wc-audit` uses for
//! its hash chain. It detects accidental corruption; it is not
//! cryptographic and does not stop an attacker who can rewrite
//! values and recompute checksums.
//!
//! Reserved prefix: a stored value beginning with `WCS` followed by
//! an ASCII digit is treated as an envelope, never guessed to be
//! legacy raw data, so a corrupt or unknown-version envelope fails
//! closed instead of being swallowed as raw bytes. The historical
//! [`Store`] accepted arbitrary raw bytes, though, so a genuine
//! legacy value can collide with the prefix (`WCS1...`, `WCS7...`).
//! Those values migrate losslessly through the explicit marking
//! path: [`migrate_namespace`] first fails closed and names the
//! conflicting key in [`MigrationError::Envelope`]; the operator
//! verifies out of band that the value really is legacy raw (not a
//! damaged envelope) and re-runs
//! [`migrate_namespace_marking_legacy`] naming that key. A marked
//! key whose bytes do not strictly decode as an envelope is wrapped
//! byte-for-byte as legacy raw; a marked key that already strictly
//! decodes is treated as already migrated, which keeps re-runs
//! after an interruption idempotent (a legacy value byte-identical
//! to a valid envelope is indistinguishable from one and is already
//! enveloped semantically). [`rollback_namespace_marking_legacy`]
//! takes the same key list: marked keys still holding raw bytes are
//! left untouched, marked keys holding a valid envelope are
//! unwrapped back to the exact conflicting raw bytes. Marking is an
//! operator assertion recorded by the caller, never inferred from
//! a decode failure: unmarked corrupt or unknown-version envelopes
//! still abort the whole operation before any write. Every other
//! legacy value migrates and rolls back losslessly, including empty
//! and binary payloads and payloads that contain `WCS1` later on.
//!
//! Migration is two-phase and resumable: [`migrate_namespace`] first
//! scans and validates the whole namespace (any corrupt or
//! unsupported envelope aborts before a single write), then wraps
//! each legacy value and reads it back to verify the stored bytes.
//! A crash or IO error mid-write leaves a mixed namespace that
//! [`get_versioned`] still reads correctly, and re-running the
//! migration finishes the rest; already-enveloped values are
//! skipped, so a second run is a no-op. [`rollback_namespace`] is
//! the exact inverse. Neither is transactional against concurrent
//! writers: quiesce the namespace first.

use std::fmt;

use crate::{StorageError, Store};

/// Envelope magic; the trailing digit is the envelope version.
pub const ENVELOPE_MAGIC: &[u8; 4] = b"WCS1";
/// Bytes of envelope overhead in front of every payload.
pub const ENVELOPE_HEADER_LEN: usize = 20;

const FNV1A64_OFFSET_BASIS: u64 = 0xcbf2_9ce4_8422_2325;
const FNV1A64_PRIME: u64 = 0x0000_0100_0000_01b3;

fn checksum(header_prefix: &[u8], payload: &[u8]) -> u64 {
    let mut hash = FNV1A64_OFFSET_BASIS;
    for byte in header_prefix.iter().chain(payload.iter()) {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(FNV1A64_PRIME);
    }
    hash
}

/// Wrap a raw payload in a version-1 envelope. The payload is stored
/// byte-for-byte; [`decode_envelope`] returns it unchanged.
pub fn encode_envelope(payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(ENVELOPE_HEADER_LEN + payload.len());
    out.extend_from_slice(ENVELOPE_MAGIC);
    out.extend_from_slice(&(payload.len() as u64).to_le_bytes());
    let sum = checksum(&out, payload);
    out.extend_from_slice(&sum.to_le_bytes());
    out.extend_from_slice(payload);
    out
}

/// Why [`decode_envelope`] rejected its input.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EnvelopeError {
    /// Not a `WCS<digit>` envelope at all.
    BadMagic,
    /// A `WCS<digit>` envelope of a version this build cannot read.
    /// The payload is left untouched; a newer build must read it.
    UnsupportedVersion(u8),
    /// Header or payload ends before the declared length.
    Truncated,
    /// Extra bytes after the declared payload.
    TrailingBytes,
    /// Payload (or header) does not match the stored checksum.
    ChecksumMismatch,
}

impl fmt::Display for EnvelopeError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::BadMagic => f.write_str("bad storage envelope magic"),
            Self::UnsupportedVersion(v) => {
                write!(f, "unsupported storage envelope version: {v}")
            }
            Self::Truncated => f.write_str("truncated storage envelope"),
            Self::TrailingBytes => f.write_str("trailing bytes after storage envelope"),
            Self::ChecksumMismatch => f.write_str("storage envelope checksum mismatch"),
        }
    }
}

impl std::error::Error for EnvelopeError {}

/// Whether a stored value claims to be an envelope (reserved
/// prefix), regardless of whether it then validates.
fn has_reserved_prefix(bytes: &[u8]) -> bool {
    bytes.len() >= 4 && &bytes[..3] == b"WCS" && bytes[3].is_ascii_digit()
}

/// Strictly decode a version-1 envelope, returning the payload.
/// Bad magic, an unsupported version, truncation, trailing bytes
/// and checksum mismatch are all rejected; nothing is guessed.
pub fn decode_envelope(bytes: &[u8]) -> Result<&[u8], EnvelopeError> {
    if !has_reserved_prefix(bytes) {
        return Err(EnvelopeError::BadMagic);
    }
    if bytes[3] != b'1' {
        return Err(EnvelopeError::UnsupportedVersion(bytes[3] - b'0'));
    }
    if bytes.len() < ENVELOPE_HEADER_LEN {
        return Err(EnvelopeError::Truncated);
    }
    let declared = u64::from_le_bytes(
        bytes[4..12]
            .try_into()
            .expect("8-byte length field in a 20-byte header"),
    );
    let declared = usize::try_from(declared).map_err(|_| EnvelopeError::Truncated)?;
    let total = ENVELOPE_HEADER_LEN
        .checked_add(declared)
        .ok_or(EnvelopeError::Truncated)?;
    if bytes.len() < total {
        return Err(EnvelopeError::Truncated);
    }
    if bytes.len() > total {
        return Err(EnvelopeError::TrailingBytes);
    }
    let stored = u64::from_le_bytes(
        bytes[12..20]
            .try_into()
            .expect("8-byte checksum field in a 20-byte header"),
    );
    let payload = &bytes[ENVELOPE_HEADER_LEN..];
    if checksum(&bytes[..12], payload) != stored {
        return Err(EnvelopeError::ChecksumMismatch);
    }
    Ok(payload)
}

/// Why a migration, rollback or versioned read/write failed.
#[derive(Debug)]
pub enum MigrationError {
    /// The underlying [`Store`] rejected or failed the operation.
    Storage(StorageError),
    /// A value with the reserved envelope prefix did not validate.
    /// Migration and rollback abort on this before writing anything.
    Envelope { key: String, error: EnvelopeError },
    /// A value read back after writing differs from what was
    /// written. The namespace is left mixed but readable; re-running
    /// the same operation resumes it.
    VerifyMismatch { key: String },
}

impl fmt::Display for MigrationError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Storage(e) => write!(f, "storage error during migration: {e}"),
            Self::Envelope { key, error } => {
                write!(f, "invalid envelope at key {key:?}: {error}")
            }
            Self::VerifyMismatch { key } => {
                write!(f, "read-back verification failed at key {key:?}")
            }
        }
    }
}

impl std::error::Error for MigrationError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Storage(e) => Some(e),
            Self::Envelope { error, .. } => Some(error),
            Self::VerifyMismatch { .. } => None,
        }
    }
}

impl From<StorageError> for MigrationError {
    fn from(error: StorageError) -> Self {
        Self::Storage(error)
    }
}

/// Outcome of [`migrate_namespace`].
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct MigrationReport {
    /// Values present in the namespace when it was scanned.
    pub scanned: usize,
    /// Legacy values wrapped in an envelope by this run.
    pub migrated: usize,
    /// Values that were already enveloped and left untouched.
    pub already_enveloped: usize,
    /// Marked legacy keys present in the namespace (see
    /// [`migrate_namespace_marking_legacy`]).
    pub legacy_marked: usize,
}

/// Outcome of [`rollback_namespace`].
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct RollbackReport {
    /// Values present in the namespace when it was scanned.
    pub scanned: usize,
    /// Enveloped values unwrapped back to raw legacy bytes.
    pub rolled_back: usize,
    /// Values that were already legacy raw and left untouched.
    pub already_legacy: usize,
    /// Marked legacy keys present in the namespace (see
    /// [`rollback_namespace_marking_legacy`]).
    pub legacy_marked: usize,
}

/// Read one value through the envelope: an enveloped value yields
/// its payload, a legacy raw value yields itself, and a corrupt or
/// unsupported envelope is an error rather than silent raw bytes.
/// This is what makes a half-migrated namespace readable.
pub fn get_versioned<S: Store>(
    store: &S,
    namespace: &str,
    key: &str,
) -> Result<Option<Vec<u8>>, MigrationError> {
    let Some(bytes) = store.get(namespace, key)? else {
        return Ok(None);
    };
    if has_reserved_prefix(&bytes) {
        let payload = decode_envelope(&bytes).map_err(|error| MigrationError::Envelope {
            key: key.to_string(),
            error,
        })?;
        Ok(Some(payload.to_vec()))
    } else {
        Ok(Some(bytes))
    }
}

/// Write one value already wrapped in a version-1 envelope, so new
/// data never lands in the legacy raw format.
pub fn put_versioned<S: Store>(
    store: &S,
    namespace: &str,
    key: &str,
    payload: &[u8],
) -> Result<(), MigrationError> {
    store.put(namespace, key, encode_envelope(payload))?;
    Ok(())
}

/// `(key, bytes)` pairs split by format: legacy raw values first,
/// enveloped payloads second, plus how many marked legacy keys
/// were present.
type ScannedNamespace = (Vec<(String, Vec<u8>)>, Vec<(String, Vec<u8>)>, usize);

/// Scan a namespace once, classifying every value. Any unmarked
/// value with the reserved prefix must strictly decode, otherwise
/// the whole operation aborts before any write. A marked key (the
/// operator asserts its bytes are legacy raw) that does not
/// strictly decode is legacy raw even under the reserved prefix; a
/// marked key that does strictly decode is already enveloped, so
/// re-running with the same marking after an interruption neither
/// double-wraps on migration nor re-wraps on rollback.
fn scan<S: Store>(
    store: &S,
    namespace: &str,
    legacy_keys: &[&str],
) -> Result<ScannedNamespace, MigrationError> {
    let mut legacy = Vec::new();
    let mut enveloped = Vec::new();
    let mut legacy_marked = 0;
    for key in store.list_keys(namespace)? {
        let Some(bytes) = store.get(namespace, &key)? else {
            // Deleted between listing and reading; the caller was
            // told to quiesce the namespace, so just skip it.
            continue;
        };
        let marked = legacy_keys.contains(&key.as_str());
        if marked {
            legacy_marked += 1;
        }
        if marked && decode_envelope(&bytes).is_err() {
            legacy.push((key, bytes));
        } else if has_reserved_prefix(&bytes) {
            let payload = decode_envelope(&bytes).map_err(|error| MigrationError::Envelope {
                key: key.clone(),
                error,
            })?;
            enveloped.push((key, payload.to_vec()));
        } else {
            legacy.push((key, bytes));
        }
    }
    Ok((legacy, enveloped, legacy_marked))
}

/// Write `value` at `key` and read it back, requiring the stored
/// bytes to match exactly before the write counts as done.
fn write_verified<S: Store>(
    store: &S,
    namespace: &str,
    key: &str,
    value: Vec<u8>,
) -> Result<(), MigrationError> {
    store.put(namespace, key, value.clone())?;
    match store.get(namespace, key)? {
        Some(stored) if stored == value => Ok(()),
        _ => Err(MigrationError::VerifyMismatch {
            key: key.to_string(),
        }),
    }
}

/// Wrap every legacy raw value in `namespace` in a version-1
/// envelope, losslessly and idempotently. See the module docs for
/// the two-phase, resumable semantics and the reserved prefix.
pub fn migrate_namespace<S: Store>(
    store: &S,
    namespace: &str,
) -> Result<MigrationReport, MigrationError> {
    migrate_namespace_marking_legacy(store, namespace, &[])
}

/// [`migrate_namespace`] plus the explicit conflict path: keys in
/// `legacy_keys` are operator-asserted legacy raw values, so a
/// marked value beginning with `WCS` + an ASCII digit that does not
/// strictly decode as an envelope is wrapped byte-for-byte instead
/// of failing closed. Unmarked corrupt or unknown-version
/// envelopes still abort before any write; a decode failure alone
/// never marks a value legacy. Re-running with the same marking is
/// idempotent, including after an interruption mid-write. See the
/// module docs for the identify-verify-mark procedure.
pub fn migrate_namespace_marking_legacy<S: Store>(
    store: &S,
    namespace: &str,
    legacy_keys: &[&str],
) -> Result<MigrationReport, MigrationError> {
    let (legacy, enveloped, legacy_marked) = scan(store, namespace, legacy_keys)?;
    let mut report = MigrationReport {
        scanned: legacy.len() + enveloped.len(),
        migrated: 0,
        already_enveloped: enveloped.len(),
        legacy_marked,
    };
    for (key, raw) in legacy {
        write_verified(store, namespace, &key, encode_envelope(&raw))?;
        report.migrated += 1;
    }
    Ok(report)
}

/// Unwrap every enveloped value in `namespace` back to its exact
/// legacy raw bytes. The byte-exact inverse of
/// [`migrate_namespace`], with the same two-phase semantics.
pub fn rollback_namespace<S: Store>(
    store: &S,
    namespace: &str,
) -> Result<RollbackReport, MigrationError> {
    rollback_namespace_marking_legacy(store, namespace, &[])
}

/// [`rollback_namespace`] taking the same `legacy_keys` marking as
/// [`migrate_namespace_marking_legacy`]: a marked key still holding
/// raw reserved-prefix bytes is left untouched, and a marked key
/// holding a valid envelope (a migrated conflict value) is
/// unwrapped back to its exact raw bytes. Unmarked corrupt or
/// unknown-version envelopes still abort before any write.
pub fn rollback_namespace_marking_legacy<S: Store>(
    store: &S,
    namespace: &str,
    legacy_keys: &[&str],
) -> Result<RollbackReport, MigrationError> {
    let (legacy, enveloped, legacy_marked) = scan(store, namespace, legacy_keys)?;
    let mut report = RollbackReport {
        scanned: legacy.len() + enveloped.len(),
        rolled_back: 0,
        already_legacy: legacy.len(),
        legacy_marked,
    };
    for (key, payload) in enveloped {
        write_verified(store, namespace, &key, payload)?;
        report.rolled_back += 1;
    }
    Ok(report)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{FileStore, MemoryStore};
    use std::fs;
    use std::path::PathBuf;

    fn hex(bytes: &[u8]) -> String {
        bytes.iter().map(|b| format!("{b:02x}")).collect()
    }

    fn temp_dir(tag: u32) -> PathBuf {
        let dir =
            std::env::temp_dir().join(format!("wc-storage-migrate-{}-{tag}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        dir
    }

    #[test]
    fn golden_envelope_bytes() {
        // Pinned format contract, computed independently of this
        // crate (FNV-1a 64 reference over magic + length + payload).
        assert_eq!(
            hex(&encode_envelope(b"")),
            "5743533100000000000000003f35d14ba97b7ff8"
        );
        assert_eq!(
            hex(&encode_envelope(b"hello")),
            "574353310500000000000000b25a0541ed29f29668656c6c6f"
        );
        assert_eq!(
            hex(&encode_envelope(b"\x00\xffWCS1")),
            "574353310600000000000000da9e006e482d996e00ff57435331"
        );
        for payload in [&b""[..], b"hello", b"\x00\xffWCS1"] {
            assert_eq!(decode_envelope(&encode_envelope(payload)).unwrap(), payload);
        }
    }

    #[test]
    fn decode_rejects_every_corruption_shape() {
        assert_eq!(decode_envelope(b""), Err(EnvelopeError::BadMagic));
        assert_eq!(decode_envelope(b"WCS"), Err(EnvelopeError::BadMagic));
        assert_eq!(decode_envelope(b"WCSx...."), Err(EnvelopeError::BadMagic));
        assert_eq!(decode_envelope(b"XXXX"), Err(EnvelopeError::BadMagic));
        // A future version is named, not misread as legacy or v1.
        let mut future = encode_envelope(b"hello");
        future[3] = b'2';
        assert_eq!(
            decode_envelope(&future),
            Err(EnvelopeError::UnsupportedVersion(2))
        );
        let good = encode_envelope(b"hello");
        assert_eq!(
            decode_envelope(&good[..good.len() - 1]),
            Err(EnvelopeError::Truncated)
        );
        assert_eq!(decode_envelope(b"WCS1"), Err(EnvelopeError::Truncated));
        let mut trailing = good.clone();
        trailing.push(0);
        assert_eq!(
            decode_envelope(&trailing),
            Err(EnvelopeError::TrailingBytes)
        );
        let mut flipped = good.clone();
        let last = flipped.len() - 1;
        flipped[last] ^= 0xff;
        assert_eq!(
            decode_envelope(&flipped),
            Err(EnvelopeError::ChecksumMismatch)
        );
        // A tampered length field is caught by the checksum even
        // when it still fits the buffer.
        let mut shrunk = good;
        shrunk[4] = 4;
        assert_eq!(
            decode_envelope(&shrunk[..shrunk.len() - 1]),
            Err(EnvelopeError::ChecksumMismatch)
        );
    }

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

    #[test]
    fn migration_error_is_std_error_with_display() {
        let err: Box<dyn std::error::Error> = Box::new(MigrationError::Envelope {
            key: "k".to_string(),
            error: EnvelopeError::ChecksumMismatch,
        });
        assert_eq!(
            err.to_string(),
            "invalid envelope at key \"k\": storage envelope checksum mismatch"
        );
        assert!(err.source().is_some());
        assert_eq!(
            EnvelopeError::UnsupportedVersion(2).to_string(),
            "unsupported storage envelope version: 2"
        );
    }
}
