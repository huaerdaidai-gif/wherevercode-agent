//! dedup unit tests (split from the former single tests.rs).

use super::super::*;
use super::mention;

#[test]
fn duplicate_signal_is_idempotent_per_seat() {
    let m = mention();
    let mut ledger = DedupLedger::new();
    let key = m.dedup_key_for("muse2").unwrap();
    assert_eq!(ledger.offer(key.clone()), DedupVerdict::Fresh);
    // Same channel+message+seat re-delivered: duplicate, no re-fire.
    assert_eq!(ledger.offer(key), DedupVerdict::Duplicate);
    // Same message to another seat is a distinct delivery.
    assert_eq!(
        ledger.offer(m.dedup_key_for("muse3").unwrap()),
        DedupVerdict::Fresh
    );
    assert_eq!(ledger.len(), 2);
}

#[test]
fn dedup_key_fields_each_distinguish_deliveries() {
    let base = DedupKey::new("chan-1", "msg-1", "muse2").unwrap();
    let mut ledger = DedupLedger::new();
    assert_eq!(ledger.offer(base.clone()), DedupVerdict::Fresh);
    // Identical key again: duplicate.
    assert_eq!(ledger.offer(base), DedupVerdict::Duplicate);
    // Only the seat differs: a distinct delivery.
    assert_eq!(
        ledger.offer(DedupKey::new("chan-1", "msg-1", "muse3").unwrap()),
        DedupVerdict::Fresh
    );
    // Only the message differs: a distinct delivery.
    assert_eq!(
        ledger.offer(DedupKey::new("chan-1", "msg-2", "muse2").unwrap()),
        DedupVerdict::Fresh
    );
    // Only the channel differs: a distinct delivery.
    assert_eq!(
        ledger.offer(DedupKey::new("chan-2", "msg-1", "muse2").unwrap()),
        DedupVerdict::Fresh
    );
    assert_eq!(ledger.len(), 4);
}

#[test]
fn dedup_ledger_reregistration_is_idempotent() {
    let key = DedupKey::new("chan-1", "msg-1", "muse2").unwrap();
    let mut ledger = DedupLedger::new();
    assert!(ledger.is_empty());
    assert!(!ledger.contains(&key));
    assert_eq!(ledger.offer(key.clone()), DedupVerdict::Fresh);
    for _ in 0..3 {
        assert_eq!(ledger.offer(key.clone()), DedupVerdict::Duplicate);
        assert_eq!(ledger.len(), 1);
        assert!(ledger.contains(&key));
    }
}

#[test]
fn dedup_key_boundary_and_invalid_chars_per_field() {
    let at_limit = "x".repeat(MAX_ID_LEN);
    assert!(DedupKey::new(at_limit.clone(), at_limit.clone(), at_limit).is_ok());
    let over = "x".repeat(MAX_ID_LEN + 1);
    assert_eq!(
        DedupKey::new("c", over.clone(), "muse2"),
        Err(SignalError::IdTooLong("message_id"))
    );
    assert_eq!(
        DedupKey::new("c", "m", over),
        Err(SignalError::IdTooLong("seat_id"))
    );
    // Whitespace and control characters, in each field.
    assert_eq!(
        DedupKey::new("c", "msg 1", "muse2"),
        Err(SignalError::IdInvalidChars("message_id"))
    );
    assert_eq!(
        DedupKey::new("c", "m", "muse\t2"),
        Err(SignalError::IdInvalidChars("seat_id"))
    );
    assert_eq!(
        DedupKey::new("c\u{7}", "m", "muse2"),
        Err(SignalError::IdInvalidChars("channel_id"))
    );
    assert_eq!(
        DedupKey::new("c", "", "muse2"),
        Err(SignalError::EmptyId("message_id"))
    );
    assert_eq!(
        DedupKey::new("c", "m", ""),
        Err(SignalError::EmptyId("seat_id"))
    );
}

#[test]
fn replay_same_wake_accepted_once_then_duplicate() {
    let m = mention();
    let wake = WakeEvent::from_mention(&m, "muse2", 1_700_000_000_100).unwrap();
    let mut ledger = DedupLedger::new();
    // First delivery fires; every replay of the same wake is a
    // duplicate and leaves the ledger unchanged.
    assert_eq!(ledger.offer(wake.dedup_key().clone()), DedupVerdict::Fresh);
    for _ in 0..3 {
        assert_eq!(
            ledger.offer(wake.dedup_key().clone()),
            DedupVerdict::Duplicate
        );
        assert_eq!(ledger.len(), 1);
    }
}

#[test]
fn replay_verdicts_independent_of_delivery_order() {
    let keys: Vec<DedupKey> = ["muse2", "muse3"]
        .iter()
        .map(|seat| DedupKey::new("chan-1", "msg-1", *seat).unwrap())
        .collect();
    let mut forward = DedupLedger::new();
    let mut reverse = DedupLedger::new();
    for key in &keys {
        assert_eq!(forward.offer(key.clone()), DedupVerdict::Fresh);
    }
    for key in keys.iter().rev() {
        assert_eq!(reverse.offer(key.clone()), DedupVerdict::Fresh);
    }
    // Replaying the whole batch, in either order, is all
    // duplicates and both ledgers end in the same state.
    for key in keys.iter().rev() {
        assert_eq!(forward.offer(key.clone()), DedupVerdict::Duplicate);
    }
    for key in &keys {
        assert_eq!(reverse.offer(key.clone()), DedupVerdict::Duplicate);
    }
    assert_eq!(forward.len(), reverse.len());
    for key in &keys {
        assert!(forward.contains(key) && reverse.contains(key));
    }
}
