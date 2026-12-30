//! wc-task-server: task dispatch / claim / review service layer.
//!
//! Pure service-layer types + validation + an in-memory ledger, built on
//! top of [`wc_task_core`] (the shared state machine pinned by
//! `contracts/transitions.json`). No network IO and no model calls: a
//! host (MCP server / desktop host) maps its own transport onto
//! [`TaskService`] and persists the ledger through the versioned
//! `WCT1` snapshot codec ([`TaskService::to_snapshot_bytes`] /
//! [`TaskService::from_snapshot_bytes`]), which restores leases,
//! fencing epochs and both idempotency indexes after a restart.
//!
//! Scope (per `contracts/spec.md` v1):
//! - dispatch: `start_task` with channel-scoped idempotency;
//! - claim: assignee-only claim, rework reservation, holder re-claim,
//!   lease renewal (`heartbeat` / `report_progress` / re-claim);
//! - review flow: `submit_result` (work / review / pack misuse guards),
//!   `release_task`, `decide_task`, `withdraw_task`, `reopen_task`,
//!   `update_task` (content + reassign);
//! - lease sweep: expired claimed tasks return to `queued`, expired
//!   reservations are cleared, unclaimed pack tasks time out;
//! - fencing: `expected_version` + `attempt_id` checks in the contract
//!   order (stale_version before stale_attempt), epoch-scoped idempotency
//!   so a reopened task starts a fresh idempotency namespace.
//!
//! All record fields are private to the crate with read-only accessors; mutation goes
//! through validating service methods so invalid records cannot exist.
//! Wall-clock timestamps are `u64` epoch seconds supplied by the caller
//! (`now`), which keeps the layer deterministic and testable — the host
//! owns the real clock. Lease comparison is `lease_until < now` with no
//! extra grace constant, exactly as the contract pins it.

mod lease;
mod review;
mod service;
mod snapshot;
#[cfg(test)]
mod test_support;
mod types;

pub use service::TaskService;
pub use snapshot::{SnapshotError, SNAPSHOT_MAGIC};
pub use types::{
    state_label, ActionKey, AttachPage, DispatchKey, Evidence, Fence, Result, StartTask, TaskError,
    TaskEvent, TaskRecord, UpdateTask, Verdict, DEFAULT_MAX_ROUNDS, LEASE_SECONDS,
    MAX_DELIVERY_BYTES, MAX_DELIVERY_PAGES, MAX_GOAL_CHARS, MAX_IDEMPOTENCY_KEY_CHARS, MAX_ID_LEN,
    MAX_PAGE_CHARS, MAX_PROGRESS_CHARS, MAX_SUMMARY_CHARS, MAX_TITLE_CHARS, PACK_TIMEOUT_SECONDS,
};
