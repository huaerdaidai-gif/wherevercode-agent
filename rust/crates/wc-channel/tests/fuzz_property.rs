//! Deterministic fuzz/property targets for wc-channel.
//!
//! Complement to `property.rs` (sequence/dedup models): arbitrary
//! identifier fuzzing against every validating constructor, a
//! member-set model, mention-target validation, wake construction
//! and presence staleness. Fixed seeds replay the same corpus in CI;
//! no external fuzz/property dependency and no nightly toolchain.

use std::collections::HashSet;

use wc_channel::{
    DedupKey, MemberSet, MentionSignal, Presence, PresenceState, WakeEvent, WakeReason, MAX_ID_LEN,
    MAX_MENTION_TARGETS,
};

struct Rng(u64);

impl Rng {
    fn next(&mut self) -> u64 {
        let mut x = self.0;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        self.0 = x;
        x.wrapping_mul(0x2545_f491_4f6c_dd1d)
    }
    fn below(&mut self, bound: usize) -> usize {
        (self.next() % bound as u64) as usize
    }
    /// Mix of valid ids and ids broken in exactly the ways validation
    /// must reject: empty, whitespace/control, over-long.
    fn id(&mut self) -> String {
        match self.below(6) {
            0 => String::new(),
            1 => format!("seat {}", self.below(8)),
            2 => format!("seat\t{}", self.below(8)),
            3 => "x".repeat(MAX_ID_LEN + 1 + self.below(32)),
            _ => format!("seat-{}", self.below(8)),
        }
    }
    fn valid_id(&mut self) -> String {
        format!("seat-{}", self.below(8))
    }
}

fn id_is_valid(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= MAX_ID_LEN
        && !id.chars().any(|c| c.is_whitespace() || c.is_control())
}

#[test]
fn arbitrary_ids_never_panic_and_acceptance_matches_the_rule() {
    let mut rng = Rng(0xC4A1_0001_2026_1229);
    for _ in 0..2048 {
        let (channel, message, seat) = (rng.id(), rng.id(), rng.id());
        let expected = id_is_valid(&channel) && id_is_valid(&message) && id_is_valid(&seat);
        match DedupKey::new(channel.clone(), message.clone(), seat.clone()) {
            Ok(key) => {
                assert!(expected, "invalid triple accepted");
                assert_eq!(key.channel_id(), channel);
                assert_eq!(key.message_id(), message);
                assert_eq!(key.seat_id(), seat);
            }
            Err(_) => assert!(!expected, "valid triple rejected"),
        }
        let ts = rng.next() % 3; // includes zero
        let presence = Presence::new(seat.clone(), PresenceState::Online, ts);
        assert_eq!(presence.is_ok(), id_is_valid(&seat) && ts != 0);
    }
}

#[test]
fn mention_targets_follow_count_uniqueness_and_membership_rules() {
    let mut rng = Rng(0xC4A1_0002_2026_1229);
    for _ in 0..512 {
        let count = rng.below(MAX_MENTION_TARGETS + 4);
        let targets: Vec<String> = (0..count).map(|_| rng.valid_id()).collect();
        let unique: HashSet<&String> = targets.iter().collect();
        let expected = !targets.is_empty()
            && targets.len() <= MAX_MENTION_TARGETS
            && unique.len() == targets.len();
        let mention = MentionSignal::new(
            "chan-1",
            format!("msg-{}", rng.below(1024)),
            "seat-0",
            targets.clone(),
            1 + rng.next() % 1_000_000,
        );
        assert_eq!(mention.is_ok(), expected, "targets {targets:?}");
        if let Ok(mention) = mention {
            for seat in 0..8 {
                let seat = format!("seat-{seat}");
                assert_eq!(mention.mentions(&seat), targets.contains(&seat));
                // A wake exists exactly for named targets, and always
                // carries a dedup key naming that same seat.
                match WakeEvent::from_mention(&mention, &seat, 42) {
                    Ok(wake) => {
                        assert!(targets.contains(&seat));
                        assert_eq!(wake.seat_id(), seat);
                        assert_eq!(wake.reason(), WakeReason::Mention);
                        assert_eq!(wake.dedup_key().seat_id(), seat);
                    }
                    Err(_) => assert!(!targets.contains(&seat)),
                }
            }
        }
    }
}

#[test]
fn member_set_matches_hashset_model_under_random_join_leave() {
    let mut rng = Rng(0xC4A1_0003_2026_1229);
    let mut members = MemberSet::new(Vec::new()).unwrap();
    let mut model: HashSet<String> = HashSet::new();
    for _ in 0..2048 {
        let seat = rng.valid_id();
        if rng.below(2) == 0 {
            assert_eq!(members.join(&seat).is_ok(), model.insert(seat.clone()));
        } else {
            assert_eq!(members.leave(&seat).is_ok(), model.remove(&seat));
        }
        assert_eq!(members.len(), model.len());
        assert_eq!(members.is_empty(), model.is_empty());
        for probe in 0..8 {
            let probe = format!("seat-{probe}");
            assert_eq!(members.contains(&probe), model.contains(&probe));
        }
        // Mention validation passes exactly when every target is a member.
        let targets: Vec<String> = (0..1 + rng.below(4)).map(|_| rng.valid_id()).collect();
        let unique: HashSet<&String> = targets.iter().collect();
        if unique.len() == targets.len() {
            let mention =
                MentionSignal::new("chan-1", "msg-1", "seat-0", targets.clone(), 7).unwrap();
            assert_eq!(
                members.validate_mention(&mention).is_ok(),
                targets.iter().all(|t| model.contains(t))
            );
        }
    }
}

#[test]
fn presence_staleness_matches_saturating_age_model() {
    let mut rng = Rng(0xC4A1_0004_2026_1229);
    let states = [
        PresenceState::Online,
        PresenceState::Busy,
        PresenceState::Away,
        PresenceState::Offline,
    ];
    for _ in 0..2048 {
        let heartbeat = 1 + rng.next() % 1_000_000;
        let now = rng.next() % 1_000_000;
        let ttl = rng.next() % 10_000;
        let state = states[rng.below(states.len())];
        let presence = Presence::new("seat-1", state, heartbeat).unwrap();
        let expected_stale = now.saturating_sub(heartbeat) > ttl;
        assert_eq!(presence.is_stale(now, ttl), expected_stale);
        assert_eq!(
            presence.effective_state(now, ttl),
            if expected_stale {
                PresenceState::Offline
            } else {
                state
            }
        );
    }
}
