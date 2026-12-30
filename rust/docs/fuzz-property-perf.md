# Fuzz / property / performance targets

Deterministic, CI-runnable coverage for the pure core crates.
No new dependencies and no nightly toolchain: the suites use a
fixed-seed PRNG and the benches a std-only harness, so every run —
local or CI, Linux/macOS/Windows — replays exactly the same inputs
and a failure reproduces from the seed named in the test source.

This is deliberately not `cargo-fuzz`/libFuzzer (nightly-only,
coverage-guided, non-deterministic runtime) and not
proptest/criterion (new dependency trees for zero-dependency
crates). If coverage-guided fuzzing is wanted later, the seeded
invariants are the properties to port; the seeded suites stay as
the always-on CI gate.

## Mutational fuzz harness (`wc-fuzz`)

Above the seeded suites sits `crates/wc-fuzz`, a real mutational
harness with a corpus pool and feedback, still std-only and
deterministic per seed:

- Targets: every byte parser — `wc-protocol` frame decode, the
  `wc-audit` `WCA1` log, the `wc-storage` `WCS1` envelope, the
  `wc-runtime` `WCM1` mention layout, the `wc-runtime`
  frame-stream resync reader, the `wc-task-server` `WCT1`
  whole-ledger snapshot, and the `wc-runtime` signal frame
  (protocol frame + sequence prefix + `WCM1` record). Each target checks its round-trip
  / accounting invariants on every mutant, not just "no panic".
- Mutations: bit flips, byte set/arithmetic, truncation,
  extension, slice delete/duplicate, donor splice from another
  pool entry, dictionary-token insertion (the `WC`/`WCA1`/
  `WCM1`/`WCS1`/`WCT1` magics and extreme length shapes), and 4-byte
  length-field stomps.
- Feedback: a mutant that reaches a new outcome class (error
  variant / success shape) is retained in the pool, so later
  mutations build on inputs that got further into the parser.
  This is outcome-class novelty, not edge coverage — the honest
  limit of a stable-toolchain, zero-dependency harness.
- Corpus: encoder-produced seeds plus hand-shaped corrupt
  variants in code, and committed regression files in
  `crates/wc-fuzz/corpus/` (`<target>--<label>.hex`, or raw
  `.bin` crash artifacts). A crash writes the exact input as a
  `.bin` artifact; committing it into `corpus/` makes it a
  permanent regression seed. Unknown corpus names fail the run
  instead of being silently skipped.
- CI (`rust.yml`, Linux/macOS/Windows) replays the corpus and
  runs 5,000 mutants per target after the benches; the printed
  seed plus the corpus reproduces any crash exactly.

```sh
cargo run -p wc-fuzz -- --corpus crates/wc-fuzz/corpus --iterations 20000
cargo run -p wc-fuzz -- --target audit-log --seed 0x5eed --iterations 100000
```

## Fuzz / property suites

Run with the normal test suite; they are part of `cargo test`:

```sh
cargo test --workspace
cargo test -p wc-channel --test fuzz_property
```

Each crate carries one suite, no duplicated coverage:

| Crate | File | Properties |
|---|---|---|
| `wc-protocol` | `tests/property.rs`, `tests/fuzz_stream.rs` | frame round-trip; mutated/truncated/garbage inputs never panic or silently change; concatenated streams decode frame by frame; header fields classified exactly; `decode_exact` accepts only the exact frame |
| `wc-channel` | `tests/property.rs`, `tests/fuzz_property.rs` | sequence tracker and dedup ledger match their models; arbitrary ids accepted exactly when they satisfy the id rule; mention target count/uniqueness and wake-only-for-named-target; member set matches a `HashSet` model under random join/leave; presence staleness matches the saturating-age model |
| `wc-task-core` | `tests/property.rs` | random action sequences match the transition table; creation is only `start_task` for work; terminal states leave only via reopen/soft-delete; state wire names round-trip and mutations are rejected |
| `wc-storage` | `tests/property.rs` | `MemoryStore` and `FileStore` match a model under random ops, file store survives reopen; fuzzed namespace/key names accepted identically by both stores |
| `wc-gateway`, `wc-audit` | `tests/property.rs` | per-crate seeded properties (see each file) |

## Performance benches

`wc-protocol`, `wc-channel`, `wc-task-core` and `wc-storage` each
have `benches/perf.rs` (`harness = false`): fixed workloads, fixed
input bytes, a checksum asserted so the measured work cannot be
optimised away or silently change. Timing is printed as ns/op and
never asserted, so shared CI runners cannot flake the build;
compare numbers only on the same machine.

```sh
cargo bench -p wc-protocol -p wc-channel -p wc-task-core -p wc-storage --benches
WC_PERF_SCALE=10 cargo bench -p wc-protocol --bench perf   # longer local runs
```

Workloads: protocol encode/decode/CRC32 at 64 B / 1 KiB / 64 KiB
plus the garbage-rejection path; channel mention
construct+match, dedup offer, sequence observe, mention
validation against 64 members; task-core transition lookup,
state parse round-trip, encapsulated lifecycle and the illegal
transition path; storage memory put/get/list and file
put (temp-file + fsync + rename) / get in a private temp
directory that is removed afterwards.

CI (`.github/workflows/rust.yml`) runs the benches on Linux,
macOS and Windows after fmt/test/clippy/doc, as a smoke gate that
the targets build, run and keep their checksums.
