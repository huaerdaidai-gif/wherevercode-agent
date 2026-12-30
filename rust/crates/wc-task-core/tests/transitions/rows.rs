//! Shared transition table fixture and lookup helpers.

use wc_task_core::{transition, Kind, State};

pub(super) const KINDS: [Kind; 3] = [Kind::Work, Kind::Review, Kind::Pack];
pub(super) const STATES: [State; 7] = [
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
pub(super) struct Row {
    pub(super) action: &'static str,
    pub(super) kind: Option<Kind>,
    pub(super) from: Option<State>,
    pub(super) to: State,
}

pub(super) const ROWS: &[Row] = &[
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

pub(super) fn assert_row(row: &Row, kind: Kind) {
    let got = transition(kind, row.from, row.action);
    let label = format!(
        "action={:?} kind={:?} from={:?}",
        row.action, kind, row.from
    );
    assert_eq!(got, Some(row.to), "expected legal row to match: {label}");
}

pub(super) fn all_actions() -> Vec<&'static str> {
    let mut actions: Vec<&'static str> = ROWS.iter().map(|r| r.action).collect();
    actions.sort_unstable();
    actions.dedup();
    actions.push("not_a_real_action");
    actions
}

pub(super) fn expected_for(kind: Kind, from: Option<State>, action: &str) -> Option<State> {
    ROWS.iter()
        .filter(|r| r.action == action)
        .filter(|r| r.kind.is_none_or(|k| k == kind))
        .filter(|r| r.from == from)
        .map(|r| r.to)
        .next()
}
