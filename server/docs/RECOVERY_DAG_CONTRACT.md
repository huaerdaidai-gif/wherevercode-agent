# Recovery DAG contract

This document is the normative contract for the persistent recovery ledger and dependency DAG implemented by `taskflow.py`, `awm/store.py`, and `v5_platform.py`.

## State rules

- A task with no dependencies starts in `queued`.
- A task with one or more unfinished dependencies starts in `blocked` and cannot be claimed.
- A dependency reaching `done` or `approved` releases the dependent only when all dependencies are settled successfully.
- A dependency reaching `cancelled` cancels every not-yet-started downstream task, transitively.
- A claimed task owns a lease. A lease recovered after expiry returns the task to `queued` and clears the claimant and lease.
- Dependency creation rejects missing, cancelled, or cyclic dependencies; ordinary tasks retain the pre-DAG behavior.

## Transaction boundaries

`apply_event` is one atomic transaction. It records the external event, settles the source task row, and propagates the resulting DAG transition to downstream rows and the recovery ledger. If source settlement or propagation raises, the event, source update, downstream updates, and ledger writes all roll back; the connection remains usable for a later call.

Startup recovery runs before dispatch work is accepted. It reconciles persisted task rows, dependency edges, leases, and ledger state under the Store lock, committing each recovery pass atomically. Dispatch sweeps are skipped while recovery is failing.

## Idempotency rules

- An `event_id` is the durable idempotency key. Reapplying the same event is a no-op and does not change task versions, task events, or ledger rows.
- Repeating an identical terminal transition is a no-op. A conflicting terminal event for an already settled source is rejected with a conflict error and leaves all rows unchanged.
- Recovery is safe to run repeatedly: once persisted rows are reconciled, a subsequent pass reports zero changes and adds no duplicate ledger entries.
- The ledger and task event history survive closing the Store and opening a new Store on the same database file.

## Startup failure gate

If the initial recovery pass fails, the service is not ready. Health reports the recovery failure using a sanitized readiness signal, and dispatch/A2A message creation is rejected until a successful recovery makes the service ready again. Raw exception text is not exposed to anonymous callers.

## Verification

`test_recovery_dag.py` covers DAG transitions, atomic event settlement, duplicate events, restart recovery, the startup gate, and the composition sequence `apply_event -> persistence -> close Store -> new Store recover -> recover again`. The composition test also checks persisted state, ledger/task-event history, downstream release, and replay idempotency.
