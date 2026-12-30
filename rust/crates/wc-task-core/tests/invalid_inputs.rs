//! Negative cases: illegal state/action strings must fail explicitly,
//! never panic, and never change a task's state.
use std::str::FromStr;
use wc_task_core::{transition, Kind, State};

#[test]
fn parse_accepts_canonical_names() {
    for (name, state) in [
        ("queued", State::Queued),
        ("claimed", State::Claimed),
        ("reviewing", State::Reviewing),
        ("approved", State::Approved),
        ("needs_decision", State::NeedsDecision),
        ("done", State::Done),
        ("cancelled", State::Cancelled),
    ] {
        assert_eq!(State::parse(name), Ok(state));
        assert_eq!(<State as FromStr>::from_str(name), Ok(state));
        assert_eq!(State::from_str(name), Some(state));
        assert_eq!(name.parse::<State>(), Ok(state));
        assert_eq!(state.as_str(), name);
    }
}

#[test]
fn parse_rejects_non_canonical_names_with_input() {
    let long = "q".repeat(4096);
    for bad in [
        "",
        "unknown",
        "QUEUED",
        "Queued",
        " queued",
        "queued ",
        "needs-decision",
        "needs decision",
        "queued\0",
        "\0",
        "排队",
        "queuedé",
        long.as_str(),
    ] {
        let err = State::parse(bad).unwrap_err();
        assert_eq!(err.input(), bad);
        assert!(<State as FromStr>::from_str(bad).is_err());
        assert_eq!(State::from_str(bad), None);
    }
}

#[test]
fn transition_rejects_illegal_actions_without_panic() {
    let long = "a".repeat(4096);
    for bad in [
        "",
        "unknown",
        "CLAIM_TASK",
        " claim_task",
        "claim_task\0",
        "领取",
        long.as_str(),
    ] {
        for kind in [Kind::Work, Kind::Review, Kind::Pack] {
            assert_eq!(transition(kind, Some(State::Queued), bad), None);
            assert_eq!(transition(kind, None, bad), None);
        }
    }
}

#[test]
fn illegal_transition_leaves_state_unchanged() {
    let state = State::Claimed;
    assert_eq!(transition(Kind::Work, Some(state), "approve"), None);
    assert_eq!(state, State::Claimed);
}
