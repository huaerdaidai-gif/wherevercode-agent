# Dependency audit — syn deduplication

Date: 2026-12-30. Baseline: rust-lab `main`
`5ca27592ed81fad76543b654b5c768e49bdd53d5` (the lockfile and the
documents touched here are byte-identical to the earlier baseline
`2c6a816d41fa291069befb24d2b6735c7fb6554a` this work started from).
Scope: the Rust sandbox workspace only; real-device verification is
NOT_RUN.

## Finding

The resolved graph carried two `syn` versions at once:

- `syn 2.0.119`, pulled in by `askama_derive`, `scroll_derive`,
  `thiserror-impl`, `uniffi_checksum_derive` and `uniffi_macros`;
- `syn 3.0.12`, pulled in only by `serde_derive 1.0.230`.

`serde_derive` is the sole syn-3 consumer, and it arrives
transitively through `uniffi`/`camino`; no workspace crate depends on
`serde` directly, and the direct-dependency allowlist
(`docs/unsafe-dependency-audit.md`) forbids adding one just to pin a
version.

## Fix

Pin the serde family one patch release back in the committed
lockfile: `serde`, `serde_core` and `serde_derive`
`1.0.230` -> `1.0.228`. `serde_derive 1.0.228` requires `syn ^2`, so
`syn 3.0.12` leaves the graph entirely and only `syn 2.0.119`
remains. No crate code, manifest or public API changes; the graph
goes from 70 to 69 packages.

A lockfile-only pin is not durable while CI re-resolves: a fresh
resolve picks `serde_derive 1.0.230` again and syn 3 returns. So this
change also makes the lockfile authoritative:

- `Cargo.lock` is removed from `.gitignore` (it was already tracked;
  the ignore entry only invited drift);
- CI builds and tests with `--locked`, and the RustSec audit job
  audits the committed lockfile instead of running
  `cargo generate-lockfile` first.

## Trade-off, stated plainly

This holds serde one patch release behind the newest compatible
release. That is a deliberate, visible pin, not a silent freeze:
updating the lockfile (`cargo update`) will reintroduce syn 3 until
either the other proc-macro crates move to syn 3 or `serde_derive`
no longer needs it. Any future lockfile update must re-check
`cargo tree -d` for a syn duplicate and update this document in the
same commit. If a serde security fix lands in a release that still
requires syn 3, taking the fix (and the duplicate) wins over this
deduplication.
## Re-audit 2026-12-31 (main `b8194db9`)

Full duplicate check over the committed `Cargo.lock` (the
`cargo tree -d` equivalent available to this seat; local cargo
was NOT_RUN): 69 packages, zero names with more than one
version. The syn deduplication above still holds, and no other
duplicate version exists to remove without dropping a feature
or a public API, so no dependency was removed in this round.

Internal references are now uniform: `wc-runtime` joined
`[workspace.dependencies]`, and every internal crate reference
in `wc-bench`, `wc-fuzz`, `wc-runtime` and
`wc-integration-tests` switched from a direct `path = "../..."`
to `<crate>.workspace = true`, matching the crates that
already did. No `path = "../"` internal reference remains in
any member manifest. This is manifest-only: resolved versions,
features and public APIs are unchanged, so `Cargo.lock` is
unchanged.

Modularization in the same round (behaviour unchanged, public
API re-exported from each crate root): `wc-fuzz`'s 1008-line
`lib.rs` split into `types` / `seeds` / `runners` / `engine`,
and `wc-bench`'s 368-line `lib.rs` split into `harness` /
`workloads`. Both were the largest remaining `lib.rs` files
outside the `wc-runtime` / `wc-bindings` freeze.
