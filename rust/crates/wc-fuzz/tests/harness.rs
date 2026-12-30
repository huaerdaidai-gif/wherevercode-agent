//! The harness itself is tested like product code: seeds replay
//! clean, runs are deterministic, the mutator actually reaches
//! more than the seed outcome classes, and a corpus regression
//! input replays through the same path the CLI uses.

use wc_fuzz::{decode_hex, fuzz, run_once, seeds, FuzzConfig, Target};

fn short_config() -> FuzzConfig {
    FuzzConfig {
        seed: 0x5eed_2026_1230,
        iterations: 2_000,
        max_len: 1024,
    }
}

#[test]
fn every_seed_replays_clean() {
    for target in Target::all() {
        assert!(!seeds(target).is_empty(), "{} has no seeds", target.name());
        for seed in seeds(target) {
            run_once(target, &seed)
                .unwrap_or_else(|e| panic!("{} seed {seed:02x?}: {e}", target.name()));
        }
    }
}

#[test]
fn target_names_round_trip() {
    for target in Target::all() {
        assert_eq!(Target::from_name(target.name()), Some(target));
    }
    assert_eq!(Target::from_name("nope"), None);
}

#[test]
fn runs_are_deterministic_for_a_seed() {
    for target in Target::all() {
        let first = fuzz(target, short_config(), &[]).expect("clean run");
        let second = fuzz(target, short_config(), &[]).expect("clean run");
        assert_eq!(first, second, "{} run diverged", target.name());
        assert_eq!(first.iterations, 2_000);
    }
}

#[test]
fn mutation_reaches_beyond_the_seed_classes() {
    // Feedback is only worth having if mutants find outcome
    // classes the hand-written seeds did not: across all targets
    // the fuzzed class count must exceed the seed-only count.
    let mut seed_classes = 0usize;
    let mut fuzz_classes = 0usize;
    for target in Target::all() {
        let seed_only = fuzz(
            target,
            FuzzConfig {
                iterations: 0,
                ..short_config()
            },
            &[],
        )
        .expect("seed replay");
        seed_classes += seed_only.distinct_classes;
        fuzz_classes += fuzz(target, short_config(), &[])
            .expect("clean run")
            .distinct_classes;
    }
    assert!(
        fuzz_classes > seed_classes,
        "mutants found no new classes: seeds={seed_classes} fuzzed={fuzz_classes}"
    );
}

#[test]
fn extra_corpus_replays_and_joins_the_pool() {
    let regression = seeds(Target::ProtocolFrame)[3].clone();
    let report = fuzz(Target::ProtocolFrame, short_config(), &[regression])
        .expect("regression corpus replays clean");
    assert!(report.pool_len >= seeds(Target::ProtocolFrame).len());
}

#[test]
fn hex_corpus_decoding_is_strict() {
    assert_eq!(
        decode_hex("57 43\n01").expect("hex"),
        vec![0x57, 0x43, 0x01]
    );
    assert_eq!(decode_hex("").expect("empty"), Vec::<u8>::new());
    assert!(decode_hex("abc").is_err(), "odd digits must fail");
    assert!(decode_hex("zz").is_err(), "non-hex must fail");
}

/// Read the committed corpus in sorted (deterministic) order:
/// `(file name, target, decoded input)` per entry.
fn committed_corpus() -> Vec<(String, Target, Vec<u8>)> {
    let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("corpus");
    let mut paths: Vec<std::path::PathBuf> = std::fs::read_dir(&dir)
        .expect("corpus dir exists")
        .map(|entry| entry.expect("corpus entry").path())
        .collect();
    paths.sort();
    paths
        .into_iter()
        .map(|path| {
            let name = path
                .file_name()
                .expect("file name")
                .to_string_lossy()
                .into_owned();
            let (target_name, _) = name.split_once("--").expect("corpus naming");
            let target = Target::from_name(target_name).expect("known target");
            let input = if name.ends_with(".hex") {
                decode_hex(&std::fs::read_to_string(&path).expect("read hex")).expect("valid hex")
            } else {
                std::fs::read(&path).expect("read bin")
            };
            (name, target, input)
        })
        .collect()
}

#[test]
fn committed_corpus_files_replay() {
    // The corpus directory shipped in the repo must stay valid:
    // every file names a real target and replays without a crash,
    // deterministically (same outcome class on a second replay),
    // with no duplicate input per target.
    let corpus = committed_corpus();
    for (name, target, input) in &corpus {
        let first = run_once(*target, input)
            .unwrap_or_else(|e| panic!("corpus {name} broke an invariant: {e}"));
        let second = run_once(*target, input)
            .unwrap_or_else(|e| panic!("corpus {name} broke an invariant on replay: {e}"));
        assert_eq!(first, second, "corpus {name} replay is not deterministic");
    }
    for target in Target::all() {
        let mut inputs: Vec<&Vec<u8>> = corpus
            .iter()
            .filter(|(_, t, _)| *t == target)
            .map(|(_, _, input)| input)
            .collect();
        let total = inputs.len();
        inputs.sort();
        inputs.dedup();
        assert_eq!(
            inputs.len(),
            total,
            "{} corpus has a duplicate input",
            target.name()
        );
    }
    assert!(corpus.len() >= Target::all().len(), "corpus lost a target");
}

#[test]
fn committed_corpus_covers_negative_classes_per_target() {
    // Every target keeps committed negative examples for each
    // shape a parser must reject or resync past: malformed,
    // truncated, oversized and future-version inputs, labelled
    // in the file name so the coverage is reviewable as text.
    // This is the deterministic regression entry CI runs via
    // `cargo test`; it does not depend on cargo-fuzz/libFuzzer.
    let corpus = committed_corpus();
    for target in Target::all() {
        let labels: Vec<&str> = corpus
            .iter()
            .filter(|(_, t, _)| *t == target)
            .map(|(name, _, _)| name.as_str())
            .collect();
        assert!(
            labels.len() >= 5,
            "{} corpus shrank to {} files",
            target.name(),
            labels.len()
        );
        for class in ["malformed", "truncated", "oversized", "future"] {
            assert!(
                labels.iter().any(|name| name.contains(class)),
                "{} corpus has no {class} example: {labels:?}",
                target.name()
            );
        }
    }
}
