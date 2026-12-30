//! Encapsulated task value (moved verbatim from `lib.rs`).

use crate::{transition, Kind, State, TransitionError};

/// A task value with an encapsulated kind and state.
///
/// Use [`Task::queued`] to materialize a queued task and
/// [`Task::try_transition`] to apply a contract action. The fields are private
/// so callers cannot bypass transition validation by mutating task state.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Task {
    kind: Kind,
    state: State,
}

impl Task {
    /// Construct a task in the queued state.
    ///
    /// This constructor materializes an already-created task. For validating
    /// task creation itself, use `transition(kind, None, "start_task")`.
    pub const fn queued(kind: Kind) -> Self {
        Self {
            kind,
            state: State::Queued,
        }
    }

    /// Return this task's kind without allowing it to be changed.
    pub const fn kind(&self) -> Kind {
        self.kind
    }

    /// Return this task's current state without allowing it to be changed.
    pub const fn state(&self) -> State {
        self.state
    }

    /// Apply a contract action if it is legal for this task's kind and state.
    ///
    /// On an illegal transition, the task is left unchanged and an error
    /// describing the rejected transition is returned.
    pub fn try_transition(&mut self, action: &str) -> Result<State, TransitionError> {
        match transition(self.kind, Some(self.state), action) {
            Some(next) => {
                self.state = next;
                Ok(next)
            }
            None => Err(TransitionError {
                kind: self.kind,
                from: self.state,
                action: action.to_owned(),
            }),
        }
    }
}
