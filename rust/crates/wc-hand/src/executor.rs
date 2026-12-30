//! Shell-side execution trait and submission outcome.

use crate::error::HandError;
use crate::types::{Command, DenyReason};

/// Shell-side device execution. Implementations do the real IO and
/// must honor `cmd.timeout_ms`; this crate never touches a device.
pub trait Executor {
    fn execute(&mut self, cmd: &Command) -> Result<String, HandError>;
}

/// Outcome of one submitted command.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Outcome {
    Executed(String),
    NeedsConfirmation,
    Denied(DenyReason),
}
