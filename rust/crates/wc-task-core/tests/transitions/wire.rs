//! Terminal predicate and state wire names.

use wc_task_core::{is_terminal, State};

use super::rows::STATES;

#[test]
fn terminal_predicate() {
    for s in STATES {
        let expected = matches!(s, State::Approved | State::Done | State::Cancelled);
        assert_eq!(is_terminal(s), expected, "is_terminal({s:?})");
    }
}

#[test]
fn state_wire_names_roundtrip() {
    let cases = [
        (State::Queued, "queued"),
        (State::Claimed, "claimed"),
        (State::Reviewing, "reviewing"),
        (State::Approved, "approved"),
        (State::NeedsDecision, "needs_decision"),
        (State::Done, "done"),
        (State::Cancelled, "cancelled"),
    ];
    for (state, name) in cases {
        assert_eq!(state.as_str(), name);
        assert_eq!(State::from_str(name), Some(state));
    }
    assert_eq!(State::from_str("unknown"), None);
    assert_eq!(State::from_str(""), None);
}
