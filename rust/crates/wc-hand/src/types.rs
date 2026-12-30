//! Command, target and gate-outcome types.

use crate::constants::OWN_PACKAGE;

/// What the hand is asked to do.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Action {
    Tap {
        x: u32,
        y: u32,
    },
    InputText {
        text: String,
    },
    OpenApp {
        package: String,
    },
    Screenshot,
    /// A labelled control activation, e.g. a button by its text.
    ActivateControl {
        label: String,
    },
}

/// How risky an action is in its target app.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Risk {
    Normal,
    /// Irreversible or outward-facing: send, delete, pay, install,
    /// uninstall, grant permission, and similar.
    Dangerous,
}

/// Where the action lands.
///
/// Contract: neither `Command` nor `Target` carries a
/// caller-supplied `is_own_app` boolean. There is no self-reported
/// own-app flag for a caller to set, and none may be trusted if an
/// adapter ever adds one: own-app status is always derived here by
/// comparing a package id against [`OWN_PACKAGE`]
/// (`Target::is_own_app()` derives from `target.package`, and the
/// `OpenApp` gate compares `action.package` directly). A caller
/// claiming "this is our own app" therefore cannot bypass the
/// cross-app launch confirmation gate.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Target {
    pub package: String,
    /// True when the focused field is a password field.
    pub password_field: bool,
}

impl Target {
    pub fn own_app() -> Self {
        Target {
            package: OWN_PACKAGE.to_string(),
            password_field: false,
        }
    }

    /// Derived, never caller-claimed: true iff `target.package`
    /// is exactly [`OWN_PACKAGE`]. Note this describes the target,
    /// not the package an `OpenApp` action would launch; the gate
    /// judges `OpenApp` by `action.package` alone, so
    /// `is_own_app() == true` here does not authorize launching
    /// another app without confirmation.
    pub fn is_own_app(&self) -> bool {
        self.package == OWN_PACKAGE
    }
}

/// One validated-before-execution command.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Command {
    pub id: String,
    pub actor: String,
    pub action: Action,
    pub target: Target,
    pub risk: Risk,
    pub timeout_ms: u64,
    /// The user explicitly confirmed this exact command.
    pub user_confirmed: bool,
}

/// Gate outcome. Anything other than `Allow` must not reach an executor.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Decision {
    Allow,
    NeedsConfirmation,
    Denied(DenyReason),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DenyReason {
    EmergencyStop,
    DuplicateCommand,
    PasswordField,
    InvalidCommand,
}
