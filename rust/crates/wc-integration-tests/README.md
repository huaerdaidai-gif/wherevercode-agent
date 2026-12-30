# wc-integration-tests

Workspace-level cross-crate integration tests (tests only, no
production semantics, `publish = false`). Each chain exercises
public APIs across crate boundaries with positive and negative
cases; illegal input must surface as an explicit typed error
and must not poison the state a later valid input relies on.

Chains:

1. `wc-protocol` frame encode/decode -> `wc-channel` mention,
   wake, dedup ledger and per-channel sequence tracker.
2. `wc-task-core` state machine -> `wc-task-server` dispatch,
   claim/lease/heartbeat, submit and review verdict.
3. `wc-hand` execution -> `wc-audit` hash-chain verification
   -> restore, where an already-executed command stays denied.
4. `wc-storage` file persistence across reopen -> `wc-bindings`
   shell surface (handle lifecycle + transition validation).
5. `wc-gateway` pure decisions -> `wc-runtime`
   `PersistentGateway` over a real `wc-storage` `FileStore`
   -> restart, where user rules, node health and the
   round-robin cursor continue instead of resetting.

Concurrency/recovery and migration suites live alongside the
cross-crate chains in `tests/`.

Real-device verification: NOT_RUN.

License: Apache-2.0
