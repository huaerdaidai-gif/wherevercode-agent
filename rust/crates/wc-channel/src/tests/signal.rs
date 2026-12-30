//! signal unit tests (split from the former single tests.rs).

use super::super::*;
use super::mention;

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
