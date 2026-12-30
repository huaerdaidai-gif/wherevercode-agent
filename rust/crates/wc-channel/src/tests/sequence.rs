//! sequence unit tests (split from the former single tests.rs).

use super::super::*;
use super::seq;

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
        tracker.tracked_len("chan-1"),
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
        tracker.tracked_len("chan-1"),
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
