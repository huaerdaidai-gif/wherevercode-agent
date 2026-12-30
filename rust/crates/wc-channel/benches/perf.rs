//! Deterministic performance benchmarks for wc-channel.
//!
//! Std-only harness (`harness = false`, no criterion dependency):
//! fixed workloads and inputs, checksum asserted so measured work
//! cannot be optimised away. Timing is reported, never asserted,
//! so CI stays stable on shared runners. Scale iterations with
//! `WC_PERF_SCALE` (integer >= 1, default 1).

use std::hint::black_box;
use std::time::Instant;

use wc_channel::{
    ChannelSequence, DedupKey, DedupLedger, DedupVerdict, MemberSet, MentionSignal, SequenceTracker,
};

fn scale() -> u64 {
    std::env::var("WC_PERF_SCALE")
        .ok()
        .and_then(|value| value.parse().ok())
        .filter(|&value| value >= 1)
        .unwrap_or(1)
}

fn bench(name: &str, iterations: u64, mut run: impl FnMut(u64) -> u64) {
    let iterations = iterations * scale();
    black_box(run(0));
    let start = Instant::now();
    let mut checksum = 0u64;
    for i in 0..iterations {
        checksum = checksum.wrapping_add(run(i));
    }
    let elapsed = start.elapsed();
    assert_ne!(checksum, 0, "{name}: checksum must prove work happened");
    println!(
        "{name}: {iterations} iters, {:.1} ns/op, checksum {checksum:#018x}",
        elapsed.as_nanos() as f64 / iterations as f64
    );
}

fn main() {
    bench("channel mention construct+match 8 targets", 50_000, |i| {
        let targets: Vec<String> = (0..8).map(|seat| format!("seat-{seat}")).collect();
        let mention = MentionSignal::new(
            "chan-1",
            format!("msg-{i}"),
            "seat-0",
            targets,
            1_700_000_000_000 + i,
        )
        .unwrap();
        let key = mention.dedup_key_for("seat-3").unwrap();
        u64::from(mention.mentions(black_box("seat-3"))) + key.message_id().len() as u64
    });

    // Fresh keys each iteration: ledger growth is part of the cost,
    // bounded by the iteration count.
    let mut ledger = DedupLedger::new();
    let mut offered = 0u64;
    bench("channel dedup offer fresh", 50_000, |_| {
        offered += 1;
        let key = DedupKey::new("chan-1", format!("msg-{offered}"), "seat-1").unwrap();
        match ledger.offer(key) {
            DedupVerdict::Fresh => 1,
            DedupVerdict::Duplicate => 2,
        }
    });
    assert_eq!(ledger.len(), 50_000 * scale() as usize + 1);

    let mut tracker = SequenceTracker::new();
    let mut seq = 0u64;
    bench("channel sequence observe increasing", 50_000, |_| {
        seq += 1;
        let position = ChannelSequence::new("chan-1", seq).unwrap();
        tracker.observe(black_box(&position)).unwrap();
        position.seq()
    });

    let members = MemberSet::new((0..64).map(|seat| format!("seat-{seat}")).collect()).unwrap();
    let mention = MentionSignal::new(
        "chan-1",
        "msg-1",
        "seat-0",
        (0..8).map(|seat| format!("seat-{seat}")).collect(),
        1_700_000_000_000,
    )
    .unwrap();
    bench("channel validate mention vs 64 members", 50_000, |_| {
        members.validate_mention(black_box(&mention)).unwrap();
        members.len() as u64
    });
}
