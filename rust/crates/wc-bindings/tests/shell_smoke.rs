//! Shell-binding smoke tests.
//!
//! These exercise only the public FFI surface, in the order a Kotlin or
//! Swift shell would call it: construct a handle, run the health check,
//! echo task states, close, and confirm reuse is rejected with the stable
//! structured error. They do not replace on-device verification of the
//! generated Kotlin/Swift bindings (NOT_RUN until a shell build exists).
//!
//! SPDX-License-Identifier: Apache-2.0

use wc_bindings::{BindingError, BindingErrorCode, CoreHandle, HandleState, TaskKind, TaskState};

#[test]
fn shell_lifecycle_smoke() {
    let handle = CoreHandle::new().expect("handle id available");
    assert_ne!(handle.handle_id().expect("valid handle"), 0);
    assert_eq!(handle.state(), Ok(HandleState::Active));
    assert_eq!(handle.is_closed(), Ok(false));

    let health = handle.health_check().expect("active handle");
    assert!(
        health.contains("wc-bindings"),
        "unexpected health: {health}"
    );

    for value in 0..=10 {
        assert_eq!(handle.echo_task_state_checked(value), Ok(value));
    }
    assert_eq!(
        handle.echo_task_state_checked(11),
        Err(BindingError::InvalidTaskState)
    );

    assert_eq!(handle.close(), Ok(()));
    assert_eq!(handle.state(), Ok(HandleState::Closed));
    assert_eq!(handle.is_closed(), Ok(true));
    assert_eq!(handle.close(), Err(BindingError::AlreadyClosed));
    assert_eq!(handle.health_check(), Err(BindingError::HandleClosed));
    assert_eq!(
        handle.echo_task_state_checked(0),
        Err(BindingError::HandleClosed)
    );
}

#[test]
fn wire_values_are_stable_for_shells() {
    // Numeric values are the cross-language contract; renumbering breaks
    // already-generated Kotlin/Swift bindings.
    assert_eq!(TaskState::Pending.to_i32(), 0);
    assert_eq!(TaskState::Running.to_i32(), 1);
    assert_eq!(TaskState::Succeeded.to_i32(), 2);
    assert_eq!(TaskState::Failed.to_i32(), 3);
    assert_eq!(TaskState::Cancelled.to_i32(), 4);
    // Core states appended after the legacy vocabulary, never renumbered.
    assert_eq!(TaskState::Queued.to_i32(), 5);
    assert_eq!(TaskState::Claimed.to_i32(), 6);
    assert_eq!(TaskState::Reviewing.to_i32(), 7);
    assert_eq!(TaskState::Approved.to_i32(), 8);
    assert_eq!(TaskState::NeedsDecision.to_i32(), 9);
    assert_eq!(TaskState::Done.to_i32(), 10);

    assert_eq!(TaskKind::Work.to_i32(), 0);
    assert_eq!(TaskKind::Review.to_i32(), 1);
    assert_eq!(TaskKind::Pack.to_i32(), 2);

    assert_eq!(BindingErrorCode::Ok.to_i32(), 0);
    assert_eq!(BindingError::InvalidArgument.code_i32(), 1);
    assert_eq!(BindingError::InvalidTaskState.code_i32(), 2);
    assert_eq!(BindingError::InvalidHandle.code_i32(), 3);
    assert_eq!(BindingError::HandleClosed.code_i32(), 4);
    assert_eq!(BindingError::AlreadyClosed.code_i32(), 5);
    assert_eq!(BindingError::HandleIdExhausted.code_i32(), 6);
    assert_eq!(BindingError::InvalidTransition.code_i32(), 7);
    assert_eq!(BindingError::StorageUnavailable.code_i32(), 8);

    for value in 0..=8 {
        let code = BindingErrorCode::from_i32(value).expect("valid error code");
        assert_eq!(code.to_i32(), value);
    }
    assert_eq!(
        BindingErrorCode::from_i32(10),
        Err(BindingError::InvalidArgument)
    );
}

#[test]
fn handles_have_distinct_ids() {
    let first = CoreHandle::new().expect("handle id available");
    let second = CoreHandle::new().expect("handle id available");
    assert_ne!(
        first.handle_id().expect("valid handle"),
        second.handle_id().expect("valid handle")
    );
    assert_eq!(first.close(), Ok(()));
    // Closing one handle must not affect another shell handle.
    assert_eq!(second.state(), Ok(HandleState::Active));
    assert!(second.health_check().is_ok());
    assert_eq!(second.close(), Ok(()));
}
