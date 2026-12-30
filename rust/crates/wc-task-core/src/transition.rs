//! Transition table (moved verbatim from `lib.rs`).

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
    match action {
        // created
        "start_task" => match (kind, from) {
            (Kind::Work, None) => Some(State::Queued),
            _ => None,
        },

        // claim_task (kind: any)
        "claim_task" => match from {
            Some(State::Queued) => Some(State::Claimed),
            _ => None,
        },
        // claim_task (re-claim by holder) (kind: any)
        "claim_task (re-claim by holder)" => match from {
            Some(State::Claimed) => Some(State::Claimed),
            _ => None,
        },
        // report_progress (kind: any)
        "report_progress" => match from {
            Some(State::Claimed) => Some(State::Claimed),
            _ => None,
        },
        // heartbeat (kind: any)
        "heartbeat" => match from {
            Some(State::Claimed) => Some(State::Claimed),
            _ => None,
        },

        // release_task, split by kind
        "release_task" => match (kind, from) {
            (Kind::Work, Some(State::Claimed)) => Some(State::NeedsDecision),
            (Kind::Pack, Some(State::Claimed)) => Some(State::Queued),
            (Kind::Review, Some(State::Claimed)) => Some(State::Cancelled),
            _ => None,
        },

        // submit_result, work variants
        "submit_result (work, pack agent exists and branch given)" => match (kind, from) {
            (Kind::Work, Some(State::Claimed)) => Some(State::Reviewing),
            _ => None,
        },
        "submit_result (work, reviewer set)" => match (kind, from) {
            (Kind::Work, Some(State::Claimed)) => Some(State::Reviewing),
            _ => None,
        },
        "submit_result (work, no reviewer)" => match (kind, from) {
            (Kind::Work, Some(State::Claimed)) => Some(State::NeedsDecision),
            _ => None,
        },

        // attach_delivery_diff (final page), pack
        "attach_delivery_diff (final page)" => match (kind, from) {
            (Kind::Pack, Some(State::Claimed)) => Some(State::Done),
            _ => None,
        },

        // submit_result verdicts, review
        "submit_result verdict=approve" => match (kind, from) {
            (Kind::Review, Some(State::Claimed)) => Some(State::Done),
            _ => None,
        },
        "submit_result verdict=changes_requested (round < max_rounds)" => match (kind, from) {
            (Kind::Review, Some(State::Claimed)) => Some(State::Done),
            _ => None,
        },
        "submit_result verdict=changes_requested (round == max_rounds)" => match (kind, from) {
            (Kind::Review, Some(State::Claimed)) => Some(State::Done),
            _ => None,
        },

        // decide_task
        "decide_task done" => match (kind, from) {
            (Kind::Work, Some(State::NeedsDecision)) => Some(State::Done),
            _ => None,
        },
        "decide_task cancel" => match (kind, from) {
            (Kind::Work, Some(State::NeedsDecision)) => Some(State::Cancelled),
            _ => None,
        },

        // update_task
        "update_task (content)" => match (kind, from) {
            (Kind::Work, Some(State::Queued)) | (Kind::Work, Some(State::Claimed)) => from,
            _ => None,
        },
        "update_task (reassign)" => match (kind, from) {
            (Kind::Work, Some(State::Queued)) | (Kind::Work, Some(State::Claimed)) => {
                Some(State::Queued)
            }
            _ => None,
        },

        // withdraw_task
        "withdraw_task" => match (kind, from) {
            (Kind::Work, Some(State::Queued))
            | (Kind::Work, Some(State::Claimed))
            | (Kind::Work, Some(State::Reviewing)) => Some(State::Cancelled),
            _ => None,
        },

        // reopen_task
        "reopen_task" => match (kind, from) {
            (Kind::Work, Some(State::Approved))
            | (Kind::Work, Some(State::Done))
            | (Kind::Work, Some(State::Cancelled)) => Some(State::Queued),
            _ => None,
        },

        // ui_delete_task (soft delete), "same"
        "ui_delete_task (soft delete)" => match (kind, from) {
            (Kind::Work, Some(State::Approved))
            | (Kind::Work, Some(State::Done))
            | (Kind::Work, Some(State::Cancelled)) => from,
            _ => None,
        },

        // system: lease sweep (kind: any)
        "system: lease sweep" => match from {
            Some(State::Claimed) => Some(State::Queued),
            _ => None,
        },

        // system: pack timeout (30 min unclaimed)
        "system: pack timeout (30 min unclaimed)" => match (kind, from) {
            (Kind::Pack, Some(State::Queued)) => Some(State::Cancelled),
            _ => None,
        },

        _ => None,
    }
}
