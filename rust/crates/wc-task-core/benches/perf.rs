//! Deterministic performance benchmarks for wc-task-core.
//!
//! Std-only harness (`harness = false`, no criterion dependency):
//! fixed workloads and inputs, checksum asserted so measured work
//! cannot be optimised away. Timing is reported, never asserted,
//! so CI stays stable on shared runners. Scale iterations with
//! `WC_PERF_SCALE` (integer >= 1, default 1).

use std::hint::black_box;
use std::time::Instant;

use wc_task_core::{transition, Kind, State, Task};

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

const KINDS: [Kind; 3] = [Kind::Work, Kind::Review, Kind::Pack];
const STATES: [State; 7] = [
    State::Queued,
    State::Claimed,
    State::Reviewing,
    State::Approved,
    State::NeedsDecision,
    State::Done,
    State::Cancelled,
];
const ACTIONS: [&str; 8] = [
    "claim_task",
    "report_progress",
    "release_task",
    "submit_result (work, reviewer set)",
    "withdraw_task",
    "reopen_task",
    "system: lease sweep",
    "not_a_real_action",
];

fn main() {
    // Mixed legal/illegal table lookups across every kind and state.
    bench("task-core transition lookup mixed", 200_000, |i| {
        let kind = KINDS[(i % 3) as usize];
        let from = STATES[(i % 7) as usize];
        let action = ACTIONS[(i % 8) as usize];
        match transition(kind, Some(from), black_box(action)) {
            Some(next) => next.as_str().len() as u64,
            None => 1,
        }
    });

    bench("task-core state parse+name round-trip", 200_000, |i| {
        let state = STATES[(i % 7) as usize];
        let parsed = State::parse(black_box(state.as_str())).unwrap();
        parsed.as_str().len() as u64
    });

    // Full encapsulated lifecycle slice: claim, progress, submit.
    bench("task-core task claim+progress+submit", 100_000, |_| {
        let mut task = Task::queued(Kind::Work);
        task.try_transition(black_box("claim_task")).unwrap();
        task.try_transition(black_box("report_progress")).unwrap();
        let next = task
            .try_transition(black_box("submit_result (work, reviewer set)"))
            .unwrap();
        assert_eq!(next, State::Reviewing);
        next.as_str().len() as u64
    });

    // Rejection path, including the owned error action string.
    bench("task-core task illegal transition", 100_000, |_| {
        let mut task = Task::queued(Kind::Review);
        let error = task
            .try_transition(black_box("decide_task done"))
            .unwrap_err();
        error.action().len() as u64
    });
}
