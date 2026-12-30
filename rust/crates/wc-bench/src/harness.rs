use std::hint::black_box;
use std::time::{Duration, Instant};

/// workload. The workload runs exactly `iters` operations and returns a
/// checksum of everything it produced.
#[derive(Debug)]
pub struct Bench {
    /// Stable benchmark name (used in reports; do not rename casually).
    pub name: &'static str,
    /// Default number of operations in one timed run.
    pub iters: u64,
    /// The workload: run `iters` operations, return an output checksum.
    pub run: fn(u64) -> u64,
}

/// Outcome of one timed benchmark run.
#[derive(Debug, Clone)]
pub struct BenchResult {
    /// Benchmark name, copied from [`Bench::name`].
    pub name: &'static str,
    /// Operations actually executed in the timed run.
    pub iters: u64,
    /// Wall time of the timed run (warmup excluded).
    pub elapsed: Duration,
    /// Checksum folded from the workload outputs.
    pub checksum: u64,
}

impl BenchResult {
    /// Mean nanoseconds per operation.
    pub fn ns_per_op(&self) -> f64 {
        if self.iters == 0 {
            return 0.0;
        }
        self.elapsed.as_nanos() as f64 / self.iters as f64
    }

    /// Operations per second.
    pub fn ops_per_sec(&self) -> f64 {
        let secs = self.elapsed.as_secs_f64();
        if secs <= 0.0 {
            return 0.0;
        }
        self.iters as f64 / secs
    }
}

/// Warm up, then time one benchmark at `iters` operations.
///
/// Warmup runs `iters / 100` operations (at least 1) so caches and
/// branch predictors are hot before the clock starts; warmup output is
/// black-boxed but not reported.
pub fn run_bench(bench: &Bench, iters: u64) -> BenchResult {
    let warmup = (iters / 100).max(1);
    black_box((bench.run)(warmup));
    let start = Instant::now();
    let checksum = black_box((bench.run)(iters));
    BenchResult {
        name: bench.name,
        iters,
        elapsed: start.elapsed(),
        checksum,
    }
}

/// Scale a default iteration count: `--quick` divides by ten (floor of
/// 1), full runs keep the default. Kept pure so it is unit-testable.
pub fn scaled_iters(default: u64, quick: bool) -> u64 {
    if quick {
        (default / 10).max(1)
    } else {
        default.max(1)
    }
}

