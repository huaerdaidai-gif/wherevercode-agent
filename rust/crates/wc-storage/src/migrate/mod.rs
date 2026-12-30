//! Versioned value envelope plus lossless migration and rollback.
//!
//! Historically every value in a [`crate::Store`] is raw, unversioned bytes:
//! nothing on disk says which format a value is in, and a corrupted
//! value is indistinguishable from a valid one. The envelope defined
//! here is the migration target that fixes both without changing the
//! raw [`crate::Store`] semantics (existing readers keep working, and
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
//! [`crate::Store`] accepted arbitrary raw bytes, though, so a genuine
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

mod envelope;
mod error;
mod namespace;

pub use envelope::{
    decode_envelope, encode_envelope, EnvelopeError, ENVELOPE_HEADER_LEN, ENVELOPE_MAGIC,
};
pub use error::MigrationError;
pub use namespace::{
    get_versioned, migrate_namespace, migrate_namespace_marking_legacy, put_versioned,
    rollback_namespace, rollback_namespace_marking_legacy, MigrationReport, RollbackReport,
};

#[cfg(test)]
mod tests;
