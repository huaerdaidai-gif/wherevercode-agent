//! Transition error: details of a rejected state transition.

use crate::{Kind, State};

/// Details of a rejected task state transition.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct TransitionError {
    kind: Kind,
    from: State,
    action: String,
}

impl TransitionError {
    /// Mint the error for a rejected transition. Crate-private:
    /// only the task value can create this error.
    pub(crate) fn new(kind: Kind, from: State, action: String) -> Self {
        Self { kind, from, action }
    }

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
