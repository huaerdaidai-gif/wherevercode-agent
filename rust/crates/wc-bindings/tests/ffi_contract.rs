//! FFI contract tests: surface completeness, error mapping, and the
//! memory/ownership/threading conventions shells rely on.
//!
//! These exercise only the public surface a Kotlin or Swift shell would
//! call. They do not replace on-device verification of the generated
//! bindings or a real shell build/link (both NOT_RUN until a shell links
//! this crate); `scripts/check-bindings-consistency.sh` covers the
//! generated-binding side on the host.
//!
//! SPDX-License-Identifier: Apache-2.0

use std::collections::HashSet;
use std::sync::Arc;

use wc_bindings::{
    BindingError, BindingErrorCode, CoreHandle, GatewayAction, GatewayCoreGroupOperation,
    GatewayCoreHealth, GatewayCoreNode, GatewayIosRoute, GatewaySelectorStrategy, GatewayUserRule,
    HandleState, TaskKind, TaskSnapshot, TaskState,
};

#[test]
fn state_names_round_trip_through_core_vocabulary() {
    let handle = CoreHandle::new().expect("handle id available");
    let cases = [
        (TaskState::Queued, "queued"),
        (TaskState::Claimed, "claimed"),
        (TaskState::Reviewing, "reviewing"),
        (TaskState::Approved, "approved"),
        (TaskState::NeedsDecision, "needs_decision"),
        (TaskState::Done, "done"),
        (TaskState::Cancelled, "cancelled"),
    ];
    for (state, name) in cases {
        assert_eq!(handle.task_state_name(state), Ok(name.to_string()));
        assert_eq!(handle.parse_task_state(name.to_string()), Ok(state));
    }
    // Legacy shell states have no core name in either direction.
    for legacy in [
        TaskState::Pending,
        TaskState::Running,
        TaskState::Succeeded,
        TaskState::Failed,
    ] {
        assert_eq!(
            handle.task_state_name(legacy),
            Err(BindingError::InvalidTaskState)
        );
    }
    // Parsing is exact: no trimming, case folding, or partial matches,
    // and hostile input is rejected without being echoed back.
    for bad in [
        "",
        "Queued",
        " queued",
        "queued ",
        "needs-decision",
        "pending",
        "queued\0",
        "排队",
    ] {
        assert_eq!(
            handle.parse_task_state(bad.to_string()),
            Err(BindingError::InvalidTaskState),
            "input {bad:?} must be rejected"
        );
    }
}

#[test]
fn task_snapshot_value_semantics() {
    let handle = CoreHandle::new().expect("handle id available");
    let queued = handle.queued_task(TaskKind::Work).expect("active handle");
    assert_eq!(
        queued,
        TaskSnapshot {
            kind: TaskKind::Work,
            state: TaskState::Queued
        }
    );

    // Applying returns the next snapshot and leaves the caller's copy
    // untouched, so a shell can retry or discard the result freely.
    let claimed = handle
        .apply_task_transition(queued, "claim_task".into())
        .expect("legal transition");
    assert_eq!(claimed.state, TaskState::Claimed);
    assert_eq!(queued.state, TaskState::Queued);

    // The full work lifecycle advances through snapshots alone.
    let needs_decision = handle
        .apply_task_transition(claimed, "submit_result (work, no reviewer)".into())
        .expect("legal transition");
    let done = handle
        .apply_task_transition(needs_decision, "decide_task done".into())
        .expect("legal transition");
    assert_eq!(done.state, TaskState::Done);
    assert_eq!(handle.is_terminal_task_state(done.state), Ok(true));

    // Illegal actions and legacy states keep their distinct errors.
    assert_eq!(
        handle.apply_task_transition(queued, "decide_task done".into()),
        Err(BindingError::InvalidTransition)
    );
    assert_eq!(
        handle.apply_task_transition(
            TaskSnapshot {
                kind: TaskKind::Work,
                state: TaskState::Running
            },
            "claim_task".into()
        ),
        Err(BindingError::InvalidTaskState)
    );
    // Kind travels with the snapshot: a review task cannot take the
    // work-only submit row.
    let review_claimed = handle
        .apply_task_transition(
            handle.queued_task(TaskKind::Review).expect("active handle"),
            "claim_task".into(),
        )
        .expect("legal transition");
    assert_eq!(
        handle.apply_task_transition(review_claimed, "submit_result (work, no reviewer)".into()),
        Err(BindingError::InvalidTransition)
    );
}

#[test]
fn hostile_action_strings_are_rejected_not_panicked_on() {
    let handle = CoreHandle::new().expect("handle id available");
    let queued = handle.queued_task(TaskKind::Work).expect("active handle");
    for action in [
        String::new(),
        "claim_task\0".to_string(),
        "CLAIM_TASK".to_string(),
        " claim_task".to_string(),
        "x".repeat(1_000_000),
    ] {
        assert_eq!(
            handle.apply_task_transition(queued, action),
            Err(BindingError::InvalidTransition)
        );
    }
    // The handle is still fully usable after hostile input.
    assert!(handle.health_check().is_ok());
}

#[test]
fn lifecycle_errors_win_over_argument_errors() {
    // Fixed precedence shells diagnose by: a closed handle reports
    // HandleClosed even when the arguments are also invalid.
    let handle = CoreHandle::new().expect("handle id available");
    assert_eq!(handle.close(), Ok(()));
    assert_eq!(
        handle.parse_task_state("not_a_state".into()),
        Err(BindingError::HandleClosed)
    );
    assert_eq!(
        handle.task_state_name(TaskState::Pending),
        Err(BindingError::HandleClosed)
    );
    assert_eq!(
        handle.queued_task(TaskKind::Work),
        Err(BindingError::HandleClosed)
    );
    assert_eq!(
        handle.apply_task_transition(
            TaskSnapshot {
                kind: TaskKind::Work,
                state: TaskState::Queued
            },
            "claim_task".into()
        ),
        Err(BindingError::HandleClosed)
    );
    // Identity/state queries stay available after close by design, so a
    // shell can log which handle it closed.
    assert_ne!(handle.handle_id().expect("id survives close"), 0);
    assert_eq!(handle.state(), Ok(HandleState::Closed));
}

#[test]
fn error_mapping_is_total_and_stable() {
    // Every error variant has a distinct, stable, non-zero code and a
    // non-empty message; codes round-trip through the wire form.
    let mut seen = HashSet::new();
    for error in BindingError::ALL {
        assert!(
            seen.insert(error.code_i32()),
            "duplicate code for {error:?}"
        );
        assert_ne!(error.code(), BindingErrorCode::Ok);
        assert_eq!(
            BindingErrorCode::from_i32(error.code_i32()),
            Ok(error.code())
        );
        assert!(!error.to_string().is_empty());
    }
    assert_eq!(seen.len(), BindingError::ALL.len());
    // Ok is a wire value only; unknown codes are lossily InvalidArgument.
    assert_eq!(BindingErrorCode::from_i32(0), Ok(BindingErrorCode::Ok));
    for unknown in [-1, 9, i32::MAX] {
        assert_eq!(
            BindingErrorCode::from_i32(unknown),
            Err(BindingError::InvalidArgument)
        );
    }
}

#[test]
fn drop_without_close_is_safe_and_ids_are_unique() {
    // Shells may drop the generated object without close(): that must
    // release the handle quietly, and ids must never be reused.
    let mut ids = HashSet::new();
    for _ in 0..256 {
        let handle = CoreHandle::new().expect("handle id available");
        assert!(ids.insert(handle.handle_id().expect("valid handle")));
        // Deliberately no close(): drop is the release path.
    }
    assert_eq!(ids.len(), 256);
}

#[test]
fn concurrent_close_has_exactly_one_winner() {
    let handle = Arc::new(CoreHandle::new().expect("handle id available"));
    let mut threads = Vec::new();
    for _ in 0..16 {
        let shared = Arc::clone(&handle);
        threads.push(std::thread::spawn(move || shared.close()));
    }
    let results: Vec<_> = threads
        .into_iter()
        .map(|thread| thread.join().expect("close thread panicked"))
        .collect();
    assert_eq!(results.iter().filter(|r| r.is_ok()).count(), 1);
    assert_eq!(
        results
            .iter()
            .filter(|r| **r == Err(BindingError::AlreadyClosed))
            .count(),
        15
    );
}

#[test]
fn concurrent_use_and_close_never_panics_or_deadlocks() {
    let handle = Arc::new(CoreHandle::new().expect("handle id available"));
    let mut threads = Vec::new();
    for _ in 0..8 {
        let shared = Arc::clone(&handle);
        threads.push(std::thread::spawn(move || {
            for _ in 0..200 {
                // Each call either succeeds or reports the close; no
                // other outcome and no panic is acceptable.
                match shared.validate_task_transition(
                    TaskKind::Work,
                    Some(TaskState::Queued),
                    "claim_task".into(),
                ) {
                    Ok(TaskState::Claimed) | Err(BindingError::HandleClosed) => {}
                    other => panic!("unexpected outcome: {other:?}"),
                }
            }
        }));
    }
    assert_eq!(handle.close(), Ok(()));
    for thread in threads {
        thread.join().expect("worker thread panicked");
    }
    assert_eq!(handle.state(), Ok(HandleState::Closed));
}

#[test]
fn gateway_decide_contract_and_lifecycle_precedence() {
    let handle = CoreHandle::new().expect("handle id available");
    let decision = handle
        .gateway_decide(
            "mail.example.com".to_string(),
            true,
            true,
            false,
            vec![GatewayUserRule {
                suffix: "example.com".to_string(),
                action: GatewayAction::Reject,
            }],
        )
        .expect("valid gateway input");
    assert_eq!(decision.action, GatewayAction::Reject);
    assert_eq!(
        decision.matched_rule.as_deref(),
        Some("user rule: example.com")
    );
    assert_eq!(
        handle.gateway_decide("bad host".to_string(), true, true, false, vec![]),
        Err(BindingError::InvalidArgument)
    );
    assert_eq!(handle.close(), Ok(()));
    assert_eq!(
        handle.gateway_decide("bad host".to_string(), true, true, false, vec![]),
        Err(BindingError::HandleClosed)
    );
}

#[test]
fn gateway_ios_whole_block_contract() {
    let handle = CoreHandle::new().expect("handle id available");
    let parsed = handle
        .gateway_ios_parse_subscription(
            "anytls://secret@jp.example.com:443?sni=jp.example.com#JP-01".to_string(),
        )
        .expect("valid subscription");
    assert_eq!(parsed.nodes.len(), 1);
    assert_eq!(
        handle
            .gateway_ios_region("JP-01".to_string())
            .expect("region"),
        "日本"
    );
    let bad = handle
        .gateway_ios_parse_subscription("proxies: []".to_string())
        .expect("empty nodes is a result");
    assert!(bad.nodes.is_empty() && !bad.errors.is_empty());
    let decision = handle
        .gateway_ios_route_resolve("example.com".to_string(), vec![], true, false, None)
        .expect("route");
    assert_eq!(decision.route, GatewayIosRoute::Node);
    assert!(decision.fail_closed_reason.is_some());
    let group = handle
        .gateway_core_group_apply(
            "g".to_string(),
            vec![
                GatewayCoreNode {
                    name: "a".to_string(),
                    latency_ms: Some(10),
                },
                GatewayCoreNode {
                    name: "b".to_string(),
                    latency_ms: Some(20),
                },
            ],
            GatewaySelectorStrategy::Ordered,
            500,
            vec![
                GatewayCoreHealth {
                    consecutive_failures: 3,
                    failure_threshold: 3,
                },
                GatewayCoreHealth {
                    consecutive_failures: 0,
                    failure_threshold: 3,
                },
            ],
            0,
            Some(0),
            GatewayCoreGroupOperation::Failover,
            None,
        )
        .expect("core group");
    assert_eq!(group.selected_index, Some(1));
    assert_eq!(handle.close(), Ok(()));
    assert_eq!(
        handle.gateway_ios_region("JP-01".to_string()),
        Err(BindingError::HandleClosed)
    );
}
