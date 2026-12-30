//! validation unit tests (split from the former single tests.rs).

use super::super::*;

#[test]
fn invalid_ids_rejected() {
    assert_eq!(
        DedupKey::new("", "msg-1", "muse2"),
        Err(SignalError::EmptyId("channel_id"))
    );
    assert_eq!(
        DedupKey::new("chan 1", "msg-1", "muse2"),
        Err(SignalError::IdInvalidChars("channel_id"))
    );
    let long = "x".repeat(MAX_ID_LEN + 1);
    assert_eq!(
        DedupKey::new(long, "msg-1", "muse2"),
        Err(SignalError::IdTooLong("channel_id"))
    );
    // Exactly at the limit is accepted.
    let at_limit = "x".repeat(MAX_ID_LEN);
    assert!(DedupKey::new(at_limit, "msg-1", "muse2").is_ok());
}

#[test]
fn invalid_mentions_rejected() {
    assert_eq!(
        MentionSignal::new("c", "m", "muse", vec![], 1),
        Err(SignalError::NoTargets)
    );
    assert_eq!(
        MentionSignal::new(
            "c",
            "m",
            "muse",
            vec!["muse2".to_owned(), "muse2".to_owned()],
            1
        ),
        Err(SignalError::DuplicateTarget)
    );
    let too_many: Vec<String> = (0..=MAX_MENTION_TARGETS)
        .map(|i| format!("seat-{i}"))
        .collect();
    assert_eq!(
        MentionSignal::new("c", "m", "muse", too_many, 1),
        Err(SignalError::TooManyTargets)
    );
    assert_eq!(
        MentionSignal::new("c", "m", "muse", vec!["muse2".to_owned()], 0),
        Err(SignalError::ZeroTimestamp("sent_at_ms"))
    );
}

#[test]
fn invalid_presence_and_wake_timestamps_rejected() {
    assert_eq!(
        Presence::new("muse2", PresenceState::Busy, 0),
        Err(SignalError::ZeroTimestamp("heartbeat_at_ms"))
    );
    let key = DedupKey::new("c", "m", "muse2").unwrap();
    assert_eq!(
        WakeEvent::new("muse2", WakeReason::TaskAssigned, key, 0),
        Err(SignalError::ZeroTimestamp("issued_at_ms"))
    );
}
