//! Boundary and negative cases: exact limits, error precedence,
//! and edge values that must be accepted or rejected precisely.

use wc_channel::{
    ChannelSequence, DedupKey, DedupLedger, DedupVerdict, MemberSet, MentionSignal, Presence,
    PresenceState, SequenceTracker, SignalError, WakeEvent, WakeReason, MAX_ID_LEN,
    MAX_MENTION_TARGETS,
};

fn mention_with(targets: Vec<String>) -> Result<MentionSignal, SignalError> {
    MentionSignal::new("chan-1", "msg-1", "muse", targets, 1_000)
}

#[test]
fn mention_exactly_max_targets_accepted() {
    let targets: Vec<String> = (0..MAX_MENTION_TARGETS)
        .map(|i| format!("seat-{i}"))
        .collect();
    let mention = mention_with(targets).unwrap();
    assert_eq!(mention.targets().len(), MAX_MENTION_TARGETS);
    assert!(mention.mentions("seat-63"));
    assert!(!mention.mentions("seat-64"));
}

#[test]
fn mention_target_count_checked_before_target_contents() {
    // One over the limit: the count error wins even when every
    // target is also individually invalid or duplicated.
    let targets = vec![String::new(); MAX_MENTION_TARGETS + 1];
    assert_eq!(mention_with(targets), Err(SignalError::TooManyTargets));
}

#[test]
fn mention_validation_precedence_is_pinned() {
    // Id fields before the timestamp, timestamp before targets.
    assert_eq!(
        MentionSignal::new("", "msg-1", "muse", vec![], 0),
        Err(SignalError::EmptyId("channel_id"))
    );
    assert_eq!(
        MentionSignal::new("chan-1", "msg-1", "muse", vec![], 0),
        Err(SignalError::ZeroTimestamp("sent_at_ms"))
    );
    // A duplicated target that is also invalid reports the
    // invalid id first (per-target order).
    assert_eq!(
        mention_with(vec!["bad seat".to_owned(), "bad seat".to_owned()]),
        Err(SignalError::IdInvalidChars("target_seat"))
    );
}

#[test]
fn id_length_limit_counts_bytes_not_chars() {
    // 'é' is two bytes: 64 of them sit exactly on the byte limit.
    let at_limit = "é".repeat(MAX_ID_LEN / 2);
    assert_eq!(at_limit.len(), MAX_ID_LEN);
    assert!(DedupKey::new(at_limit, "msg-1", "muse2").is_ok());
    let over = "é".repeat(MAX_ID_LEN / 2 + 1);
    assert_eq!(
        DedupKey::new(over, "msg-1", "muse2"),
        Err(SignalError::IdTooLong("channel_id"))
    );
}

#[test]
fn id_rejects_unicode_whitespace_and_del() {
    // Non-breaking space is whitespace; DEL is a control char.
    assert_eq!(
        DedupKey::new("chan\u{a0}1", "msg-1", "muse2"),
        Err(SignalError::IdInvalidChars("channel_id"))
    );
    assert_eq!(
        DedupKey::new("chan-1", "msg\u{7f}1", "muse2"),
        Err(SignalError::IdInvalidChars("message_id"))
    );
}

#[test]
fn presence_ttl_equality_is_not_stale() {
    let presence = Presence::new("muse2", PresenceState::Busy, 1_000).unwrap();
    // Age exactly equal to the TTL is still fresh; one ms past
    // the TTL is stale and reads offline.
    assert!(!presence.is_stale(1_500, 500));
    assert_eq!(presence.effective_state(1_500, 500), PresenceState::Busy);
    assert!(presence.is_stale(1_501, 500));
    assert_eq!(presence.effective_state(1_501, 500), PresenceState::Offline);
    // Zero TTL: fresh only at (or before) the heartbeat instant.
    assert!(!presence.is_stale(1_000, 0));
    assert!(presence.is_stale(1_001, 0));
    assert!(!presence.is_stale(999, 0));
}

#[test]
fn sequence_u64_max_is_accepted_then_replays_rejected() {
    let mut tracker = SequenceTracker::new();
    assert_eq!(tracker.last_seq("chan-1"), None);
    let max = ChannelSequence::new("chan-1", u64::MAX).unwrap();
    tracker.observe(&max).unwrap();
    assert_eq!(tracker.last_seq("chan-1"), Some(u64::MAX));
    assert_eq!(
        tracker.observe(&max),
        Err(SignalError::DuplicateSequence {
            channel_id: "chan-1".to_owned(),
            seq: u64::MAX,
        })
    );
    assert_eq!(
        tracker.observe(&ChannelSequence::new("chan-1", u64::MAX - 1).unwrap()),
        Err(SignalError::SequenceOutOfOrder {
            channel_id: "chan-1".to_owned(),
            last: u64::MAX,
            got: u64::MAX - 1,
        })
    );
    assert_eq!(tracker.last_seq("chan-1"), Some(u64::MAX));
    // Another channel is unaffected by the maxed-out one.
    tracker
        .observe(&ChannelSequence::new("chan-2", 1).unwrap())
        .unwrap();
}

#[test]
fn dedup_contains_does_not_record() {
    let key = DedupKey::new("chan-1", "msg-1", "muse2").unwrap();
    let mut ledger = DedupLedger::default();
    assert!(ledger.is_empty());
    assert!(!ledger.contains(&key));
    assert!(!ledger.contains(&key));
    assert_eq!(ledger.len(), 0);
    // Probing never records: the first offer is still fresh.
    assert_eq!(ledger.offer(key.clone()), DedupVerdict::Fresh);
    assert!(ledger.contains(&key));
}

#[test]
fn member_validation_reports_first_missing_target() {
    let mention = mention_with(vec!["ghost-1".to_owned(), "ghost-2".to_owned()]).unwrap();
    let members = MemberSet::new(vec!["muse".to_owned()]).unwrap();
    assert_eq!(
        members.validate_mention(&mention),
        Err(SignalError::TargetNotMember("ghost-1".to_owned()))
    );
    // Roster validation also reports in roster order.
    assert_eq!(
        MemberSet::new(vec!["muse2".to_owned(), String::new()]).unwrap_err(),
        SignalError::EmptyId("seat_id")
    );
}

#[test]
fn wake_from_mention_target_checked_before_timestamp() {
    let mention = mention_with(vec!["muse2".to_owned()]).unwrap();
    // A named seat with a zero timestamp: timestamp error.
    assert_eq!(
        WakeEvent::from_mention(&mention, "muse2", 0),
        Err(SignalError::ZeroTimestamp("issued_at_ms"))
    );
    // An unnamed seat is rejected as not-a-target even with a
    // zero timestamp: the target check runs first.
    assert_eq!(
        WakeEvent::from_mention(&mention, "muse3", 0),
        Err(SignalError::NotMentionTarget)
    );
    // Every wake reason constructs when the key matches.
    for reason in [
        WakeReason::Mention,
        WakeReason::TaskAssigned,
        WakeReason::ReworkRequested,
        WakeReason::ApprovalBlocked,
    ] {
        let key = DedupKey::new("chan-1", "msg-1", "muse2").unwrap();
        let wake = WakeEvent::new("muse2", reason, key, 1).unwrap();
        assert_eq!(wake.reason(), reason);
        assert_eq!(wake.issued_at_ms(), 1);
    }
}

#[test]
fn dedup_key_for_rejects_invalid_seat() {
    let mention = mention_with(vec!["muse2".to_owned()]).unwrap();
    assert_eq!(
        mention.dedup_key_for(""),
        Err(SignalError::EmptyId("seat_id"))
    );
    assert_eq!(
        mention.dedup_key_for("bad seat"),
        Err(SignalError::IdInvalidChars("seat_id"))
    );
}

#[test]
fn signal_error_display_messages_are_exact() {
    assert_eq!(
        SignalError::EmptyId("channel_id").to_string(),
        "channel_id must not be empty"
    );
    assert_eq!(
        SignalError::DuplicateSequence {
            channel_id: "chan-1".to_owned(),
            seq: 7,
        }
        .to_string(),
        "duplicate sequence 7 in channel chan-1"
    );
    assert_eq!(
        SignalError::SequenceOutOfOrder {
            channel_id: "chan-1".to_owned(),
            last: 9,
            got: 4,
        }
        .to_string(),
        "sequence 4 is out of order in channel chan-1 (last 9)"
    );
    assert_eq!(
        SignalError::TargetNotMember("muse3".to_owned()).to_string(),
        "mention target muse3 is not a channel member"
    );
    // SignalError is a std error, usable through Box<dyn Error>.
    let boxed: Box<dyn std::error::Error> = Box::new(SignalError::NoTargets);
    assert_eq!(boxed.to_string(), "mention must name at least one target");
}
