# wc-bindings — FFI shell boundary

UniFFI boundary between the Rust core and the Android (Kotlin) / iOS
(Swift) shells. The iOS Xcode app and test targets link the
`WhereverCodeBindings.xcframework` and compile the generated Swift
bindings, and that wiring passes in Simulator CI. The Android app
compiles against the generated Kotlin bindings and calls the
channel/signal-frame surface in Android CI. Physical-device loading
remains **NOT_RUN**; nothing here has been packaged or deployed.

## Exported surface

- `CoreHandle` (UniFFI object): `new()`, `handle_id()`, `state()`,
  `is_closed()`, `close()`, `health_check()`, `echo_task_state_checked(i32)`,
  `validate_task_transition(kind, from, action)`,
  `is_terminal_task_state(state)`, `task_state_name(state)`,
  `parse_task_state(name)`, `queued_task(kind)`,
  `apply_task_transition(snapshot, action)`,
  `channel_mention_verdict(channel_id, message_id, from_seat, targets,
  sent_at_ms, seat_id)`, `channel_dedup_offer(channel_id, message_id,
  seat_id)`, `channel_sequence_observe(channel_id, seq)`,
  `encode_signal_frame(channel_id, message_id, from_seat, targets,
  sent_at_ms, seq)`, `consume_signal_frame(frame_bytes,
  consumer_seat)`.
  Lifecycle is mutex-serialized; a second `close()` returns
  `BindingError::AlreadyClosed`, use after close returns `HandleClosed`.
- `TaskSnapshot` (UniFFI record): a task `kind` + `state` pair copied by
  value in both directions (see Ownership below).
- `TaskState`, `TaskKind`, `HandleState`, `BindingErrorCode` enums with
  stable `i32` wire values (append-only; never renumber — generated
  bindings bake the numbers in).
- `BindingError` structured UniFFI error with `code()` / `code_i32()`.

### Core-backed task validation

`validate_task_transition` and `is_terminal_task_state` delegate to
`wc-task-core`, the single source of truth for the transition table;
this crate only maps wire values to and from the core types.
`validate_task_transition(kind, from, action)` takes `from = None` for
task creation (the `start_task` row) and returns the resulting state,
or `BindingError::InvalidTransition` (code 7, appended) for an illegal
(kind, from, action) triple. It validates only — it does not mutate
any task.

`TaskState` wire values: the original shell vocabulary keeps 0-4
(`Pending`, `Running`, `Succeeded`, `Failed`, `Cancelled`); the
`wc-task-core` states without a shell counterpart were appended as
5-10 (`Queued`, `Claimed`, `Reviewing`, `Approved`, `NeedsDecision`,
`Done`), with `Cancelled` (4) shared by both vocabularies. The legacy
variants have no core counterpart, so core-backed calls reject them
with `BindingError::InvalidTaskState` instead of guessing a mapping.
`TaskKind` mirrors the core kinds one-to-one (`Work` 0, `Review` 1,
`Pack` 2).

### Surface completeness matrix

Every `wc-task-core` capability and the `wc-channel` signaling
subset above are reachable from the shell; the other workspace
crates are deliberately not exposed yet. A crate crosses this
boundary only with its own shell contract (lifecycle, error mapping,
ownership), never by re-exporting its Rust API wholesale.

| Crate | Exposed | Notes |
| --- | --- | --- |
| `wc-task-core` | Yes, fully | `transition` → `validate_task_transition` / `apply_task_transition`; `is_terminal` → `is_terminal_task_state`; `State::as_str` / `State::parse` → `task_state_name` / `parse_task_state`; encapsulated `Task` → by-value `TaskSnapshot` (core has no rehydration constructor, so snapshots apply through the same transition table). `TransitionError` / `StateParseError` detail is not exported: the shell already holds the inputs, and echoing untrusted strings back would add a log-injection path. |
| `wc-audit` | No | Stateful append-only log with hash chain; needs a storage/lifecycle contract first. |
| `wc-channel` | Yes, signaling subset | Mention validation → `channel_mention_verdict`; dedup idempotency → `channel_dedup_offer`; per-channel sequence ordering → `channel_sequence_observe`; mention dedup via `CoreHandle::offer_mention` (one `DedupLedger` per handle/session). Dedup/sequence state is per-handle session state, explicitly bounded and fail-closed at the caps; presence/member/wake state is not exported yet. Validation failures map to `InvalidArgument` without echoing input. |
| `wc-runtime` | Partially | Frozen `WCM1` mention codec via `CoreHandle::mention_codec_roundtrip` (`encode_mention`/`decode_mention`). Signal frame (mention + per-channel sequence) via `CoreHandle::encode_signal_frame`/`consume_signal_frame`, consumed against the same bounded per-handle sequence state and dedup ledger. IO-bearing runtime types (executor host, TCP transport, persistent stores) are not exposed. |
| `wc-gateway` | Whole judgment block | Pure `decide` via `CoreHandle::gateway_decide`; iOS app gateway block (subscription link/Clash/base64 parsing, node validation/region, rule engine + text import, route/load-gate fail-closed, latency selection, failover health gate, subscription scheduling, switch log) via `gateway_ios_*`; core subscription-group selection/health/validation and user-rule validation/dedup via `gateway_core_group_apply` / `gateway_validate_user_rules` / `gateway_dedup_user_rules`. Node credentials cross only inside node configs the shell already holds; errors never echo them. Shells keep network/kernel/UI I/O and fall back to legacy Swift on binding failure. |
| `wc-hand` | No | Device-action gate; exposing it is a security decision for the shell, not a binding detail. |
| `wc-protocol` | No | Byte-frame codec; shells should not hand-roll frames until a message-level contract exists. |
| `wc-storage` | Partially | One `FileStore` per handle: `storage_open(root_path)` (shell sandbox directory, duplicate open conflicts) + `storage_get`/`storage_put`/`storage_delete`/`storage_list_keys`. Invalid namespace/key → `InvalidArgument`; not open or I/O failure → `StorageUnavailable` (legacy-path fallback). Migration/envelope surface is not exposed. |
| `wc-task-server` | No | Server-side service (leases, review, packs); not a shell capability. |

### Error mapping

One structured error (`BindingError`) crosses the boundary; every
variant has a stable, append-only wire code (`BindingErrorCode`).
`Ok = 0` is a wire value only and has no `BindingError` counterpart — a
successful call returns its value instead of an error.

| Code | Variant | Raised when |
| --- | --- | --- |
| 1 | `InvalidArgument` | Unknown `TaskKind`/`HandleState`/error-code wire value; unknown error codes map here lossily (treat as "unrecognised code", e.g. from a newer core). |
| 2 | `InvalidTaskState` | Unknown `TaskState` wire value, legacy shell state in a core-backed call, or a non-canonical state name. The offending input is never echoed. |
| 3 | `InvalidHandle` | Zero handle id, or the lifecycle mutex was poisoned by an earlier panic. Never a panic across the boundary. |
| 4 | `HandleClosed` | Any use of a closed handle. Lifecycle errors win over argument errors (fixed precedence). |
| 5 | `AlreadyClosed` | Second `close()`; exactly one concurrent `close()` succeeds. |
| 6 | `HandleIdExhausted` | Handle id space exhausted; ids are never reused or wrapped. |
| 7 | `InvalidTransition` | Illegal (kind, from, action) triple, including empty/oversized/NUL-bearing action strings. |
| 8 | `StorageUnavailable` | `wc-storage` not open on this handle, or its file I/O failed; shells fall back to the legacy storage path. Invalid storage namespace/key and duplicate `storage_open` are `InvalidArgument`. |

`handle_id()`, `state()` and `is_closed()` stay available after
`close()` by design, so a shell can log which handle it closed.

### Memory, ownership and threading

- The generated Kotlin/Swift `CoreHandle` object owns one
  reference-counted Rust handle. Keep it alive while calling it and let
  the generated bindings release it (Kotlin `close()`/`destroy()`,
  Swift deinit, per the generated code). No raw pointer crosses this
  boundary and the shell never frees Rust memory itself.
- Dropping the shell object without `close()` is safe (quiet release,
  no leak, no panic). `close()` is logical invalidation, not a memory
  operation: call it when later use must fail loudly instead of
  succeeding on a stale reference.
- Strings, enums and `TaskSnapshot` records are owned copies in both
  directions. The shell may keep returned values after the handle is
  closed or dropped, and mutating a shell-side snapshot never mutates
  Rust state; `apply_task_transition` returns the next snapshot and
  leaves the caller's copy unchanged.
- Methods may be called concurrently from multiple shell threads on
  the same handle; all of them serialize on the lifecycle mutex, so no
  call observes a half-closed handle. Distinct handles are fully
  independent.
- Input strings are consumed by value and validated exactly (no
  trimming or case folding). Hostile input (empty, oversized, embedded
  NUL, non-ASCII) is rejected with a structured error, never a panic.


## Crate types

`crate-type = ["cdylib", "staticlib", "rlib"]`:

| Type | Consumer |
| --- | --- |
| `cdylib` | Android `.so`, loaded by the generated Kotlin/JNA bindings |
| `staticlib` | iOS `.a`, linked into an XCFramework for the Swift bindings |
| `rlib` | Host `cargo test` / clippy and Rust consumers |

## Generating Kotlin / Swift bindings

Proc-macro scaffolding (`uniffi::setup_scaffolding!()`) embeds the
component metadata in the built library; generation reads it back in
library mode. Package/module names come from `uniffi.toml`
(Kotlin `com.wherevercode.bindings`, Swift module `WhereverCodeBindings`).

From the workspace root:

```sh
bash crates/wc-bindings/scripts/generate-bindings.sh
# -> target/bindings/kotlin, target/bindings/swift
```

Or step by step:

```sh
cargo build -p wc-bindings
cargo run -p wc-bindings --features bindgen --bin uniffi-bindgen -- \
  target/debug/libwc_bindings.so kotlin target/bindings/kotlin \
  crates/wc-bindings/uniffi.toml
```

The `bindgen` feature is off by default so shell builds do not compile
the bindgen dependency tree into the shipped library.

### Checking generated bindings carry the full surface

Generation succeeding only proves output is non-empty; it does not
prove every exported type, method and enum variant survived into both
languages. Run the consistency check after changing the surface:

```sh
bash crates/wc-bindings/scripts/check-bindings-consistency.sh
```

It regenerates Kotlin + Swift bindings from a host-built library and
fails, naming each missing declaration, if the exported surface is not
declared in either language. The check is structural, not a text
search: comments and string literals are stripped first, and each
item must appear as a declaration inside its own type's block — every
`CoreHandle` method in the generated interface/protocol, the
`TaskSnapshot` record fields `kind: TaskKind` and `state: TaskState`
with those exact types, every enum variant with its exact wire value,
and every `BindingError` variant. A name that only survives in a
comment, a string, or as part of a longer identifier does not count.
Add new exports to the script's declaration tables in the same change
that adds them to the Rust surface.

```sh
bash crates/wc-bindings/scripts/check-bindings-consistency.sh --self-test
```

The self-test proves the check can fail: it renames every checked
declaration to a longer identifier, and separately wraps every
checked declaration in a block comment, one at a time, and requires
the check to reject each mutated copy. CI runs the self-test on
Ubuntu. The consistency check itself does not compile the generated
bindings; separately, Apple CI emits a Swift module from them and
type-checks the shell example (see Cross-compile CI). Separately,
the iOS app/test targets link the XCFramework and generated Swift
bindings in Simulator CI; Android shell link and physical-device
loading remain **NOT_RUN** (see Verification status).

## Cross-compile CI

`.github/workflows/cross-compile.yml` builds the shell artifacts and
regenerates the bindings on every change to this crate or `wc-task-core`
(and on manual dispatch). It uploads each result as a workflow artifact:

| Job | Runner | Evidence |
| --- | --- | --- |
| `bindings-linux` | Ubuntu | Kotlin + Swift generation, FFI header/module map, and the structural surface check above (`check-bindings-consistency.sh`); `x86_64-unknown-linux-musl` and `aarch64-unknown-linux-gnu` release libraries |
| `android` | Ubuntu + NDK (`cargo-ndk`) | `libwc_bindings.so` for `arm64-v8a`, `armeabi-v7a`, `x86_64`, laid out as `jniLibs/<abi>/` |
| `apple` | macOS | `aarch64-apple-ios` device + simulator (`aarch64`/`x86_64`, lipo-merged) `staticlib`s packaged by `xcodebuild -create-xcframework` with the generated header/module map; `aarch64`/`x86_64-apple-darwin` dylibs; generated Swift compiled to a `WhereverCodeBindings` module (`swiftc -emit-module`) and the iOS shell example type-checked against it (`swiftc -typecheck`); this job itself does not link an app target or load a device — app-target Simulator link/test evidence comes from the iOS workflow |
| `windows` | Windows | `x86_64-pc-windows-msvc` release `wc_bindings.dll` |

Host `cargo test` on Linux/macOS/Windows stays in `rust.yml`
(`cargo test --workspace --locked`, which includes this crate). A
green cross-compile run proves the artifacts build and the bindings
generate for the current exported surface; by itself it does not
prove a shell loads them. iOS Simulator loading is proven separately
by the iOS workflow's Xcode Build & Simulator Tests job.

## Artifact symbol check and shell examples

Generation proves the bindings declare the surface; it does not prove
the built artifact exports the scaffolding symbols those bindings
link against. `scripts/check-artifact-symbols.sh` closes that gap
fail-closed: given built artifacts it requires the exact shell names
(`libwc_bindings.so` / `.a` / `.dylib`, `wc_bindings.dll`) and the
exported UniFFI symbols (`ffi_wc_bindings_uniffi_contract_version`,
the `ffi_wc_bindings_rustbuffer_*` allocator pair, and a
`uniffi_wc_bindings_checksum_*` entry). A missing file, unexpected
name, missing symbol tool, or missing symbol all fail; `--self-test`
proves the check can fail. `cross-compile.yml` runs it on the Linux,
Android, and Apple artifacts it builds.

The shell-side call sequence lives as contract examples in
`examples/shell/android/CoreHandleSmoke.kt` and
`examples/shell/ios/CoreHandleSmoke.swift`: construct `CoreHandle`,
health-check, queue a task snapshot, close explicitly, with
`BindingError` propagating (fail-closed). `tests/shell_examples.rs`
pins their existence and shape. In CI the generated Swift bindings
are compiled to a `WhereverCodeBindings` module with
`swiftc -emit-module`, and the Swift example is type-checked against
that module with `swiftc -typecheck`. Type-checking the examples is
not app linking: neither example file is itself linked into a shell
or app target, and this check does not link the
XCFramework/staticlib. The iOS app/test targets do link the
XCFramework and generated Swift bindings, exercised in Simulator
CI; physical-device loading remains **NOT_RUN**.

## Shell integration

- iOS: done in the Xcode project. The app and test targets link
  `WhereverCodeBindings.xcframework`, compile the generated Swift
  bindings, and call the Rust core through `RustCoreWiring`
  (fail-closed startup probe; fixed status code surfaced in the UI).
  This passes Xcode Build & Simulator Tests in CI. Physical-device
  loading is **NOT_RUN**, and no package has been produced or
  deployed from this wiring.
- Android: not yet done (**NOT_RUN**). Take the CI
  `jniLibs/<abi>/` `.so` files (or rebuild per ABI), add the
  generated Kotlin sources plus the JNA dependency, then call
  `CoreHandle()`.

## Verification status

- Host tests: `tests/shell_smoke.rs` (shell call order),
  `tests/core_surface.rs` (core-backed transition validation) and
  `tests/ffi_contract.rs` (surface completeness, error mapping,
  ownership/threading conventions); run with
  `cargo test -p wc-bindings`.
- Binding generation + consistency: `scripts/check-bindings-consistency.sh`
  regenerates Kotlin + Swift bindings from a host-built library and
  asserts the full exported surface is declared in both languages
  (methods in the interface/protocol, `TaskSnapshot` fields with exact
  types, enum variants with exact wire values, error variants;
  comments/strings stripped, so comment-only or longer-identifier
  mentions do not count). `--self-test` mutates every checked
  declaration (rename to a longer identifier; wrap in a comment) and
  requires each mutation to be rejected; CI runs it on Ubuntu.
- Cross-compilation: `cross-compile.yml` (see above) builds the
  Android/iOS/macOS/Windows/Linux artifacts and regenerates the
  bindings with the structural surface check; the run for a given
  head is the evidence, not this file.
- Artifact symbols: `scripts/check-artifact-symbols.sh` (with
  `--self-test`) verifies the built artifacts export the UniFFI
  scaffolding symbols under the exact shell artifact names; CI runs
  it on the Linux/Android/Apple artifacts. Symbol presence is not
  shell loading.
- iOS shell compile/link: the Xcode app and test targets link the
  XCFramework and compile the generated Swift bindings, and Xcode
  Build & Simulator Tests passes in CI (Simulator evidence only).
- Android shell compile/link: the Android app compiles against the
  generated Kotlin bindings and calls the channel/signal-frame
  surface from `RustChannelRules` (Android CI evidence only).
- Physical-device Android/iOS shell integration: **NOT_RUN** — no
  cross-compiled artifact has been loaded on a physical device.
  Simulator results must not be read as device verification. No
  package has been produced or deployed from this crate.
