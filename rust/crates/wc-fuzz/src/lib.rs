//! wc-fuzz: a std-only mutational fuzz harness for every byte parser
//! in the workspace.
//!
//! The seeded property suites in each crate replay fixed inputs.
//! This crate is the fuzzing layer above them: it keeps a corpus
//! pool, mutates pool entries (bit flips, arithmetic, truncation,
//! extension, slice delete/duplicate, donor splice and dictionary
//! token insertion), runs each mutant against a target parser with
//! its round-trip invariants, and retains mutants that reach a new
//! outcome class, so later mutations build on inputs that got
//! further into the parser. A panic or a broken invariant is a
//! crash: the exact input is returned to the caller, which writes
//! it out as a regression artifact that can be dropped back into
//! the corpus directory and replayed forever.
//!
//! Honest scope: this is not coverage-guided libFuzzer /
//! cargo-fuzz. That needs a nightly toolchain and a new external
//! dependency tree, which the workspace dependency audit gate deliberately
//! forbids for product crates. The feedback signal here is outcome-class
//! novelty (which error variant / success shape a mutant reached),
//! not edge coverage. Runs are deterministic for a given seed, so
//! CI replays exactly the same mutants on Linux, macOS and
//! Windows, and any crash reproduces from the seed plus the
//! artifact bytes. Real-device verification remains NOT_RUN.

mod engine;
mod runners;
mod seeds;
mod types;

pub use engine::{decode_hex, fuzz};
pub use runners::run_once;
pub use seeds::seeds;
pub use types::{Crash, FuzzConfig, FuzzReport, Target, DEFAULT_MAX_LEN, MAX_POOL};
