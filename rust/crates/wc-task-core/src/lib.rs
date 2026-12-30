//! Task-dispatch state machine pilot.
//!
//! The transition table mirrors `contracts/transitions.json` v1 exactly.
//! `transition(kind, from, action)` returns the next state, or `None` when
//! the (kind, from, action) triple is not a legal row.

mod error;
mod state;
mod task;
mod transition;
mod types;

pub use error::{StateParseError, TransitionError};
pub use state::State;
pub use task::Task;
pub use transition::{is_terminal, transition};
pub use types::Kind;

#[cfg(test)]
mod tests;
