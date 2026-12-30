use wc_task_core::{is_terminal, transition, Kind, State};

const KINDS: [Kind; 3] = [Kind::Work, Kind::Review, Kind::Pack];
const STATES: [State; 7] = [
    State::Queued,
    State::Claimed,
    State::Reviewing,
    State::Approved,
    State::NeedsDecision,
    State::Done,
    State::Cancelled,
];

/// One row of contracts/transitions.json, normalised for assertions.
/// `to == from` encodes the literal `"same"` target.
struct Row {
    action: &'static str,
    kind: Option<Kind>,
    from: Option<State>,
    to: State,
}

const ROWS: &[Row] = &[
    // created
    Row {
        action: "start_task",
        kind: Some(Kind::Work),
        from: None,
        to: State::Queued,
    },
    // claim_task (kind any)
    Row {
        action: "claim_task",
        kind: None,
        from: Some(State::Queued),
        to: State::Claimed,
    },
    Row {
        action: "claim_task (re-claim by holder)",
        kind: None,
        from: Some(State::Claimed),
        to: State::Claimed,
    },
    Row {
        action: "report_progress",
        kind: None,
        from: Some(State::Claimed),
        to: State::Claimed,
    },
    Row {
        action: "heartbeat",
        kind: None,
        from: Some(State::Claimed),
        to: State::Claimed,
    },
    // release_task per kind
    Row {
        action: "release_task",
        kind: Some(Kind::Work),
        from: Some(State::Claimed),
        to: State::NeedsDecision,
    },
    Row {
        action: "release_task",
        kind: Some(Kind::Pack),
        from: Some(State::Claimed),
        to: State::Queued,
    },
    Row {
        action: "release_task",
        kind: Some(Kind::Review),
        from: Some(State::Claimed),
        to: State::Cancelled,
    },
    // submit_result, work
    Row {
        action: "submit_result (work, pack agent exists and branch given)",
        kind: Some(Kind::Work),
        from: Some(State::Claimed),
        to: State::Reviewing,
    },
    Row {
        action: "submit_result (work, reviewer set)",
        kind: Some(Kind::Work),
        from: Some(State::Claimed),
        to: State::Reviewing,
    },
    Row {
        action: "submit_result (work, no reviewer)",
        kind: Some(Kind::Work),
        from: Some(State::Claimed),
        to: State::NeedsDecision,
    },
    // attach_delivery_diff, pack
    Row {
        action: "attach_delivery_diff (final page)",
        kind: Some(Kind::Pack),
        from: Some(State::Claimed),
        to: State::Done,
    },
    // submit_result verdicts, review
    Row {
        action: "submit_result verdict=approve",
        kind: Some(Kind::Review),
        from: Some(State::Claimed),
        to: State::Done,
    },
    Row {
        action: "submit_result verdict=changes_requested (round < max_rounds)",
        kind: Some(Kind::Review),
        from: Some(State::Claimed),
        to: State::Done,
    },
    Row {
        action: "submit_result verdict=changes_requested (round == max_rounds)",
        kind: Some(Kind::Review),
        from: Some(State::Claimed),
        to: State::Done,
    },
    // decide_task
    Row {
        action: "decide_task done",
        kind: Some(Kind::Work),
        from: Some(State::NeedsDecision),
        to: State::Done,
    },
    Row {
        action: "decide_task cancel",
        kind: Some(Kind::Work),
        from: Some(State::NeedsDecision),
        to: State::Cancelled,
    },
    // update_task
    Row {
        action: "update_task (content)",
        kind: Some(Kind::Work),
        from: Some(State::Queued),
        to: State::Queued,
    },
    Row {
        action: "update_task (content)",
        kind: Some(Kind::Work),
        from: Some(State::Claimed),
        to: State::Claimed,
    },
    Row {
        action: "update_task (reassign)",
        kind: Some(Kind::Work),
        from: Some(State::Queued),
        to: State::Queued,
    },
    Row {
        action: "update_task (reassign)",
        kind: Some(Kind::Work),
        from: Some(State::Claimed),
        to: State::Queued,
    },
    // withdraw_task
    Row {
        action: "withdraw_task",
        kind: Some(Kind::Work),
        from: Some(State::Queued),
        to: State::Cancelled,
    },
    Row {
        action: "withdraw_task",
        kind: Some(Kind::Work),
        from: Some(State::Claimed),
        to: State::Cancelled,
    },
    Row {
        action: "withdraw_task",
        kind: Some(Kind::Work),
        from: Some(State::Reviewing),
        to: State::Cancelled,
    },
    // reopen_task
    Row {
        action: "reopen_task",
        kind: Some(Kind::Work),
        from: Some(State::Approved),
        to: State::Queued,
    },
    Row {
        action: "reopen_task",
        kind: Some(Kind::Work),
        from: Some(State::Done),
        to: State::Queued,
    },
    Row {
        action: "reopen_task",
        kind: Some(Kind::Work),
        from: Some(State::Cancelled),
        to: State::Queued,
    },
    // ui_delete_task, "same"
    Row {
        action: "ui_delete_task (soft delete)",
        kind: Some(Kind::Work),
        from: Some(State::Approved),
        to: State::Approved,
    },
    Row {
        action: "ui_delete_task (soft delete)",
        kind: Some(Kind::Work),
        from: Some(State::Done),
        to: State::Done,
    },
    Row {
        action: "ui_delete_task (soft delete)",
        kind: Some(Kind::Work),
        from: Some(State::Cancelled),
        to: State::Cancelled,
    },
    // system rows
    Row {
        action: "system: lease sweep",
        kind: None,
        from: Some(State::Claimed),
        to: State::Queued,
    },
    Row {
        action: "system: pack timeout (30 min unclaimed)",
        kind: Some(Kind::Pack),
        from: Some(State::Queued),
        to: State::Cancelled,
    },
];

fn assert_row(row: &Row, kind: Kind) {
    let got = transition(kind, row.from, row.action);
    let label = format!(
        "action={:?} kind={:?} from={:?}",
        row.action, kind, row.from
    );
    assert_eq!(got, Some(row.to), "expected legal row to match: {label}");
}

#[test]
fn every_table_row_is_legal() {
    for row in ROWS {
        match row.kind {
            Some(k) => assert_row(row, k),
            None => {
                for k in KINDS {
                    assert_row(row, k);
                }
            }
        }
    }
}

#[test]
fn every_kind_from_action_combo_is_pinned() {
    // Exhaustively walk the whole product space and require that only the
    // table's declared rows yield Some; everything else must be None.
    for kind in KINDS {
        for from in STATES.iter().map(|s| Some(*s)).chain(std::iter::once(None)) {
            for action in all_actions() {
                let expected = expected_for(kind, from, action);
                let got = transition(kind, from, action);
                assert_eq!(
                    got, expected,
                    "mismatch for kind={kind:?} from={from:?} action={action:?}"
                );
            }
        }
    }
}

fn all_actions() -> Vec<&'static str> {
    let mut actions: Vec<&'static str> = ROWS.iter().map(|r| r.action).collect();
    actions.sort_unstable();
    actions.dedup();
    actions.push("not_a_real_action");
    actions
}

fn expected_for(kind: Kind, from: Option<State>, action: &str) -> Option<State> {
    ROWS.iter()
        .filter(|r| r.action == action)
        .filter(|r| r.kind.is_none_or(|k| k == kind))
        .filter(|r| r.from == from)
        .map(|r| r.to)
        .next()
}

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
