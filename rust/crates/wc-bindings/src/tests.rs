//! Unit tests for the FFI boundary (moved verbatim from `lib.rs`).
//!
//! SPDX-License-Identifier: Apache-2.0
//!
//! Round-3 CI retrigger: run rust + cross-compile jobs at this head (no behavior change).

use std::sync::atomic::{AtomicU64, Ordering};

use crate::handle::allocate_id_from;
use crate::*;

#[test]
fn state_wire_values_round_trip() {
    for value in 0..=4 {
        let state = TaskState::try_from_i32(value).expect("valid discriminant");
        assert_eq!(state.to_i32(), value);
    }
}

#[test]
fn invalid_state_maps_to_stable_error_code() {
    let error = TaskState::try_from_i32(42).expect_err("invalid discriminant");
    assert_eq!(error, BindingError::InvalidTaskState);
    assert_eq!(error.code_i32(), 2);
    assert_eq!(
        BindingErrorCode::from_i32(2),
        Ok(BindingErrorCode::InvalidTaskState)
    );
}

#[test]
fn new_handle_is_active_and_non_zero() {
    let handle = CoreHandle::new().expect("id available");
    assert_ne!(handle.handle_id().expect("valid handle"), 0);
    assert_eq!(handle.state(), Ok(HandleState::Active));
    assert_eq!(handle.is_closed(), Ok(false));
    assert!(handle.validate().is_ok());
}

#[test]
fn close_is_one_way_and_rejects_reuse() {
    let handle = CoreHandle::new().expect("id available");
    assert_eq!(handle.close(), Ok(()));
    assert_eq!(handle.state(), Ok(HandleState::Closed));
    assert_eq!(handle.close(), Err(BindingError::AlreadyClosed));
    assert_eq!(handle.validate(), Err(BindingError::HandleClosed));
    assert_eq!(handle.health_check(), Err(BindingError::HandleClosed));
    assert_eq!(
        handle.echo_task_state_checked(0),
        Err(BindingError::HandleClosed)
    );
}

#[test]
fn valid_checked_call_preserves_wire_value() {
    let handle = CoreHandle::new().expect("id available");
    assert_eq!(handle.echo_task_state_checked(3), Ok(3));
    assert_eq!(handle.echo_task_state(4), Ok(4));
}

#[test]
fn legacy_string_errors_remain_available() {
    assert!(TaskState::from_i32(-1)
        .expect_err("invalid discriminant")
        .contains("invalid task state"));
    assert!(CoreHandle::new()
        .expect("id available")
        .echo_task_state(99)
        .expect_err("invalid discriminant")
        .contains("invalid task state"));
}

#[test]
fn health_check_contains_name_and_version() {
    let handle = CoreHandle::new().expect("id available");
    let msg = handle.health_check().expect("active handle");
    assert!(msg.contains("wc-bindings"));
    assert!(msg.contains(env!("CARGO_PKG_VERSION")));
}

#[test]
fn id_allocator_enters_permanent_exhaustion_without_reuse() {
    let test_counter = AtomicU64::new(u64::MAX);
    let last = allocate_id_from(&test_counter).expect("maximum id is still allocatable");
    assert_eq!(last, u64::MAX);
    assert!(matches!(
        allocate_id_from(&test_counter),
        Err(BindingError::HandleIdExhausted)
    ));
    assert!(matches!(
        allocate_id_from(&test_counter),
        Err(BindingError::HandleIdExhausted)
    ));
    assert_eq!(test_counter.load(Ordering::Acquire), 0);
}

#[test]
fn core_states_round_trip_with_appended_wire_values() {
    // Legacy values 0-4 are frozen; core states appended at 5-10,
    // with Cancelled shared at 4.
    let cases = [
        (wc_task_core::State::Queued, TaskState::Queued, 5),
        (wc_task_core::State::Claimed, TaskState::Claimed, 6),
        (wc_task_core::State::Reviewing, TaskState::Reviewing, 7),
        (wc_task_core::State::Approved, TaskState::Approved, 8),
        (
            wc_task_core::State::NeedsDecision,
            TaskState::NeedsDecision,
            9,
        ),
        (wc_task_core::State::Done, TaskState::Done, 10),
        (wc_task_core::State::Cancelled, TaskState::Cancelled, 4),
    ];
    for (core, shell, wire) in cases {
        assert_eq!(TaskState::from(core), shell);
        assert_eq!(shell.to_i32(), wire);
        assert_eq!(TaskState::try_from_i32(wire), Ok(shell));
        assert_eq!(shell.to_core(), Ok(core));
        assert_eq!(wc_task_core::State::try_from(shell), Ok(core));
    }
    assert_eq!(
        TaskState::try_from_i32(11),
        Err(BindingError::InvalidTaskState)
    );
}

#[test]
fn legacy_states_have_no_core_counterpart() {
    for legacy in [
        TaskState::Pending,
        TaskState::Running,
        TaskState::Succeeded,
        TaskState::Failed,
    ] {
        assert_eq!(legacy.to_core(), Err(BindingError::InvalidTaskState));
    }
    // Legacy wire values themselves are unchanged.
    assert_eq!(TaskState::Pending.to_i32(), 0);
    assert_eq!(TaskState::Running.to_i32(), 1);
    assert_eq!(TaskState::Succeeded.to_i32(), 2);
    assert_eq!(TaskState::Failed.to_i32(), 3);
}

#[test]
fn task_kinds_round_trip_with_stable_wire_values() {
    let cases = [
        (wc_task_core::Kind::Work, TaskKind::Work, 0),
        (wc_task_core::Kind::Review, TaskKind::Review, 1),
        (wc_task_core::Kind::Pack, TaskKind::Pack, 2),
    ];
    for (core, shell, wire) in cases {
        assert_eq!(TaskKind::from(core), shell);
        assert_eq!(wc_task_core::Kind::from(shell), core);
        assert_eq!(shell.to_i32(), wire);
        assert_eq!(TaskKind::try_from_i32(wire), Ok(shell));
    }
    assert_eq!(
        TaskKind::try_from_i32(3),
        Err(BindingError::InvalidArgument)
    );
}

#[test]
fn legal_transitions_delegate_to_core() {
    let handle = CoreHandle::new().expect("id available");
    // Creation row: only work tasks start into Queued.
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
            TaskKind::Work,
            Some(TaskState::Claimed),
            "submit_result (work, no reviewer)".into()
        ),
        Ok(TaskState::NeedsDecision)
    );
    assert_eq!(
        handle.validate_task_transition(
            TaskKind::Work,
            Some(TaskState::NeedsDecision),
            "decide_task done".into()
        ),
        Ok(TaskState::Done)
    );
    // Kind-specific rows keep their core meaning across the boundary.
    assert_eq!(
        handle.validate_task_transition(
            TaskKind::Review,
            Some(TaskState::Claimed),
            "release_task".into()
        ),
        Ok(TaskState::Cancelled)
    );
}

#[test]
fn illegal_transitions_return_structured_error() {
    let handle = CoreHandle::new().expect("id available");
    for (kind, from, action) in [
        (TaskKind::Review, None, "start_task"),
        (TaskKind::Work, Some(TaskState::Queued), "decide_task done"),
        (TaskKind::Work, Some(TaskState::Done), "claim_task"),
        (TaskKind::Pack, Some(TaskState::Queued), "no_such_action"),
    ] {
        let error = handle
            .validate_task_transition(kind, from, action.into())
            .expect_err("illegal transition");
        assert_eq!(error, BindingError::InvalidTransition);
        assert_eq!(error.code_i32(), 7);
    }
    assert_eq!(
        BindingErrorCode::from_i32(7),
        Ok(BindingErrorCode::InvalidTransition)
    );
    assert_eq!(
        BindingErrorCode::from_i32(10),
        Err(BindingError::InvalidArgument)
    );
    // Legacy shell states are rejected before the core table is read.
    assert_eq!(
        handle.validate_task_transition(
            TaskKind::Work,
            Some(TaskState::Pending),
            "claim_task".into()
        ),
        Err(BindingError::InvalidTaskState)
    );
}

#[test]
fn terminal_check_delegates_to_core() {
    let handle = CoreHandle::new().expect("id available");
    for state in [TaskState::Approved, TaskState::Done, TaskState::Cancelled] {
        assert_eq!(handle.is_terminal_task_state(state), Ok(true));
    }
    for state in [
        TaskState::Queued,
        TaskState::Claimed,
        TaskState::Reviewing,
        TaskState::NeedsDecision,
    ] {
        assert_eq!(handle.is_terminal_task_state(state), Ok(false));
    }
    assert_eq!(
        handle.is_terminal_task_state(TaskState::Failed),
        Err(BindingError::InvalidTaskState)
    );
}

#[test]
fn core_calls_reject_closed_handle() {
    let handle = CoreHandle::new().expect("id available");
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

#[test]
fn all_lists_are_complete_unique_and_contiguous() {
    // The ALL lists are the completeness contract: every variant appears
    // exactly once, in wire order, with no gaps a shell could fall into.
    for (index, state) in TaskState::ALL.iter().enumerate() {
        assert_eq!(state.to_i32(), index as i32);
        assert_eq!(TaskState::try_from_i32(index as i32), Ok(*state));
    }
    for (index, kind) in TaskKind::ALL.iter().enumerate() {
        assert_eq!(kind.to_i32(), index as i32);
        assert_eq!(TaskKind::try_from_i32(index as i32), Ok(*kind));
    }
    for (index, state) in HandleState::ALL.iter().enumerate() {
        assert_eq!(state.to_i32(), index as i32);
        assert_eq!(HandleState::try_from_i32(index as i32), Ok(*state));
    }
    for (index, code) in BindingErrorCode::ALL.iter().enumerate() {
        assert_eq!(code.to_i32(), index as i32);
        assert_eq!(BindingErrorCode::from_i32(index as i32), Ok(*code));
    }
    // Every BindingError maps to a distinct non-Ok code, and Ok has no
    // BindingError counterpart.
    let mut codes: Vec<i32> = BindingError::ALL.iter().map(|e| e.code_i32()).collect();
    codes.sort_unstable();
    codes.dedup();
    assert_eq!(codes.len(), BindingError::ALL.len());
    assert!(!codes.contains(&BindingErrorCode::Ok.to_i32()));
    for error in BindingError::ALL {
        assert_eq!(
            BindingErrorCode::from_i32(error.code_i32()),
            Ok(error.code())
        );
        assert!(!error.to_string().is_empty());
    }
}

#[test]
fn wire_parsers_reject_out_of_range_extremes() {
    for value in [i32::MIN, -1, 11, 42, i32::MAX] {
        assert_eq!(
            TaskState::try_from_i32(value),
            Err(BindingError::InvalidTaskState)
        );
    }
    for value in [i32::MIN, -1, 3, i32::MAX] {
        assert_eq!(
            TaskKind::try_from_i32(value),
            Err(BindingError::InvalidArgument)
        );
    }
    for value in [i32::MIN, -1, 2, i32::MAX] {
        assert_eq!(
            HandleState::try_from_i32(value),
            Err(BindingError::InvalidArgument)
        );
    }
    for value in [i32::MIN, -1, 10, i32::MAX] {
        assert_eq!(
            BindingErrorCode::from_i32(value),
            Err(BindingError::InvalidArgument)
        );
    }
}

#[test]
fn poisoned_lifecycle_mutex_maps_to_invalid_handle() {
    // A panic while holding the lifecycle lock must surface as a
    // structured error on every later call, never as a panic across the
    // FFI boundary or a silently half-closed handle.
    let handle = CoreHandle::new().expect("id available");
    handle.poison_lifecycle_for_test();
    assert_eq!(handle.handle_id(), Err(BindingError::InvalidHandle));
    assert_eq!(handle.state(), Err(BindingError::InvalidHandle));
    assert_eq!(handle.close(), Err(BindingError::InvalidHandle));
    assert_eq!(handle.health_check(), Err(BindingError::InvalidHandle));
    assert_eq!(
        handle.validate_task_transition(TaskKind::Work, None, "start_task".into()),
        Err(BindingError::InvalidHandle)
    );
}

#[test]
fn offer_mention_first_delivery_fresh_redelivery_duplicate() {
    let handle = CoreHandle::new().expect("id available");
    assert_eq!(
        handle.offer_mention("chan-1".into(), "msg-1".into(), "muse2".into()),
        Ok(true),
        "first delivery must be fresh"
    );
    assert_eq!(
        handle.offer_mention("chan-1".into(), "msg-1".into(), "muse2".into()),
        Ok(false),
        "re-delivery of the same triple must be a duplicate"
    );
    // A different seat or a different message is a distinct delivery.
    assert_eq!(
        handle.offer_mention("chan-1".into(), "msg-1".into(), "muse3".into()),
        Ok(true)
    );
    assert_eq!(
        handle.offer_mention("chan-1".into(), "msg-2".into(), "muse2".into()),
        Ok(true)
    );
    // The ledger is per handle: a new handle has seen nothing yet.
    let other = CoreHandle::new().expect("id available");
    assert_eq!(
        other.offer_mention("chan-1".into(), "msg-1".into(), "muse2".into()),
        Ok(true)
    );
}

#[test]
fn offer_mention_rejects_invalid_ids() {
    let handle = CoreHandle::new().expect("id available");
    for (channel_id, message_id, seat_id) in [
        ("", "msg-1", "muse2"),
        ("chan-1", "", "muse2"),
        ("chan-1", "msg-1", ""),
    ] {
        assert_eq!(
            handle.offer_mention(channel_id.into(), message_id.into(), seat_id.into()),
            Err(BindingError::InvalidArgument)
        );
    }
    // A rejected offer records nothing: the valid triple is still fresh.
    assert_eq!(
        handle.offer_mention("chan-1".into(), "msg-1".into(), "muse2".into()),
        Ok(true)
    );
}

#[test]
fn offer_mention_rejects_closed_handle() {
    let handle = CoreHandle::new().expect("id available");
    assert_eq!(
        handle.offer_mention("chan-1".into(), "msg-1".into(), "muse2".into()),
        Ok(true)
    );
    assert_eq!(handle.close(), Ok(()));
    assert_eq!(
        handle.offer_mention("chan-1".into(), "msg-2".into(), "muse2".into()),
        Err(BindingError::HandleClosed)
    );
    // Lifecycle errors win over argument errors on a closed handle.
    assert_eq!(
        handle.offer_mention(String::new(), String::new(), String::new()),
        Err(BindingError::HandleClosed)
    );
}

fn storage_temp_root(tag: &str) -> std::path::PathBuf {
    let root =
        std::env::temp_dir().join(format!("wc-bindings-storage-{tag}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&root);
    root
}

#[test]
fn storage_roundtrip_overwrite_delete_and_list() {
    let root = storage_temp_root("roundtrip");
    let handle = CoreHandle::new().expect("handle");
    // Not open yet: unavailable, so shells fall back to legacy storage.
    assert_eq!(
        handle.storage_get("kv".into(), "a".into()),
        Err(BindingError::StorageUnavailable)
    );
    assert_eq!(BindingError::StorageUnavailable.code_i32(), 8);
    handle
        .storage_open(root.to_string_lossy().into_owned())
        .expect("open");
    // Duplicate open conflicts and must not re-root the live store.
    assert_eq!(
        handle.storage_open(root.to_string_lossy().into_owned()),
        Err(BindingError::InvalidArgument)
    );
    assert_eq!(handle.storage_get("kv".into(), "a".into()), Ok(None));
    handle
        .storage_put("kv".into(), "a".into(), b"one".to_vec())
        .expect("put");
    handle
        .storage_put("kv".into(), "a".into(), b"two".to_vec())
        .expect("overwrite");
    handle
        .storage_put("kv".into(), "b".into(), vec![0, 255])
        .expect("put binary");
    assert_eq!(
        handle.storage_get("kv".into(), "a".into()),
        Ok(Some(b"two".to_vec()))
    );
    assert_eq!(
        handle.storage_list_keys("kv".into()),
        Ok(vec!["a".to_string(), "b".to_string()])
    );
    handle
        .storage_delete("kv".into(), "a".into())
        .expect("delete");
    handle
        .storage_delete("kv".into(), "a".into())
        .expect("delete absent is silent");
    assert_eq!(handle.storage_get("kv".into(), "a".into()), Ok(None));
    // A second handle on the same root sees the persisted value.
    let reopened = CoreHandle::new().expect("handle");
    reopened
        .storage_open(root.to_string_lossy().into_owned())
        .expect("reopen");
    assert_eq!(
        reopened.storage_get("kv".into(), "b".into()),
        Ok(Some(vec![0, 255]))
    );
    let _ = std::fs::remove_dir_all(&root);
}

#[test]
fn storage_invalid_arguments_and_closed_handle() {
    let root = storage_temp_root("invalid");
    let handle = CoreHandle::new().expect("handle");
    assert_eq!(
        handle.storage_open(String::new()),
        Err(BindingError::InvalidArgument)
    );
    assert_eq!(
        handle.storage_open("   ".into()),
        Err(BindingError::InvalidArgument)
    );
    handle
        .storage_open(root.to_string_lossy().into_owned())
        .expect("open");
    for (namespace, key) in [
        ("", "a"),
        ("kv", ""),
        ("kv", "a/b"),
        ("kv", ".."),
        ("kv", &"x".repeat(126)),
    ] {
        assert_eq!(
            handle.storage_put(namespace.into(), key.into(), b"v".to_vec()),
            Err(BindingError::InvalidArgument),
            "namespace={namespace:?} key={key:?}"
        );
    }
    handle.close().expect("close");
    assert_eq!(
        handle.storage_get("kv".into(), "a".into()),
        Err(BindingError::HandleClosed)
    );
    let _ = std::fs::remove_dir_all(&root);
}

#[test]
fn platform_classification_primitives_match_task_center_contract() {
    // The Android task center classifies platform statuses through
    // parse_task_state + is_terminal_task_state and guards claims with
    // validate_task_transition; pin that exact contract here.
    let handle = CoreHandle::new().expect("id available");
    let cases = [
        ("queued", TaskState::Queued, false),
        ("claimed", TaskState::Claimed, false),
        ("reviewing", TaskState::Reviewing, false),
        ("approved", TaskState::Approved, true),
        ("needs_decision", TaskState::NeedsDecision, false),
        ("done", TaskState::Done, true),
        ("cancelled", TaskState::Cancelled, true),
    ];
    for (name, state, terminal) in cases {
        assert_eq!(handle.parse_task_state(name.into()), Ok(state), "{name}");
        assert_eq!(handle.task_state_name(state), Ok(name.to_owned()), "{name}");
        assert_eq!(handle.is_terminal_task_state(state), Ok(terminal), "{name}");
    }
    // Invalid parameters: exact matching, no trimming or case folding,
    // and legacy shell vocabulary is not a core state.
    for name in ["", "QUEUED", " queued", "working", "completed", "bogus"] {
        assert_eq!(
            handle.parse_task_state(name.into()),
            Err(BindingError::InvalidTaskState),
            "{name:?}"
        );
    }
    // Normal claim, then the duplicate/conflict claim of the same task.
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
            TaskKind::Work,
            Some(TaskState::Claimed),
            "claim_task".into()
        ),
        Err(BindingError::InvalidTransition)
    );
    // Closed handle: every classification primitive fails explicitly.
    assert_eq!(handle.close(), Ok(()));
    assert_eq!(
        handle.parse_task_state("queued".into()),
        Err(BindingError::HandleClosed)
    );
    assert_eq!(
        handle.is_terminal_task_state(TaskState::Done),
        Err(BindingError::HandleClosed)
    );
    assert_eq!(
        handle.validate_task_transition(
            TaskKind::Work,
            Some(TaskState::Queued),
            "claim_task".into()
        ),
        Err(BindingError::HandleClosed)
    );
}

#[test]
fn signal_frame_handle_consume_and_closed_handle() {
    let handle = CoreHandle::new().expect("id available");
    let frame = handle
        .encode_signal_frame(
            "chan-1".into(),
            "msg-1".into(),
            "muse".into(),
            vec!["muse2".into()],
            1_700_000_000_000,
            1,
        )
        .expect("valid frame");
    let receipt = handle
        .consume_signal_frame(frame.clone(), "muse2".into())
        .expect("first consume");
    assert!(receipt.fresh);
    assert_eq!(receipt.seq, 1);
    // Byte-identical replay is rejected by sequence.
    assert_eq!(
        handle.consume_signal_frame(frame, "muse2".into()),
        Err(BindingError::InvalidArgument)
    );
    assert_eq!(handle.close(), Ok(()));
    assert_eq!(
        handle.encode_signal_frame(
            "chan-1".into(),
            "msg-2".into(),
            "muse".into(),
            vec!["muse2".into()],
            1,
            2,
        ),
        Err(BindingError::HandleClosed)
    );
    assert_eq!(
        handle.consume_signal_frame(vec![1, 2, 3], "muse2".into()),
        Err(BindingError::HandleClosed)
    );
}

#[test]
fn dedup_ledger_is_shared_across_offer_and_signal_frame_apis() {
    // One per-handle ledger: a delivery recorded through any
    // dedup entry point must never be reported fresh again
    // through another, in any call order.
    let handle = CoreHandle::new().expect("id available");
    let consume = |h: &CoreHandle, seq: u64, message_id: &str| {
        let frame = h
            .encode_signal_frame(
                "chan-1".into(),
                message_id.into(),
                "muse".into(),
                vec!["muse2".into()],
                1_700_000_000_000,
                seq,
            )
            .expect("valid frame");
        h.consume_signal_frame(frame, "muse2".into())
            .expect("consume frame")
            .fresh
    };
    // channel_dedup_offer first: signal-frame consume and
    // offer_mention of the same triple are duplicates.
    assert_eq!(
        handle.channel_dedup_offer("chan-1".into(), "msg-1".into(), "muse2".into()),
        Ok(ChannelDedupVerdict::Fresh)
    );
    assert!(!consume(&handle, 1, "msg-1"));
    assert_eq!(
        handle.offer_mention("chan-1".into(), "msg-1".into(), "muse2".into()),
        Ok(false)
    );
    // offer_mention first: channel_dedup_offer and consume of
    // the same triple are duplicates.
    assert_eq!(
        handle.offer_mention("chan-1".into(), "msg-2".into(), "muse2".into()),
        Ok(true)
    );
    assert_eq!(
        handle.channel_dedup_offer("chan-1".into(), "msg-2".into(), "muse2".into()),
        Ok(ChannelDedupVerdict::Duplicate)
    );
    assert!(!consume(&handle, 2, "msg-2"));
    // Signal-frame consume first: both offer APIs report the
    // same triple as already seen.
    assert!(consume(&handle, 3, "msg-3"));
    assert_eq!(
        handle.channel_dedup_offer("chan-1".into(), "msg-3".into(), "muse2".into()),
        Ok(ChannelDedupVerdict::Duplicate)
    );
    assert_eq!(
        handle.offer_mention("chan-1".into(), "msg-3".into(), "muse2".into()),
        Ok(false)
    );
    // A different consumer seat is a different delivery and
    // stays fresh; a distinct handle has its own ledger.
    assert_eq!(
        handle.offer_mention("chan-1".into(), "msg-3".into(), "muse3".into()),
        Ok(true)
    );
    let other = CoreHandle::new().expect("id available");
    assert_eq!(
        other.channel_dedup_offer("chan-1".into(), "msg-1".into(), "muse2".into()),
        Ok(ChannelDedupVerdict::Fresh)
    );
}
