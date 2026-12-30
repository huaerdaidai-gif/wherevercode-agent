//! Error types (moved verbatim from `lib.rs`).

use crate::{Kind, State};

/// Error returned by [`State::parse`] for a non-canonical state name.
/// Carries the original input verbatim for diagnostics; the field is
/// private so only the parser can mint this error.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct StateParseError {
    pub(crate) input: String,
}

impl StateParseError {
    /// The rejected input, verbatim.
    pub fn input(&self) -> &str {
        &self.input
    }
}

impl std::fmt::Display for StateParseError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "unknown task state: {:?}", self.input)
    }
}

impl std::error::Error for StateParseError {}

/// Details of a rejected task state transition.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct TransitionError {
    pub(crate) kind: Kind,
    pub(crate) from: State,
    pub(crate) action: String,
}

impl TransitionError {
    /// Kind of task on which the transition was attempted.
    pub const fn kind(&self) -> Kind {
        self.kind
    }

    /// State from which the transition was attempted.
    pub const fn from(&self) -> State {
        self.from
    }

    /// Contract action that was rejected.
    pub fn action(&self) -> &str {
        &self.action
    }
}

impl std::fmt::Display for TransitionError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(
            f,
            "illegal task transition: kind={:?}, from={:?}, action={:?}",
            self.kind, self.from, self.action
        )
    }
}

impl std::error::Error for TransitionError {}
