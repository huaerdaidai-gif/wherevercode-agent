//! Deterministic performance benchmarks for wc-storage.
//!
//! Std-only harness (`harness = false`, no criterion dependency):
//! fixed workloads and input bytes, checksum asserted so measured
//! work cannot be optimised away. Timing is reported, never
//! asserted, so CI stays stable on shared runners (the file-store
//! numbers include fsync and vary most). Scale iterations with
//! `WC_PERF_SCALE` (integer >= 1, default 1).

use std::hint::black_box;
use std::time::Instant;

use wc_storage::{FileStore, MemoryStore, Store};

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

fn value(len: usize) -> Vec<u8> {
    (0..len).map(|i| (i * 31 + 7) as u8).collect()
}

fn main() {
    let memory = MemoryStore::new();
    for len in [64usize, 4096] {
        let data = value(len);
        bench(&format!("storage memory put {len}B"), 50_000, |i| {
            let key = format!("key-{}", i % 1024);
            memory.put("bench", &key, black_box(data.clone())).unwrap();
            len as u64
        });
        bench(&format!("storage memory get {len}B"), 50_000, |i| {
            let key = format!("key-{}", i % 1024);
            let got = memory.get("bench", black_box(&key)).unwrap().unwrap();
            assert_eq!(got.len(), len);
            got.len() as u64
        });
    }
    bench("storage memory list 1024 keys", 1_000, |_| {
        memory.list_keys(black_box("bench")).unwrap().len() as u64
    });

    // File store in a private temp directory, removed afterwards.
    // Put includes temp-file write + fsync + rename by design.
    let base = std::env::temp_dir().join(format!("wc-storage-perf-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&base);
    let file = FileStore::new(&base).unwrap();
    let data = value(4096);
    bench("storage file put 4096B (fsync+rename)", 128, |i| {
        let key = format!("key-{}", i % 32);
        file.put("bench", &key, black_box(data.clone())).unwrap();
        data.len() as u64
    });
    bench("storage file get 4096B", 1_000, |i| {
        let key = format!("key-{}", i % 32);
        let got = file.get("bench", black_box(&key)).unwrap().unwrap();
        assert_eq!(got.len(), data.len());
        got.len() as u64
    });
    let _ = std::fs::remove_dir_all(&base);
}
