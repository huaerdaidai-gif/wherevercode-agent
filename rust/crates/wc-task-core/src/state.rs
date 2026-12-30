//! Task state and its canonical wire names (moved verbatim from `lib.rs`).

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

impl State {
    /// Canonical wire name, matching `states[].id` in `transitions.json`.
    pub fn as_str(&self) -> &'static str {
        match self {
            State::Queued => "queued",
            State::Claimed => "claimed",
            State::Reviewing => "reviewing",
            State::Approved => "approved",
            State::NeedsDecision => "needs_decision",
            State::Done => "done",
            State::Cancelled => "cancelled",
        }
    }

    /// Parse a canonical wire name, returning an explicit error that
    /// carries the offending input. Matching is exact: case, surrounding
    /// whitespace, NUL and non-ASCII bytes are all rejected, never trimmed
    /// or normalised.
    pub fn parse(s: &str) -> Result<State, StateParseError> {
        State::from_str(s).ok_or_else(|| StateParseError {
            input: s.to_owned(),
        })
    }

    /// Parse a canonical wire name. Unknown names return `None`.
    #[allow(clippy::should_implement_trait)]
    pub fn from_str(s: &str) -> Option<State> {
        match s {
            "queued" => Some(State::Queued),
            "claimed" => Some(State::Claimed),
            "reviewing" => Some(State::Reviewing),
            "approved" => Some(State::Approved),
            "needs_decision" => Some(State::NeedsDecision),
            "done" => Some(State::Done),
            "cancelled" => Some(State::Cancelled),
            _ => None,
        }
    }
}

impl std::str::FromStr for State {
    type Err = StateParseError;
    fn from_str(s: &str) -> Result<Self, Self::Err> {
        State::parse(s)
    }
}
