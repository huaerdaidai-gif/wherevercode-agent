//! Core-backed FFI surface tests.
//!
//! These exercise only the public surface a Kotlin or Swift shell would
//! call, verifying that task transition validation delegates to
//! `wc-task-core` rather than echoing its input. They do not replace
//! on-device verification of the generated bindings (NOT_RUN until a
//! shell build links this crate).
//!
//! SPDX-License-Identifier: Apache-2.0

use wc_bindings::{BindingError, CoreHandle, TaskKind, TaskState};

#[test]
fn shell_validates_legal_and_illegal_transitions() {
    let handle = CoreHandle::new().expect("handle id available");

    assert_eq!(
        handle.validate_task_transition(TaskKind::Work, None, "start_task".into()),
        Ok(TaskState::Queued)
    );
    assert_eq!(
        handle.validate_task_transition(
            TaskKind::Work,
            Some(TaskState::Queued),
            "claim_task".into()
        ),
        Ok(TaskState::Claimed)
    );
    assert_eq!(
        handle.validate_task_transition(
            TaskKind::Pack,
            Some(TaskState::Claimed),
            "attach_delivery_diff (final page)".into()
        ),
        Ok(TaskState::Done)
    );

    let error = handle
        .validate_task_transition(
            TaskKind::Work,
            Some(TaskState::Queued),
            "decide_task done".into(),
        )
        .expect_err("illegal transition");
    assert_eq!(error, BindingError::InvalidTransition);
    assert_eq!(error.code_i32(), 7);

    // Legacy shell states have no core counterpart and are rejected,
    // not silently mapped onto a core state.
    assert_eq!(
        handle.validate_task_transition(
            TaskKind::Work,
            Some(TaskState::Running),
            "claim_task".into()
        ),
        Err(BindingError::InvalidTaskState)
    );

    assert_eq!(handle.is_terminal_task_state(TaskState::Done), Ok(true));
    assert_eq!(handle.is_terminal_task_state(TaskState::Queued), Ok(false));

    assert_eq!(handle.close(), Ok(()));
    assert_eq!(
        handle.validate_task_transition(
            TaskKind::Work,
            Some(TaskState::Queued),
            "claim_task".into()
        ),
        Err(BindingError::HandleClosed)
    );
    assert_eq!(
        handle.is_terminal_task_state(TaskState::Done),
        Err(BindingError::HandleClosed)
    );
}
