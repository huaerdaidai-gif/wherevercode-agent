# WhereverCode Rust Core

Rust workspace pulled back from the `wherevercode-rust-lab` sandbox
(main `0c681ca563627687fd25031b6eb9ef8f17498201`) into the main repo
under `rust/` with owner approval (2026-12-31). Real-device shell
linking/loading is still NOT_RUN; no app shell consumes these crates yet.

## Principle

**Rust everywhere it can go; native shell only where the OS forces it.**

- One Rust core shared by Android, iOS, macOS, Windows and Linux
- UI shells (SwiftUI / Compose / desktop) stay thin, no business logic
- WebSeat DOM scripts stay JavaScript
- Open source, self-hosted, user in control; API keys only as opt-in fallback

## Blueprint

```
┌─────────────────────────────────────────────────┐
│ Shells (thin, OS-forced only)                   │
│  Android Compose · iOS SwiftUI · Desktop        │
│  UI, permissions, notifications, WebView,       │
│  accessibility, Keychain/Keystore, lifecycle    │
├─────────────────────────────────────────────────┤
│ Rust Core (single source of business rules)     │
│  task state machine · channel/message protocol  │
│  dispatch/lease · approval · completion         │
│  audit events · identity/permissions · crypto   │
├──────────────┬──────────────┬───────────────────┤
│ Rust Hand    │ Rust Server  │ Adapters          │
│ device exec  │ MCP platform │ MCP/ACP, WebSeat  │
│ screen leg   │ channels     │ third-party agents│
├──────────────┴──────────────┴───────────────────┤
│ Network: local · LAN · cross-device relay       │
│ (three layers stay separate)                    │
└─────────────────────────────────────────────────┘
```

## Roadmap

| Stage | Work | Gate | Status |
|---|---|---|---|
| 0 | Sandbox repo, license, CI | — | ✅ |
| 1 | `wc-task-core` task state machine | contract fixtures, illegal transitions rejected | ✅ PR #1 |
| 2 | UniFFI bindings Android/iOS + async/lifecycle probe | both ends same results, package size measured | FFI surface + shell prep merged (`wc-bindings` staticlib/bindgen); binding generation + Android/iOS/macOS/Windows/Linux cross-compile artifacts in `cross-compile.yml`; shell link + real-device NOT_RUN |
| 3 | Graduate core into main repo `rust/`, dual-run | differential tests vs old implementation | workspace pulled back 2026-12-31 (owner-approved); dual-run and shell linking NOT_RUN |
| 4 | Rust Hand execution core | real device, screen-off, recovery, emergency stop | `wc-hand` decision core merged; real-device NOT_RUN |
| 5 | Rust Server, module by module | API/DB compatibility, lossless migration + rollback | `wc-task-server` / `wc-channel` / `wc-audit` / `wc-storage` / `wc-gateway` / `wc-protocol` merged as pure layers, `wc-runtime` adds the real-IO layer above them; no deployment, real-device NOT_RUN |
| 6 | Desktop shells (macOS/Windows/Linux) | one-command install | not started |

Identity, permissions and crypto enter the core only after stages 1–2
prove the FFI shape. Any stage touching data, tokens, pairing, channel
history or agent identity needs lossless migration and rollback, or it
does not start.

## Crates

| Crate | What | Dependencies |
|---|---|---|
| `wc-task-core` | Task state machine per `contracts/transitions.json`: pure transition table and validation, no IO | none |
| `wc-task-server` | Task dispatch / claim / review service layer: lease, fencing and idempotency over the state machine, plus the versioned `WCT1` whole-ledger snapshot codec (strict invariant-checked decode) | `wc-task-core` |
| `wc-channel` | Channel realtime signaling types: mention/wake/presence, dedup keys, sequence and membership validation, no IO | none |
| `wc-audit` | Append-only audit log hash chain: pure types, verification and checkpoints, no IO | none |
| `wc-hand` | Device-execution decision core: command validation, approval gate and emergency-stop latch, no device IO | `wc-audit` |
| `wc-storage` | Local storage abstraction: `Store` trait with in-memory and atomic file implementations, plus versioned-envelope migration/rollback for legacy raw values | none |
| `wc-gateway` | Outbound gateway rule engine: routing decisions, subscription node selection/failover and config validation, no network IO | none |
| `wc-protocol` | Agent wire protocol: framed messages (magic + version + type + length + payload) with CRC32 integrity | none |
| `wc-runtime` | Real-IO runtime: frame streams with corrupt-byte resync, persistent audit with backup-slot recovery, persistent task ledger (`WCT1` snapshots, generation-arbitrated two slots, diverged writers fail closed), persistent channel dedup, persistent hand engine (audit + anchor + emergency-stop latch as one `WCH1` two-slot record, intent durable before execution), persistent gateway state (config + user rules + subscription health/cursor as one `WCG1` two-slot record, mutation durable before visible), `WCM1` mention golden layout, channel signaling over `Signal` protocol frames (mention + sequence position) | `wc-protocol`, `wc-audit`, `wc-channel`, `wc-gateway`, `wc-hand`, `wc-storage`, `wc-task-server` |
| `wc-bench` | Std-only performance benchmarks for the hot paths above (protocol framing/CRC32, audit append/verify, task transition, memory storage, channel dedup, gateway decide); `cargo run --release -p wc-bench` | workspace crates only |
| `wc-fuzz` | Std-only mutational fuzz harness for every byte parser (protocol frame, `WCA1` audit, `WCS1` envelope, `WCM1` mention, frame-stream resync, `WCT1` task snapshot, signal frame, gateway record): corpus pool, dictionary/splice mutations, outcome-class feedback, crash artifacts replayed as regression seeds; deterministic per seed, not coverage-guided libFuzzer | workspace crates only |
| `wc-bindings` | UniFFI FFI boundary for the Android and iOS shells: task state, stable error codes and handle lifecycle | `uniffi` 0.28, `wc-task-core`; `camino` 1 bindgen-only (optional) |

Workspace conventions: shared `version` / `edition` / `license` /
`rust-version` live in the root `Cargo.toml` `[workspace.package]`,
shared dependencies in `[workspace.dependencies]`, and every crate
inherits `[workspace.lints]` (`unsafe_code = "forbid"`).
`scripts/audit-unsafe-deps.py` (run in CI on Ubuntu) fails the build if
the unsafe lint or its inheritance drops, if hand-written `unsafe`
appears under `crates/` (workspace members must resolve inside
`crates/`; escaping members, symlinks, target paths, and
`include!`/`#[path]`/`cfg_attr` path redirections fail closed), or if
a direct external
dependency outside
the audited allowlist (`uniffi`, bindgen-only `camino`) is added; see
`docs/unsafe-dependency-audit.md`.

## Build

```sh
python3 scripts/audit-unsafe-deps.py
python3 -m unittest discover -s scripts -p 'test_*.py'
cargo fmt --all -- --check
cargo test --workspace
cargo clippy --workspace --all-targets -- -D warnings
RUSTDOCFLAGS="-D warnings" cargo doc --workspace --no-deps
cargo bench -p wc-protocol -p wc-channel -p wc-task-core -p wc-storage --benches
cargo run -p wc-fuzz -- --corpus crates/wc-fuzz/corpus --iterations 5000
```

CI runs all of these on Linux, macOS and Windows (`rust.yml`). The
seeded fuzz/property suites and the deterministic perf benches are
described in [docs/fuzz-property-perf.md](docs/fuzz-property-perf.md).
`cross-compile.yml` additionally regenerates the UniFFI Kotlin/Swift
bindings (with the structural surface check) and cross-compiles
`wc-bindings` for Android, iOS, macOS, Windows and Linux targets,
uploading the artifacts; no shell links them yet and on-device
verification is NOT_RUN.

## Rules

- Public material only. No tokens, private channel data, device config.
- Contract source of truth: main repo `contracts/task-dispatch/`;
  copies here record SHA-256 in `contracts/CONTRACT_HASHES.txt`.
- No third-party functional source reuse; libraries as dependencies only.
- CI green is not delivery: real-device verification, NOT_RUN listed.
- A module graduates only after tests, external review, owner approval.

Apache-2.0

## Documentation

Architecture, API surface, migration/pullback plan and the full
remaining-work checklist live in [`docs/`](docs/README.md).
Pullback exception: the owner approved pulling this workspace into the main repo on 2026-12-31 before the checklist reached 100%. That approval does not mean the 100% gate is satisfied; real-device and dual-run gates remain unpassed and still apply before shell linking — see `docs/migration-and-pullback.md`.
Real-device verification: NOT_RUN. No package has been shipped.

<!-- pullback CI trigger: rust.yml push run -->
