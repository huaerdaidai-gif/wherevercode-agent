//! Unit tests for the task value (moved verbatim from `lib.rs`).

use crate::{Kind, State, Task};

#[test]
fn task_exposes_read_only_values_and_applies_valid_transitions() {
    let mut task = Task::queued(Kind::Work);
    assert_eq!(task.kind(), Kind::Work);
    assert_eq!(task.state(), State::Queued);

    assert_eq!(task.try_transition("claim_task"), Ok(State::Claimed));
    assert_eq!(task.state(), State::Claimed);
    assert_eq!(
        task.try_transition("submit_result (work, no reviewer)"),
        Ok(State::NeedsDecision)
    );
    assert_eq!(task.try_transition("decide_task done"), Ok(State::Done));
}

#[test]
fn illegal_transition_returns_details_and_preserves_state() {
    let mut task = Task::queued(Kind::Pack);
    let error = task
        .try_transition("submit_result (work, no reviewer)")
        .unwrap_err();
    assert_eq!(error.kind(), Kind::Pack);
    assert_eq!(error.from(), State::Queued);
    assert_eq!(error.action(), "submit_result (work, no reviewer)");
    assert!(error.to_string().contains("illegal task transition"));
    assert_eq!(task.state(), State::Queued);
}

#[test]
fn terminal_state_rejects_further_mutation() {
    let mut task = Task::queued(Kind::Pack);
    task.try_transition("claim_task").unwrap();
    task.try_transition("attach_delivery_diff (final page)")
        .unwrap();
    assert_eq!(task.state(), State::Done);
    assert!(task.try_transition("claim_task").is_err());
    assert_eq!(task.state(), State::Done);
}
