# Wake queue poison-event recovery plan (2026-12-02)

## Scope and safety boundary

The requested queue-head defect is in the wake engine's pump and its `wake.db` event/audit state. The authorized repository for this work is `wherevercode-v5-platform`; it contains the platform-side wake adapter/outbox, but no pump implementation, wake-engine schema, or production `wake.db`. This branch therefore does not modify or inspect production engine files or data. The platform-side outbox already persists delivery failures and exposes `retry_failed`; this change adds regression coverage for explicit engine rejection being recorded rather than silently lost.

## Recommended engine-side correction

In the wake-engine repository, make the pump advance past a dispatch event that is permanently invalid in minimal-payload mode. Prefer a kind-aware payload builder for `dispatch` events where a valid canonical task envelope can be constructed. If validation still rejects an event, perform a single atomic transition to a terminal rejected/dead-letter state and append an audit record containing the event ID, kind, rejection reason, and timestamp. The pump must select only eligible queued events, so terminal rejected records remain auditable but cannot remain at the queue head. Do not delete or rewrite the idempotency key, slot assignment, or receipt for the rejected event.

The handler should distinguish permanent validation rejection from transient transport failure: permanent rejection is terminal and audited; transient delivery failure remains retryable with bounded/backoff behavior. Keep the existing public receipt shape and duplicate-ingest semantics unchanged. Do not repair production `wake.db` manually as part of this code change; the existing rejected event should remain available for an authorized, separately reviewed reconciliation.

## Required engine regression tests

1. Enqueue an invalid/minimal dispatch event followed by a valid event; pump once and verify the first event reaches terminal rejected state with one audit entry while the second event is delivered (no queue-head blockage).
2. Repeat ingestion with the original idempotency key and verify it does not create a second event or alter the original receipt.
3. Verify terminal rejection does not consume a delivery slot or mutate another event's slot/receipt.
4. Verify transient transport errors remain retryable and do not become permanent rejection.
5. Verify non-dispatch event kinds retain their existing payload construction and acknowledgement behavior.

## Platform-side behavior in this branch

The webhook outbox keeps one durable row per `(kind, target seat, source reference)`, skips seats without an engine registration, and records failed deliveries for retry. Existing App-seat outbox routing is unchanged. This branch lengthens channel-message claim leases to 180 seconds (with a bounded 600-second renewal window) and tests same-seat recovery after expiry; it does not change wake-engine queue state.
