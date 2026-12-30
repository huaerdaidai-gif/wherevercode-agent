//! Append-only audit log hash chain: pure types and verification, no IO.
//!
//! Each [`AuditEntry`] carries a monotonically increasing `seq` (starting
//! at 0), a caller-supplied timestamp `at`, `actor` / `action` / `detail`
//! strings, the previous entry's `hash` as `prev_hash`, and its own `hash`.
//! [`AuditLog::append`] fills in `seq`, `prev_hash` and `hash`
//! automatically; [`AuditLog::verify`] re-checks the whole chain and
//! reports the first bad `seq`.
//!
//! Hash choice: FNV-1a 64-bit, implemented here with zero dependencies.
//! The canonical byte layout hashed for an entry is, in order:
//! `seq` (u64 LE), `at` (u64 LE), `prev_hash` (u64 LE), then each of
//! `actor`, `action`, `detail` as a u64 LE byte length followed by its
//! UTF-8 bytes. Length prefixes keep field boundaries unambiguous, so
//! `actor="ab", action="c"` and `actor="a", action="bc"` hash differently.
//!
//! FNV-1a is not cryptographic: the chain is tamper-evident against
//! accidental corruption and naive edits, but an attacker who can rewrite
//! entries can also recompute the chain. Use a keyed hash or signatures
//! on top if adversarial tamper resistance is required.
//!
//! This crate performs no IO and reads no clock: persistence and the
//! meaning of `at` (for example Unix milliseconds) are the caller's job.

mod checkpoint;
mod codec;
mod decode;
mod entry;
mod hash;
mod log;

pub use checkpoint::CheckpointError;
pub use decode::DecodeError;
pub use entry::AuditEntry;
pub use hash::{compute_entry_hash, FNV1A64_OFFSET_BASIS, FNV1A64_PRIME, GENESIS_PREV_HASH};
pub use log::AuditLog;

#[cfg(test)]
mod tests;
