//! Shape validation, before any permission decision.

use crate::constants::{MAX_COORD, MAX_TEXT_BYTES, MAX_TIMEOUT_MS};
use crate::error::HandError;
use crate::types::{Action, Command};

/// Validate shape only; the gate decides permission separately.
pub fn validate(cmd: &Command) -> Result<(), HandError> {
    if cmd.id.trim().is_empty() {
        return Err(HandError::EmptyField("id"));
    }
    // The id is embedded in audit details as "{id}: ..." and the
    // executed-id set is rebuilt from those records after restore,
    // so the separator and control characters are not allowed in it.
    if cmd.id.contains(": ") || cmd.id.chars().any(|c| c.is_control()) {
        return Err(HandError::InvalidField("id"));
    }
    if cmd.actor.trim().is_empty() {
        return Err(HandError::EmptyField("actor"));
    }
    if cmd.target.package.trim().is_empty() {
        return Err(HandError::EmptyField("target.package"));
    }
    if cmd.timeout_ms == 0 || cmd.timeout_ms > MAX_TIMEOUT_MS {
        return Err(HandError::TimeoutOutOfRange);
    }
    match &cmd.action {
        Action::Tap { x, y } => {
            if *x > MAX_COORD || *y > MAX_COORD {
                return Err(HandError::CoordOutOfRange);
            }
        }
        Action::InputText { text } => {
            if text.is_empty() {
                return Err(HandError::EmptyField("action.text"));
            }
            if text.len() > MAX_TEXT_BYTES {
                return Err(HandError::TextTooLong);
            }
            if text.chars().any(|c| c.is_control()) {
                return Err(HandError::ControlCharInText);
            }
        }
        Action::OpenApp { package } => {
            if package.trim().is_empty() {
                return Err(HandError::EmptyField("action.package"));
            }
        }
        Action::ActivateControl { label } => {
            if label.trim().is_empty() {
                return Err(HandError::EmptyField("action.label"));
            }
        }
        Action::Screenshot => {}
    }
    Ok(())
}
