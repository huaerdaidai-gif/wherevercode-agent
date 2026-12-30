use super::*;

fn mention() -> MentionSignal {
    MentionSignal::new(
        "chan-1",
        "msg-1",
        "muse",
        vec!["muse2".to_owned(), "muse3".to_owned()],
        1_700_000_000_000,
    )
    .unwrap()
}

#[test]
fn mention_normal_accessors_and_targets() {
    let m = mention();
    assert_eq!(m.channel_id(), "chan-1");
    assert_eq!(m.message_id(), "msg-1");
    assert_eq!(m.from_seat(), "muse");
    assert_eq!(m.targets(), ["muse2", "muse3"]);
    assert!(m.mentions("muse2"));
    assert!(!m.mentions("muse4"));
}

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
fn wake_from_mention_carries_matching_dedup_key() {
    let m = mention();
    let wake = WakeEvent::from_mention(&m, "muse2", 1_700_000_000_100).unwrap();
    assert_eq!(wake.seat_id(), "muse2");
    assert_eq!(wake.reason(), WakeReason::Mention);
    assert_eq!(wake.dedup_key().channel_id(), "chan-1");
    assert_eq!(wake.dedup_key().message_id(), "msg-1");
    assert_eq!(wake.dedup_key().seat_id(), "muse2");
}

#[test]
fn wake_from_mention_accepts_every_named_target() {
    let m = mention();
    for seat in ["muse2", "muse3"] {
        let wake = WakeEvent::from_mention(&m, seat, 1_700_000_000_100).unwrap();
        assert_eq!(wake.seat_id(), seat);
        assert_eq!(wake.dedup_key().seat_id(), seat);
    }
}

#[test]
fn wake_from_mention_rejects_seat_not_named() {
    let m = mention();
    // A seat the mention never named must not be woken by it.
    assert_eq!(
        WakeEvent::from_mention(&m, "muse4", 1_700_000_000_100),
        Err(SignalError::NotMentionTarget)
    );
    // The sender is not implicitly a target either.
    assert_eq!(
        WakeEvent::from_mention(&m, "muse", 1_700_000_000_100),
        Err(SignalError::NotMentionTarget)
    );
    // Empty seat id is not a target, not a panic.
    assert_eq!(
        WakeEvent::from_mention(&m, "", 1_700_000_000_100),
        Err(SignalError::NotMentionTarget)
    );
}

#[test]
fn wake_rejects_dedup_key_for_other_seat() {
    let key = DedupKey::new("chan-1", "msg-1", "muse3").unwrap();
    assert_eq!(
        WakeEvent::new("muse2", WakeReason::Mention, key, 1),
        Err(SignalError::IdInvalidChars("dedup_key.seat_id"))
    );
}

#[test]
fn presence_stale_heartbeat_reads_offline() {
    let p = Presence::new("muse2", PresenceState::Online, 1_000).unwrap();
    assert_eq!(p.effective_state(1_500, 1_000), PresenceState::Online);
    assert_eq!(p.effective_state(2_001, 1_000), PresenceState::Offline);
    // Clock skew: heartbeat ahead of now is fresh, not stale.
    assert!(!p.is_stale(500, 1_000));
}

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
fn seq(channel: &str, n: u64) -> ChannelSequence {
    ChannelSequence::new(channel, n).unwrap()
}

#[test]
fn sequence_strictly_increasing_with_gap_accepted() {
    let mut tracker = SequenceTracker::new();
    assert_eq!(tracker.last_seq("chan-1"), None);
    tracker.observe(&seq("chan-1", 1)).unwrap();
    tracker.observe(&seq("chan-1", 2)).unwrap();
    // A gap (lost message) must not wedge the channel.
    tracker.observe(&seq("chan-1", 10)).unwrap();
    assert_eq!(tracker.last_seq("chan-1"), Some(10));
}

#[test]
fn sequence_duplicate_rejected_and_tracker_not_advanced() {
    let mut tracker = SequenceTracker::new();
    tracker.observe(&seq("chan-1", 7)).unwrap();
    assert_eq!(
        tracker.observe(&seq("chan-1", 7)),
        Err(SignalError::DuplicateSequence {
            channel_id: "chan-1".to_owned(),
            seq: 7,
        })
    );
    assert_eq!(tracker.last_seq("chan-1"), Some(7));
    // The next in-order frame still passes after the rejection.
    tracker.observe(&seq("chan-1", 8)).unwrap();
}

#[test]
fn sequence_out_of_order_rejected_and_tracker_not_advanced() {
    let mut tracker = SequenceTracker::new();
    tracker.observe(&seq("chan-1", 7)).unwrap();
    assert_eq!(
        tracker.observe(&seq("chan-1", 3)),
        Err(SignalError::SequenceOutOfOrder {
            channel_id: "chan-1".to_owned(),
            last: 7,
            got: 3,
        })
    );
    assert_eq!(tracker.last_seq("chan-1"), Some(7));
    tracker.observe(&seq("chan-1", 8)).unwrap();
}

#[test]
fn sequence_historical_duplicate_distinguished_from_out_of_order() {
    let mut tracker = SequenceTracker::new();
    tracker.observe(&seq("chan-1", 1)).unwrap();
    tracker.observe(&seq("chan-1", 3)).unwrap();
    // 1 was accepted before: historical duplicate, not out of order.
    assert_eq!(
        tracker.observe(&seq("chan-1", 1)),
        Err(SignalError::DuplicateSequence {
            channel_id: "chan-1".to_owned(),
            seq: 1,
        })
    );
    // 2 was never accepted and is below last: plain out of order.
    assert_eq!(
        tracker.observe(&seq("chan-1", 2)),
        Err(SignalError::SequenceOutOfOrder {
            channel_id: "chan-1".to_owned(),
            last: 3,
            got: 2,
        })
    );
    // Rejected observations are not recorded as seen: retrying 2
    // is still out of order, never a duplicate.
    assert_eq!(
        tracker.observe(&seq("chan-1", 2)),
        Err(SignalError::SequenceOutOfOrder {
            channel_id: "chan-1".to_owned(),
            last: 3,
            got: 2,
        })
    );
    assert_eq!(tracker.last_seq("chan-1"), Some(3));
    tracker.observe(&seq("chan-1", 4)).unwrap();
}

#[test]
fn sequence_duplicate_window_is_bounded_and_evicted_replay_rejected() {
    let mut tracker = SequenceTracker::new();
    let total = MAX_TRACKED_SEQUENCES_PER_CHANNEL as u64 + 2;
    for n in 1..=total {
        tracker.observe(&seq("chan-1", n)).unwrap();
    }
    // Memory bound: only the window is retained, however many
    // sequences were accepted.
    assert_eq!(
        tracker.seen_by_channel["chan-1"].len(),
        MAX_TRACKED_SEQUENCES_PER_CHANNEL
    );
    // A recent historical duplicate is still a duplicate.
    assert_eq!(
        tracker.observe(&seq("chan-1", total - 1)),
        Err(SignalError::DuplicateSequence {
            channel_id: "chan-1".to_owned(),
            seq: total - 1,
        })
    );
    // The last accepted number is always retained.
    assert_eq!(
        tracker.observe(&seq("chan-1", total)),
        Err(SignalError::DuplicateSequence {
            channel_id: "chan-1".to_owned(),
            seq: total,
        })
    );
    // An evicted old replay is never accepted: it is rejected
    // as out of order because it is below the last accepted.
    assert_eq!(
        tracker.observe(&seq("chan-1", 1)),
        Err(SignalError::SequenceOutOfOrder {
            channel_id: "chan-1".to_owned(),
            last: total,
            got: 1,
        })
    );
    assert_eq!(tracker.last_seq("chan-1"), Some(total));
    tracker.observe(&seq("chan-1", total + 1)).unwrap();
    assert_eq!(
        tracker.seen_by_channel["chan-1"].len(),
        MAX_TRACKED_SEQUENCES_PER_CHANNEL
    );
}

#[test]
fn sequence_isolated_across_channels() {
    let mut tracker = SequenceTracker::new();
    tracker.observe(&seq("chan-1", 100)).unwrap();
    // Same number, and a much smaller number, in another channel
    // are unrelated positions: neither duplicate nor out of order.
    tracker.observe(&seq("chan-2", 100)).unwrap();
    tracker.observe(&seq("chan-2", 101)).unwrap();
    tracker.observe(&seq("chan-3", 1)).unwrap();
    assert_eq!(tracker.last_seq("chan-1"), Some(100));
    assert_eq!(tracker.last_seq("chan-2"), Some(101));
    assert_eq!(tracker.last_seq("chan-3"), Some(1));
}

#[test]
fn sequence_zero_and_invalid_channel_rejected() {
    assert_eq!(
        ChannelSequence::new("chan-1", 0),
        Err(SignalError::ZeroSequence)
    );
    assert_eq!(
        ChannelSequence::new("", 1),
        Err(SignalError::EmptyId("channel_id"))
    );
    assert_eq!(
        ChannelSequence::new("chan 1", 1),
        Err(SignalError::IdInvalidChars("channel_id"))
    );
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

#[test]
fn member_join_leave_and_mention_validation_happy_path() {
    let mut members = MemberSet::new(vec!["muse".to_owned(), "muse2".to_owned()]).unwrap();
    members.join("muse3").unwrap();
    assert!(members.contains("muse3"));
    assert_eq!(members.len(), 3);
    members.validate_mention(&mention()).unwrap();
    members.leave("muse3").unwrap();
    assert!(!members.contains("muse3"));
    // Rejoining after leaving is a fresh join, not an error.
    members.join("muse3").unwrap();
    members.validate_mention(&mention()).unwrap();
}

#[test]
fn member_duplicate_join_and_roster_rejected() {
    assert_eq!(
        MemberSet::new(vec!["muse2".to_owned(), "muse2".to_owned()]).unwrap_err(),
        SignalError::DuplicateMember("muse2".to_owned())
    );
    let mut members = MemberSet::new(vec!["muse2".to_owned()]).unwrap();
    assert_eq!(
        members.join("muse2"),
        Err(SignalError::AlreadyMember("muse2".to_owned()))
    );
    assert_eq!(members.len(), 1);
}

#[test]
fn member_leave_absent_and_invalid_seat_rejected() {
    let mut members = MemberSet::new(vec!["muse2".to_owned()]).unwrap();
    assert_eq!(
        members.leave("muse3"),
        Err(SignalError::NotMember("muse3".to_owned()))
    );
    assert_eq!(members.join(""), Err(SignalError::EmptyId("seat_id")));
    assert_eq!(
        members.join("muse 3"),
        Err(SignalError::IdInvalidChars("seat_id"))
    );
    assert_eq!(
        MemberSet::new(vec!["".to_owned()]).unwrap_err(),
        SignalError::EmptyId("seat_id")
    );
    assert_eq!(members.len(), 1);
}

#[test]
fn mention_target_who_left_or_never_joined_rejected() {
    // muse3 was a member when the mention was composed, then left.
    let mut members = MemberSet::new(vec![
        "muse".to_owned(),
        "muse2".to_owned(),
        "muse3".to_owned(),
    ])
    .unwrap();
    members.leave("muse3").unwrap();
    assert_eq!(
        members.validate_mention(&mention()),
        Err(SignalError::TargetNotMember("muse3".to_owned()))
    );
    // A target that never joined fails the same way.
    let partial = MemberSet::new(vec!["muse2".to_owned()]).unwrap();
    assert_eq!(
        partial.validate_mention(&mention()),
        Err(SignalError::TargetNotMember("muse3".to_owned()))
    );
}

#[test]
fn mention_into_empty_member_set_rejected() {
    let empty = MemberSet::new(vec![]).unwrap();
    assert!(empty.is_empty());
    assert_eq!(
        empty.validate_mention(&mention()),
        Err(SignalError::TargetNotMember("muse2".to_owned()))
    );
    let mut empty = empty;
    assert_eq!(
        empty.leave("muse2"),
        Err(SignalError::NotMember("muse2".to_owned()))
    );
}
