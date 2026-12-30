# wc-fuzz

Std-only mutational fuzz harness for every byte parser in the
workspace: `wc-protocol` frames, the `wc-audit` `WCA1` log, the
`wc-storage` `WCS1` envelope, the `wc-runtime` `WCM1` mention
layout, the `wc-runtime` frame-stream resync reader, the
`wc-task-server` `WCT1` whole-ledger snapshot, the
`wc-runtime` signal frame (protocol frame + sequence prefix +
`WCM1` record), and the `wc-runtime` `WCH1` persistent-hand
record (via `PersistentHand::open` slot arbitration), and the
`wc-runtime` `WCG1` persistent-gateway record (via
`PersistentGateway::open` slot arbitration).

It keeps a corpus pool (encoder-produced seeds, hand-shaped
corrupt variants, plus any regression files), mutates pool
entries, checks each mutant against the target's round-trip /
accounting invariants, and retains mutants that reach a new
outcome class. A panic or broken invariant is a crash: the CLI
writes the exact input as a `<target>--crash-*.bin` artifact
that can be dropped into `corpus/` and replayed forever.

```sh
cargo run -p wc-fuzz -- --corpus crates/wc-fuzz/corpus --iterations 20000
cargo run -p wc-fuzz -- --target protocol-frame --seed 0x5eed --iterations 100000
```

## Committed corpus

`corpus/` holds one `<target>--<label>.hex` file per seed
(hex text, so seeds survive text-only review; crash artifacts
may also land as raw `.bin`). Every one of the nine targets
keeps positive seeds plus labelled negative examples —
`malformed`, `truncated`, `oversized` and `future` (future
version/magic) — so each parser's rejection and resync paths
have a committed regression input, not only mutated ones.

Deterministic replay is the regression entry, and it does not
depend on cargo-fuzz/libFuzzer itself (nightly plus a new
dependency tree, excluded by the workspace audit gate; this
crate stays std-only on stable):

```sh
# Replay every committed corpus file twice and assert the
# same outcome class, per-target negative-class coverage,
# and no duplicate input per target:
cargo test -p wc-fuzz --test harness committed_corpus

# Full local gate for this crate:
cargo fmt --all -- --check
cargo clippy -p wc-fuzz --all-targets -- -D warnings
cargo test -p wc-fuzz

# Corpus replay plus bounded mutants, as CI runs it:
cargo run -p wc-fuzz -- --corpus crates/wc-fuzz/corpus --iterations 5000
```

Honest scope: not coverage-guided libFuzzer / cargo-fuzz (that
needs nightly plus a new dependency tree the audit gate
forbids); feedback is outcome-class novelty. Runs are
deterministic per seed, so CI replays the same mutants on
Linux, macOS and Windows. Real-device verification NOT_RUN.
