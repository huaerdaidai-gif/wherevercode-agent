//! Transition row table: the `contracts/transitions.json` v1 rows
//! as data, one row per legal (kind, from, action) triple.
//!
//! `kind: None` is a kind-any row. `to == from` encodes the
//! literal `"same"` target. Lookup is the only logic; adding or
//! changing a contract row is a data edit here, not a new match
//! arm.

use crate::{Kind, State};

/// One legal transition row.
pub(crate) struct Row {
    pub(crate) action: &'static str,
    pub(crate) kind: Option<Kind>,
    pub(crate) from: Option<State>,
    pub(crate) to: State,
}

pub(crate) const ROWS: &[Row] = &[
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

/// Resolve one transition row, or `None` when the
/// (kind, from, action) triple is not a legal row.
pub(crate) fn lookup(kind: Kind, from: Option<State>, action: &str) -> Option<State> {
    ROWS.iter()
        .find(|row| row.action == action && row.kind.is_none_or(|k| k == kind) && row.from == from)
        .map(|row| row.to)
}
