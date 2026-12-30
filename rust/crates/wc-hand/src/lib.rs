//! wc-hand: device-execution decision core (std only, no device IO).
//!
//! This crate owns the safety rules in front of any real executor:
//! command validation, the approval gate and the emergency-stop latch.
//! Shells supply an [`Executor`] for the actual tap/type/open calls;
//! every decision and outcome is written to a [`wc_audit::AuditLog`].
//!
//! Gate rules (owner criteria): actions inside our own app run
//! directly; dangerous actions in other apps need explicit user
//! confirmation; opening another app always needs confirmation;
//! password fields are never collected or filled.
//!
//! Audit uses the main-branch `wc-audit` API (`AuditEntry` with
//! `at`/`actor`/`action`, `verify() -> Result<(), u64>`). That
//! `append` is infallible and unvalidated, so this crate validates
//! every field before appending and treats a validation failure as
//! an audit failure (fail-closed). The engine also keeps a length +
//! head-hash anchor so deleting tail entries is detectable, which
//! the chain alone cannot see.

mod audit;
mod constants;
mod engine;
mod error;
mod executor;
mod gate;
mod restore;
mod timeout;
mod types;
mod validate;

#[cfg(test)]
mod tests;

pub use audit::{MAX_AUDIT_DETAIL_BYTES, MAX_AUDIT_FIELD_BYTES};
pub use constants::{MAX_COORD, MAX_TEXT_BYTES, MAX_TIMEOUT_MS, OWN_PACKAGE};
pub use engine::{AuditSink, HandEngine};
pub use error::HandError;
pub use executor::{Executor, Outcome};
pub use gate::decide;
pub use timeout::{ensure_within_timeout, ensure_within_timeout_duration};
pub use types::{Action, Command, Decision, DenyReason, Risk, Target};
pub use validate::validate;
