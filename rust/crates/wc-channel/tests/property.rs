//! Deterministic property tests for wc-channel (seeded PRNG, no
//! external fuzz/property dependency): sequence tracking accepts
//! exactly the strictly-increasing observations per channel, and
//! the dedup ledger reports Fresh exactly once per key.

use std::collections::{HashMap, HashSet};

use wc_channel::{ChannelSequence, DedupKey, DedupLedger, DedupVerdict, SequenceTracker};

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
}

#[test]
fn sequence_tracker_matches_strictly_increasing_model() {
    let mut rng = Rng(0x1020_3040_5060_7080);
    let channels = ["chan-a", "chan-b", "chan-c"];
    let mut tracker = SequenceTracker::new();
    let mut last: HashMap<&str, u64> = HashMap::new();
    for _ in 0..2048 {
        let channel = channels[rng.below(channels.len())];
        let seq = 1 + rng.below(64) as u64;
        let position = ChannelSequence::new(channel, seq).unwrap();
        let expected_ok = last.get(channel).is_none_or(|&prev| seq > prev);
        assert_eq!(
            tracker.observe(&position).is_ok(),
            expected_ok,
            "{channel} seq {seq}"
        );
        if expected_ok {
            last.insert(channel, seq);
        }
    }
}

#[test]
fn dedup_ledger_fresh_exactly_once_per_key() {
    let mut rng = Rng(0x9080_7060_5040_3020);
    let mut ledger = DedupLedger::new();
    let mut seen: HashSet<(usize, usize, usize)> = HashSet::new();
    for _ in 0..2048 {
        let triple = (rng.below(4), rng.below(16), rng.below(4));
        let key = DedupKey::new(
            format!("chan-{}", triple.0),
            format!("msg-{}", triple.1),
            format!("seat-{}", triple.2),
        )
        .unwrap();
        let expected = if seen.insert(triple) {
            DedupVerdict::Fresh
        } else {
            DedupVerdict::Duplicate
        };
        assert_eq!(ledger.offer(key), expected);
    }
    assert_eq!(ledger.len(), seen.len());
}
