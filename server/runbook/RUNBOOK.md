# Rollback runbook — WhereverCode platform database set

Scope: the four production databases are ONE coordinated set and are always
backed up and restored together:
`data/v5.db`, `data/awm/arbiter.db`, `data/awm/relay.db`, `data/awm/evidence.db`
(each with its `-wal`/`-shm` sidecars). Never overwrite a live database.

## Backup (the only default path: inside a deploy quiet window)

1. Announce the quiet window; stop all writers of the set:
   `systemctl stop wherevercode-platform.service` and confirm no process holds the
   files (`lsof data/v5.db data/awm/*.db` must be empty). The platform
   process is the only writer; bridges and seats never write the DBs.
2. Preserve the failure-point state first: move the CURRENT
   `v5.db{,-wal,-shm}` and `awm/*.db{,-wal,-shm}` set aside untouched as
   `backups/<timestamp>-pre/` — this set is evidence, never deleted here.
3. Run the coordinated backup (read-only sources, WAL-consistent copies):
   `python3 runbook/backup_set.py <server_dir>/data backups/<timestamp>-set <source_commit>`
   It writes the four copies plus `manifest.json` (per-db normalized
   sqlite_master schema SHA-256, file SHA-256, integrity result, paired
   source commit). All four `integrity` fields must read `ok`; otherwise
   stop and escalate — do not deploy.
4. Record the pairing: source commit <-> manifest. A restore is valid only
   against the manifest of the set it restores.

## Restore

1. Quiet window again; stop the service (step 1 above).
2. Isolate the current (failed) set exactly as in Backup step 2 — keep it.
3. Copy the chosen backup set into `data/` (db files only; delete any
   stray `-wal`/`-shm` in `data/` that do not belong to the restored set).
4. Verify before starting: run `PRAGMA integrity_check` on each restored
   db (must be `ok`) and compare each file's SHA-256 and schema SHA-256
   against the set's `manifest.json` (must match).
5. Start the service; smoke-test: health endpoint, one channel read,
   one task list read. Any mismatch or failed check = human adjudication
   before the service stays up; never auto-retry with another set.

Rehearsed 2026-11-30 on synthetic temporary databases only (backup,
manifest, restore, re-verify all passed); production was not touched.

## Stranded dispatch recovery (owner-invoked, not automatic)

A task whose persisted `tasks.dispatch_route` is `claim` can never be
acknowledged by an App instance. If one is nevertheless parked in state
`dispatched` with a still-`pending` row in `app_seat_dispatches` (the
pre-2026-11-30 creation path did this; example: task
00000000), it waits forever. Recovery is a deliberate operator action,
never part of the automatic sweep:

1. Confirm the candidates (read-only):
   `SELECT t.task_id, t.assignee_id, d.created_at FROM tasks t JOIN
   app_seat_dispatches d ON d.task_id=t.task_id WHERE t.state='dispatched'
   AND t.dispatch_route='claim' AND d.status='pending';`
2. Run `Store.recover_orphaned_dispatches()` (default grace window
   3600s: younger rows are left alone, they may still be in flight).
   It returns the recovered task ids, sets each task back to `queued`,
   marks its dispatch row `superseded`, and writes a
   `dispatch_recovered` task event as the audit trail.
3. App-routed tasks (`dispatch_route='app'`) are never recovered by
   this operation: their App may simply be offline. Handle those by
   hand, case by case.
