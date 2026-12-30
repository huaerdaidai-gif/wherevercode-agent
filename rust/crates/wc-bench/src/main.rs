//! `wc-bench` binary: run every benchmark and print a markdown table.
//!
//! Usage: `cargo run --release -p wc-bench [-- --quick]`
//! `--quick` runs 1/10 of the default iterations (smoke check that the
//! harness works; numbers from a quick run are noisier).
//!
//! Always benchmark in `--release`: a debug build measures the
//! optimiser's absence, not the code. The header line says which
//! profile produced the numbers so a pasted table cannot be mistaken
//! for a release result.

use std::process::ExitCode;

use wc_bench::{all_benches, run_bench, scaled_iters};

fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let quick = match args.as_slice() {
        [] => false,
        [flag] if flag == "--quick" => true,
        _ => {
            eprintln!("usage: wc-bench [--quick]");
            return ExitCode::from(2);
        }
    };

    let profile = if cfg!(debug_assertions) {
        "debug (WARNING: not representative, use --release)"
    } else {
        "release"
    };
    let parallelism = std::thread::available_parallelism()
        .map(|n| n.get().to_string())
        .unwrap_or_else(|_| "unknown".to_string());
    println!(
        "wc-bench: os={} arch={} profile={} available_parallelism={} quick={}",
        std::env::consts::OS,
        std::env::consts::ARCH,
        profile,
        parallelism,
        quick
    );
    println!();
    println!("| benchmark | iters | ns/op | ops/sec | checksum |");
    println!("|---|---:|---:|---:|---:|");
    for bench in all_benches() {
        let result = run_bench(&bench, scaled_iters(bench.iters, quick));
        println!(
            "| {} | {} | {:.1} | {:.0} | {:#018x} |",
            result.name,
            result.iters,
            result.ns_per_op(),
            result.ops_per_sec(),
            result.checksum
        );
    }
    ExitCode::SUCCESS
}
