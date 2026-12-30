//! The approval gate: pure, fail-closed permission decisions.

use crate::constants::OWN_PACKAGE;
use crate::types::{Action, Command, Decision, DenyReason, Risk};
use crate::validate::validate;

/// The approval gate. Pure and fail-closed: unknown or invalid input
/// never yields `Allow`.
pub fn decide(cmd: &Command, emergency_stopped: bool) -> Decision {
    if emergency_stopped {
        return Decision::Denied(DenyReason::EmergencyStop);
    }
    if validate(cmd).is_err() {
        return Decision::Denied(DenyReason::InvalidCommand);
    }
    // Password fields are never read or filled, confirmed or not.
    if cmd.target.password_field {
        return Decision::Denied(DenyReason::PasswordField);
    }
    // OpenApp is decided solely by the package actually being
    // launched (action.package == OWN_PACKAGE), never by
    // target.package and never by any caller-claimed is_own_app
    // flag (the input contract has no such field; see `Target`):
    // a caller marking the target as our own app cannot bypass
    // confirmation for launching another app, and a foreign target
    // does not block launching our own package. This confirmation
    // gate runs before the own-app fast path below, so the fast
    // path can never skip it. Cross-app launch is never implicit,
    // whatever the risk.
    if let Action::OpenApp { package } = &cmd.action {
        if package == OWN_PACKAGE || cmd.user_confirmed {
            return Decision::Allow;
        }
        return Decision::NeedsConfirmation;
    }
    // Non-OpenApp actions still judge the target app by
    // target.package.
    if cmd.target.is_own_app() {
        return Decision::Allow;
    }
    if cmd.risk == Risk::Dangerous && !cmd.user_confirmed {
        return Decision::NeedsConfirmation;
    }
    Decision::Allow
}
