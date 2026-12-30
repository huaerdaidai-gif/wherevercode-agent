//! Boundary and negative cases: near-miss action/state strings,
//! same-state rows, and terminal tasks that must not mutate.

use wc_task_core::{transition, Kind, State, Task};

const KINDS: [Kind; 3] = [Kind::Work, Kind::Review, Kind::Pack];

#[test]
fn near_miss_actions_are_rejected() {
    // Action matching is exact: case, surrounding whitespace,
    // separators and NUL all make a different (unknown) action.
    for bad in [
        "claim_task ",
        " claim_task",
        "Claim_task",
        "CLAIM_TASK",
        "claim-task",
        "claim_task\0",
        "claim_task\n",
    ] {
        for kind in KINDS {
            assert_eq!(
                transition(kind, Some(State::Queued), bad),
                None,
                "near-miss action {bad:?} must not claim for {kind:?}"
            );
        }
    }
    // The same holds for the creation row.
    assert_eq!(transition(Kind::Work, None, "start_task "), None);
    assert_eq!(transition(Kind::Work, None, "Start_task"), None);
}

#[test]
fn near_miss_state_names_carry_the_input() {
    for bad in [
        "needs_decision ",
        " needs_decision",
        "Needs_Decision",
        "done\n",
        "cancelled\0",
        "review",
    ] {
        let err = State::parse(bad).unwrap_err();
        assert_eq!(err.input(), bad);
        assert_eq!(State::from_str(bad), None);
    }
}

#[test]
fn task_near_miss_action_preserves_state_and_reports_details() {
    let mut task = Task::queued(Kind::Work);
    let err = task.try_transition("claim_task ").unwrap_err();
    assert_eq!(err.kind(), Kind::Work);
    assert_eq!(err.from(), State::Queued);
    assert_eq!(err.action(), "claim_task ");
    assert_eq!(task.state(), State::Queued);
    // The failed attempt does not wedge the task: the exact
    // action still applies afterwards.
    assert_eq!(task.try_transition("claim_task"), Ok(State::Claimed));
}

#[test]
fn same_state_rows_return_the_source_state() {
    for kind in KINDS {
        assert_eq!(
            transition(kind, Some(State::Claimed), "report_progress"),
            Some(State::Claimed)
        );
        assert_eq!(
            transition(kind, Some(State::Claimed), "heartbeat"),
            Some(State::Claimed)
        );
        assert_eq!(
            transition(
                kind,
                Some(State::Claimed),
                "claim_task (re-claim by holder)"
            ),
            Some(State::Claimed)
        );
    }
    assert_eq!(
        transition(Kind::Work, Some(State::Queued), "update_task (content)"),
        Some(State::Queued)
    );
    assert_eq!(
        transition(Kind::Work, Some(State::Claimed), "update_task (content)"),
        Some(State::Claimed)
    );
    for terminal in [State::Approved, State::Done, State::Cancelled] {
        assert_eq!(
            transition(Kind::Work, Some(terminal), "ui_delete_task (soft delete)"),
            Some(terminal)
        );
    }
}

#[test]
fn release_task_outcome_depends_on_kind() {
    assert_eq!(
        transition(Kind::Work, Some(State::Claimed), "release_task"),
        Some(State::NeedsDecision)
    );
    assert_eq!(
        transition(Kind::Pack, Some(State::Claimed), "release_task"),
        Some(State::Queued)
    );
    assert_eq!(
        transition(Kind::Review, Some(State::Claimed), "release_task"),
        Some(State::Cancelled)
    );
}

#[test]
fn terminal_work_task_reopens_but_pack_task_does_not() {
    let mut work = Task::queued(Kind::Work);
    work.try_transition("claim_task").unwrap();
    work.try_transition("submit_result (work, no reviewer)")
        .unwrap();
    assert_eq!(work.try_transition("decide_task done"), Ok(State::Done));
    // Terminal: ordinary actions are rejected, state unchanged.
    assert!(work.try_transition("claim_task").is_err());
    assert_eq!(work.state(), State::Done);
    // Reopen is the one legal exit, and it is work-only.
    assert_eq!(work.try_transition("reopen_task"), Ok(State::Queued));

    let mut pack = Task::queued(Kind::Pack);
    pack.try_transition("claim_task").unwrap();
    pack.try_transition("attach_delivery_diff (final page)")
        .unwrap();
    assert_eq!(pack.state(), State::Done);
    let err = pack.try_transition("reopen_task").unwrap_err();
    assert_eq!(err.kind(), Kind::Pack);
    assert_eq!(err.from(), State::Done);
    assert_eq!(pack.state(), State::Done);
}

#[test]
fn error_display_messages_are_exact() {
    let parse_err = State::parse("queued ").unwrap_err();
    assert_eq!(parse_err.to_string(), "unknown task state: \"queued \"");

    let mut task = Task::queued(Kind::Review);
    let err = task.try_transition("withdraw_task").unwrap_err();
    assert_eq!(
        err.to_string(),
        "illegal task transition: kind=Review, from=Queued, action=\"withdraw_task\""
    );
    // Both errors are std errors, usable through Box<dyn Error>.
    let boxed: Box<dyn std::error::Error> = Box::new(parse_err);
    assert_eq!(boxed.to_string(), "unknown task state: \"queued \"");
}
