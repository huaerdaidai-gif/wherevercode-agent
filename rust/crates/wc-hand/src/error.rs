//! [`HandError`]: why validation, execution or auditing failed.

use std::fmt;

use crate::constants::{MAX_COORD, MAX_TEXT_BYTES, MAX_TIMEOUT_MS};

/// Why a command failed validation.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub enum HandError {
    EmptyField(&'static str),
    CoordOutOfRange,
    TextTooLong,
    ControlCharInText,
    TimeoutOutOfRange,
    InvalidField(&'static str),
    ExecutorFailed(String),
    AuditFailed(String),
    /// Executor returned after the command deadline. The late
    /// report is never surfaced as success.
    Timeout {
        timeout_ms: u64,
        elapsed_ms: u64,
    },
}

impl fmt::Display for HandError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            HandError::EmptyField(name) => write!(f, "command field {name} is empty"),
            HandError::CoordOutOfRange => write!(f, "coordinate outside 0..={MAX_COORD}"),
            HandError::TextTooLong => write!(f, "input text exceeds {MAX_TEXT_BYTES} bytes"),
            HandError::ControlCharInText => write!(f, "input text contains a control character"),
            HandError::TimeoutOutOfRange => {
                write!(f, "timeout outside 1..={MAX_TIMEOUT_MS} ms")
            }
            HandError::InvalidField(name) => write!(f, "command field {name} is invalid"),
            HandError::ExecutorFailed(msg) => write!(f, "executor failed: {msg}"),
            HandError::AuditFailed(msg) => write!(f, "audit append failed: {msg}"),
            HandError::Timeout {
                timeout_ms,
                elapsed_ms,
            } => write!(
                f,
                "execution timed out after {elapsed_ms} ms (limit {timeout_ms} ms)"
            ),
        }
    }
}

impl std::error::Error for HandError {}
