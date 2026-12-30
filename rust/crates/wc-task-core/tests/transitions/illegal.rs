//! Illegal kind/from/action/terminal combinations are rejected.

use wc_task_core::{transition, Kind, State};

use super::rows::{all_actions, KINDS, STATES};

#[test]
fn illegal_wrong_kind() {
    // start_task is work-only.
    assert_eq!(transition(Kind::Review, None, "start_task"), None);
    assert_eq!(transition(Kind::Pack, None, "start_task"), None);
    // review-only / pack-only rows reject other kinds.
    assert_eq!(
        transition(
            Kind::Work,
            Some(State::Claimed),
            "submit_result verdict=approve"
        ),
        None
    );
    assert_eq!(
        transition(
            Kind::Pack,
            Some(State::Claimed),
            "submit_result verdict=approve"
        ),
        None
    );
    assert_eq!(
        transition(
            Kind::Work,
            Some(State::Queued),
            "system: pack timeout (30 min unclaimed)"
        ),
        None
    );
    assert_eq!(
        transition(
            Kind::Review,
            Some(State::Queued),
            "system: pack timeout (30 min unclaimed)"
        ),
        None
    );
    // work-only decision rows.
    assert_eq!(
        transition(Kind::Review, Some(State::NeedsDecision), "decide_task done"),
        None
    );
    assert_eq!(
        transition(Kind::Pack, Some(State::NeedsDecision), "decide_task cancel"),
        None
    );
}

#[test]
fn illegal_wrong_from() {
    assert_eq!(
        transition(Kind::Work, Some(State::Claimed), "start_task"),
        None
    );
    assert_eq!(
        transition(Kind::Work, Some(State::Queued), "release_task"),
        None
    );
    assert_eq!(
        transition(Kind::Work, Some(State::Reviewing), "claim_task"),
        None
    );
    assert_eq!(
        transition(Kind::Work, Some(State::NeedsDecision), "withdraw_task"),
        None
    );
    assert_eq!(
        transition(Kind::Work, Some(State::Queued), "reopen_task"),
        None
    );
    assert_eq!(
        transition(Kind::Work, Some(State::Claimed), "decide_task done"),
        None
    );
    // from=None for a non-creation row.
    assert_eq!(transition(Kind::Work, None, "claim_task"), None);
    assert_eq!(transition(Kind::Work, None, "withdraw_task"), None);
    assert_eq!(
        transition(Kind::Pack, None, "attach_delivery_diff (final page)"),
        None
    );
}

#[test]
fn illegal_unknown_action() {
    for kind in KINDS {
        for from in STATES.iter().map(|s| Some(*s)).chain(std::iter::once(None)) {
            assert_eq!(transition(kind, from, "bogus_action"), None);
            assert_eq!(transition(kind, from, ""), None);
        }
    }
}

#[test]
fn illegal_from_terminal_except_allowed_rows() {
    let terminals = [State::Approved, State::Done, State::Cancelled];
    // The only actions legal out of a terminal are reopen_task and
    // ui_delete_task (work only); every other action must be rejected.
    for kind in KINDS {
        for t in terminals {
            for action in all_actions() {
                if action == "reopen_task" || action == "ui_delete_task (soft delete)" {
                    continue;
                }
                assert_eq!(
                    transition(kind, Some(t), action),
                    None,
                    "terminal {t:?} should reject {action:?} for {kind:?}"
                );
            }
        }
    }
    // reopen_task / ui_delete_task are work-only even from terminals.
    for kind in [Kind::Review, Kind::Pack] {
        for t in terminals {
            assert_eq!(transition(kind, Some(t), "reopen_task"), None);
            assert_eq!(
                transition(kind, Some(t), "ui_delete_task (soft delete)"),
                None
            );
        }
    }
    // reviewing is not terminal but has restricted exits too.
    assert_eq!(
        transition(Kind::Work, Some(State::Reviewing), "reopen_task"),
        None
    );
}

#[test]
fn creation_only_from_none() {
    for kind in KINDS {
        for s in STATES {
            assert_eq!(transition(kind, Some(s), "start_task"), None);
        }
    }
    assert_eq!(
        transition(Kind::Work, None, "start_task"),
        Some(State::Queued)
    );
}
