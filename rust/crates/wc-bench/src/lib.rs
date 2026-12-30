//! Std-only performance benchmarks for the workspace hot paths.
//!
//! Deliberately no criterion (or any external dependency): the harness is
//! `std::time::Instant` plus [`std::hint::black_box`], so it builds and
//! runs offline on every platform the workspace targets. The trade-off
//! versus criterion is statistical rigor — each benchmark reports one
//! timed run after a short warmup, so treat the numbers as
//! order-of-magnitude regression signals on a given machine, not as
//! publishable micro-benchmarks. Re-run on the same machine before and
//! after a change and compare `ns/op`.
//!
//! Run with:
//!
//! ```sh
//! cargo run --release -p wc-bench            # full iteration counts
//! cargo run --release -p wc-bench -- --quick # 1/10 iterations (smoke)
//! ```
//!
//! Every benchmark returns a checksum folded from its outputs; the
//! checksum is printed so the measured work cannot be optimised away

mod harness;
mod workloads;

pub use harness::{run_bench, scaled_iters, Bench, BenchResult};
pub use workloads::all_benches;
