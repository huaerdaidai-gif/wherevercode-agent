//! Transition entry points: terminal predicate and row lookup.

mod table;

use crate::{Kind, State};

/// Terminal states are pinned by `terminal_states` in `transitions.json`.
pub fn is_terminal(state: State) -> bool {
    matches!(state, State::Approved | State::Done | State::Cancelled)
}

/// Resolve one transition row.
///
/// * `from == None` means creation (the `start_task` row).
/// * `kind` = `any` rows in the table apply to every kind.
/// * `"same"` target returns the source state.
/// * Unknown action / wrong kind / wrong source / illegal creation return `None`.
pub fn transition(kind: Kind, from: Option<State>, action: &str) -> Option<State> {
    table::lookup(kind, from, action)
}
