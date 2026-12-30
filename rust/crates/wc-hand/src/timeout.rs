//! Deterministic execution-deadline checks.

use std::time::Duration;

use crate::error::HandError;
use crate::types::Command;

/// Deterministic deadline check for one execution: finishing
/// exactly at the limit is in time, anything over it -- even by
/// less than a millisecond -- is a timeout. The comparison is on
/// the full `Duration`, never on truncated whole milliseconds;
/// `elapsed_ms` in the error is rounded up. `submit` measures the
/// executor with `Instant` and applies this check before any
/// success is reported.
pub fn ensure_within_timeout_duration(cmd: &Command, elapsed: Duration) -> Result<(), HandError> {
    if elapsed > Duration::from_millis(cmd.timeout_ms) {
        let elapsed_ms = u64::try_from(elapsed.as_nanos().div_ceil(1_000_000)).unwrap_or(u64::MAX);
        return Err(HandError::Timeout {
            timeout_ms: cmd.timeout_ms,
            elapsed_ms,
        });
    }
    Ok(())
}

/// Whole-millisecond form of [`ensure_within_timeout_duration`].
pub fn ensure_within_timeout(cmd: &Command, elapsed_ms: u64) -> Result<(), HandError> {
    ensure_within_timeout_duration(cmd, Duration::from_millis(elapsed_ms))
}
