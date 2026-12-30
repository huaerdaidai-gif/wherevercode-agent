//! Task state and its canonical wire names.

use crate::error::StateParseError;

/// Task state.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum State {
    Queued,
    Claimed,
    Reviewing,
    Approved,
    NeedsDecision,
    Done,
    Cancelled,
}

/// The single source of truth for state wire names, matching
/// `states[].id` in `transitions.json`. Both directions
/// ([`State::as_str`] and [`State::from_str`]) read this table, so
/// the two mappings can never drift apart.
const WIRE_NAMES: [(State, &str); 7] = [
    (State::Queued, "queued"),
    (State::Claimed, "claimed"),
    (State::Reviewing, "reviewing"),
    (State::Approved, "approved"),
    (State::NeedsDecision, "needs_decision"),
    (State::Done, "done"),
    (State::Cancelled, "cancelled"),
];

impl State {
    /// Canonical wire name, matching `states[].id` in `transitions.json`.
    pub fn as_str(&self) -> &'static str {
        WIRE_NAMES
            .iter()
            .find(|(state, _)| state == self)
            .map(|(_, name)| *name)
            .expect("every State variant has a wire name")
    }

    /// Parse a canonical wire name, returning an explicit error that
    /// carries the offending input. Matching is exact: case, surrounding
    /// whitespace, NUL and non-ASCII bytes are all rejected, never trimmed
    /// or normalised.
    pub fn parse(s: &str) -> Result<State, StateParseError> {
        State::from_str(s).ok_or_else(|| StateParseError::new(s.to_owned()))
    }

    /// Parse a canonical wire name. Unknown names return `None`.
    #[allow(clippy::should_implement_trait)]
    pub fn from_str(s: &str) -> Option<State> {
        WIRE_NAMES
            .iter()
            .find(|(_, name)| *name == s)
            .map(|(state, _)| *state)
    }
}

impl std::str::FromStr for State {
    type Err = StateParseError;
    fn from_str(s: &str) -> Result<Self, Self::Err> {
        State::parse(s)
    }
}
