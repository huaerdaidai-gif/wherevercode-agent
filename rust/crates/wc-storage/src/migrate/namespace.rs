//! Namespace-wide migration and rollback over a [`crate::Store`]:
//! two-phase scan/validate, then verified writes. See the parent
//! module docs for the reserved-prefix and marking semantics.

use crate::Store;

use super::envelope::{decode_envelope, encode_envelope, has_reserved_prefix};
use super::error::MigrationError;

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
