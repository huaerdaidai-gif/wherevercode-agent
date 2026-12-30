# wc-storage

Local storage abstraction layer. The `Store` trait has two
zero-dependency implementations: `MemoryStore` (in-memory) and
`FileStore` (on-disk). Keys and namespaces are validated and
hex-encoded so names cannot traverse paths; file writes use a
temporary file plus fsync plus rename for atomic replacement.
`MemoryStore` and `FileStore` accept exactly the same set of names.

Public surface: `Store`, `MemoryStore`, `FileStore`, `StorageError`,
plus the migration surface: `encode_envelope` / `decode_envelope`
(versioned `WCS1` envelope with an FNV-1a checksum over the legacy
raw payload), `migrate_namespace` / `rollback_namespace` (two-phase,
idempotent, resumable, byte-exact inverse), and `get_versioned` /
`put_versioned` for reading a mixed legacy/enveloped namespace and
writing new values already enveloped. Raw `Store` semantics are
unchanged; a value starting with `WCS` + an ASCII digit is the
reserved envelope prefix and fails closed instead of being guessed
at, so corrupt/unknown-version envelopes are never swallowed as
raw. A genuine legacy value colliding with that prefix migrates
losslessly via the explicit operator marking path
`migrate_namespace_marking_legacy` /
`rollback_namespace_marking_legacy` (identify the named key, verify
it is legacy raw out of band, re-run naming it; same marking rolls
back byte-for-byte and re-runs idempotently). See `src/migrate/`
module docs for the format and semantics.

The migration code is split by concern under `src/migrate/`
(envelope codec, error type, namespace migration/rollback, unit
tests); the public API and the `WCS1` byte format are unchanged by
that split. Reserved-prefix negative cases (near-miss magic,
unsupported versions, truncated/trailing/oversized lengths,
checksum corruption, fail-closed no-write behaviour) are covered
through the public API in `tests/wcs_negative.rs`.

Dependencies: none.

Real-device verification: NOT_RUN. Durability and behaviour on a real
phone filesystem (app sandbox, kill/restart) are not proven here.

License: Apache-2.0
