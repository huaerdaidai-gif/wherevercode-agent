//! Deterministic performance benchmarks for wc-protocol.
//!
//! Std-only harness (`harness = false`, no criterion dependency):
//! fixed workloads, fixed input bytes, checksum asserted so the
//! measured work cannot be optimised away or silently change.
//! Timing itself is reported, never asserted, so CI stays stable
//! on shared runners. Scale iterations with `WC_PERF_SCALE`
//! (integer >= 1, default 1).

use std::hint::black_box;
use std::time::Instant;

use wc_protocol::{crc32, Frame, MessageType};

fn scale() -> u64 {
    std::env::var("WC_PERF_SCALE")
        .ok()
        .and_then(|value| value.parse().ok())
        .filter(|&value| value >= 1)
        .unwrap_or(1)
}

fn bench(name: &str, iterations: u64, mut run: impl FnMut(u64) -> u64) {
    let iterations = iterations * scale();
    // Warm up once so first-touch costs stay out of the measurement.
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

fn payload(len: usize) -> Vec<u8> {
    (0..len).map(|i| (i * 31 + 7) as u8).collect()
}

fn main() {
    for len in [64usize, 1024, 65_536] {
        let frame = Frame::new(MessageType::Task, payload(len)).unwrap();
        let encoded = frame.encode();
        let iterations = if len > 4096 { 5_000 } else { 50_000 };
        bench(&format!("protocol encode {len}B"), iterations, |_| {
            let bytes = black_box(&frame).encode();
            u64::from(bytes[8]) + bytes.len() as u64
        });
        bench(&format!("protocol decode {len}B"), iterations, |_| {
            let (decoded, consumed) = Frame::decode(black_box(&encoded)).unwrap();
            assert_eq!(decoded.payload().len(), len);
            consumed as u64
        });
        let data = payload(len);
        bench(&format!("protocol crc32 {len}B"), iterations, |_| {
            u64::from(crc32(black_box(&data)))
        });
    }
    // Rejection path: garbage must stay cheap (no allocation blow-up).
    let garbage = payload(256);
    bench(
        "protocol decode garbage 256B",
        200_000,
        |_| match Frame::decode(black_box(&garbage)) {
            Ok((_, consumed)) => consumed as u64,
            Err(error) => u64::from(error.code()),
        },
    );
}
