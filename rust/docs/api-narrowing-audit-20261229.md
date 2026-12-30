# Public API narrowing / error unification audit (2026-12-29)

Base: `main` @ `19ee996cb8b400b07e88b1de8ef629e153f3577d` (error-unify and
the modular splits already merged; not redone here). Scope: the 9
production crates. `wc-integration-tests` is tests-only and exposes no
API. Device verification: NOT_RUN. No package built.

## Dependency dedup: already done elsewhere, not duplicated

`feat/wc-unsafe-deps-audit-20261229` @ `e86ae6fc44e4` is ahead of main
by 2 / behind by 0 and already moves every internal path dependency
(and `camino`) into `[workspace.dependencies]`, switching
`wc-integration-tests` and `wc-bindings` to `workspace = true`, plus an
unsafe/dependency audit CI gate. This branch therefore does not touch
any dependency declaration, so the two branches merge without
duplicating that work. On main today the only external dependency in
the workspace is `uniffi` (plus optional `camino` for bindgen); every
other crate is zero-dependency, and internal edges are
`wc-hand -> wc-audit`, `wc-bindings -> wc-task-core`,
`wc-task-server -> wc-task-core`.

## Error types: unified shape

Every public error type now has the same shape: `Debug` + `Display` +
`std::error::Error`, `Clone + PartialEq + Eq` wherever the payload
allows it (`wc-storage::StorageError` wraps `io::Error`, so it cannot
be `Clone`/`Eq`; it keeps `source()` chaining instead), and
`#[non_exhaustive]` so new variants/fields are not breaking changes:

| Crate | Error type(s) | Change |
| --- | --- | --- |
| wc-audit | `CheckpointError`, `DecodeError` | `#[non_exhaustive]` |
| wc-bindings | `BindingError`, `BindingErrorCode` | unchanged, see below |
| wc-channel | `SignalError` | `#[non_exhaustive]` |
| wc-gateway | `ValidationError` | `#[non_exhaustive]` |
| wc-hand | `HandError` | `#[non_exhaustive]` |
| wc-protocol | `Error` | `#[non_exhaustive]` + `TrailingBytes` (below) |
| wc-storage | `StorageError` | `#[non_exhaustive]` |
| wc-task-core | `StateParseError`, `TransitionError` | `#[non_exhaustive]`; `StateParseError.input` private + `input()` accessor |
| wc-task-server | `TaskError` | `#[non_exhaustive]` (fields already private) |

`wc-bindings` is the deliberate exception: `BindingError` /
`BindingErrorCode` are UniFFI-exported across the FFI boundary, where
the numeric codes are the append-only cross-language contract
(documented in `crates/wc-bindings/src/error.rs`); `#[non_exhaustive]`
there would fight the UniFFI derive and the generated Kotlin/Swift
surface for no gain.

### `decode_exact` trailing bytes were misclassified as `BadMagic`

`Frame::decode_exact` reported any surplus after a complete frame as
`Error::BadMagic([first two surplus bytes])` — including a surplus
that is itself a well-formed second frame starting with the valid
`WC` magic, which read as corruption. It now returns the new
`Error::TrailingBytes { extra }` (stable code 7, appended; codes
1..=6 unchanged), mirroring `wc-audit::DecodeError::TrailingBytes`.
`BadMagic` is reserved for a buffer whose frame header itself does
not start with the magic. Stream `Frame::decode` is unchanged.

## Public fields narrowed where they bypassed an invariant

Fields became `pub(crate)` with read-only accessors (the pattern
`wc-audit::AuditEntry` already used) only where a public field let
callers bypass a constructor invariant or desync internal state:

- `wc-gateway::Rule` — literal construction bypassed suffix
  normalization; `suffix()` / `action()` / `source()` accessors.
  `RuleAction` gained `Copy` (fieldless enum, like `RuleSource`).
- `wc-gateway::Decision` — output type only `decide()` should mint;
  `action()` / `matched_rule()` accessors.
- `wc-gateway::subscription::SubNode` — literal bypassed name
  trimming; `name()` / `latency_ms()` accessors.
- `wc-gateway::subscription::HealthState` — public fields allowed a
  zero threshold (constructor clamps to >= 1) and forged failure
  counts; `consecutive_failures()` / `failure_threshold()` accessors.
- `wc-gateway::subscription::SubscriptionGroup` — public `nodes`
  could be mutated without the parallel `health` vec, desyncing the
  index correspondence selection relies on; `name()` / `nodes()` /
  `strategy()` / `max_latency_ms()` accessors, growth only via
  `add_node()`.
- `wc-task-core::StateParseError` — only the parser mints it;
  `input()` accessor.

Deliberately left as public-field DTOs (no invariant to bypass;
validation happens at the consuming boundary): `GatewayConfig`
(plain switches), `wc-hand::Command` / `Target` (input DTOs checked
by `validate()` / the gate; own-app status is derived, never a
caller flag). All other crates already kept fields private behind
accessors, and all modules are private behind crate-root re-exports
except `wc-gateway::{subscription, validation}`, whose submodules
re-export a curated surface.

## Guardrails so the surface does not regrow

Workspace lints now also warn on `unreachable_pub` (a `pub` item not
reachable from the crate root) and `missing_debug_implementations`;
CI clippy runs with `-D warnings`, so both are hard gates there. The
three public types that lacked `Debug` gained it:
`UserRuleTable` (derive), `FileStore` (base path only), and
`MemoryStore` (namespace count only — stored values are never dumped
into logs).
