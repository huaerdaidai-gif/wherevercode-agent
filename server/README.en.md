# WhereverCode Platform Server — private baseline

Production source of the WhereverCode platform server (MCP over HTTPS:
channels, tasks, claims, seat presence). **Private repository. Never make
public without a fresh sanitization review** — code comments and argparse
defaults contain operational details (production host/IP in the header
docstring, absolute deployment paths as defaults).

[简体中文](README.md) · [English](README.en.md) · [日本語](README.ja.md)

## Baseline

- Baseline date: 2026-11-30 (work order WC-CH-00 / WO-01)
- Source of truth copied from: the production deployment directory
  (its path is operator-chosen; the live directory itself is not a git
  checkout; this repo is the version-controlled baseline)
- Baseline anchor: the initial commit of this repository (the connector
  used for the first push cannot create tags; the commit SHA is the
  baseline identifier)

## Source files and SHA-256 at baseline (identical to production)

| file | sha256 |
|---|---|
| platform.py | f13fa82e8ea0a0f3df5a5e39ffe6f3c469df23e1268f6873383a83bf7f8ab59a |
| oauth.py | 66efb72f10460cd0205731b403109b6438af70f89afa4910dae7199ae6dcc737 |
| seats.py | fc530bdb6c949fcf95a93c731710d1778205df7eb9da51c1cb7a736bcd0bebb6 |
| admin.py | e5ecfc9b9418b75f7a03cef303e526600baa0c3dda5a0d9d7fe5587e7900dafb |
| p4_dispatch.py | fecb447afedfd5b6bf6aa45b38044f57f4732fea6aacca1400e9b4478b7db235 |
| test_platform.py | ce7cc70d8b616f548ebb301b64003b654a434bebe4aca4f42bab1514345e2cf9 |
| test_no12.py | e32324f0e27d20a1f662b97d651d38da69e396a7315ab165d2c495f159797324 |
| awm/__init__.py | 967a03fbe6e3e20bc498c2932dac113a0ad226ff64401bcd227b7714a9ef8e3b |
| awm/keys.py | 314c1e39aaa84ea5ea2bacb5d74cd18f54edd36612bca0e519c1fdffbfac6da7 |
| awm/store.py | 33c4b108c584bff15e16588c23c5feec6d8687bca6da4652cc94b2cb0816bc0f |
| awm/relay.py | f227085acecb1155069a2039acaa2f1faef36d51acbfc2f5144228b322f8cb12 |
| awm/evidence.py | d839ed0a15236aa0072ab9b44b27bab7f7acabc1a8b0d19a74d93cc42e154104 |
| awm/statemachine.py | 1dc5fe9bd7e2acc994774f87cb705cfa20672ea46b5d42ef788d6b9e85ce35 |
| awm/platform_adapter.py | 156dfd74b399efc2facd7ecc2a9338231855a893ae52b7e170bc7fe16162ab73 |

## Never commit

`data/` (SQLite DB + WAL), `certs/` (TLS key/cert), `__pycache__/`,
`*.bak-*` backups, `backups/`, `.deploy-*/` snapshots. See `.gitignore`.

## Sanitization review (2026-11-30, before first commit)

Keyword scan (SECRET/TOKEN/PASSWORD/API_KEY/PRIVATE_KEY/BEARER) hit 9
locations; all classified without reading values, then verified by masked
context: 8 are code references (names/logic), 1 (platform.py L116) is a
token-format regex definition. Full-pattern scan (IPs, emails, long
hex/base64-like strings, absolute paths) found only: a numeric constant
misread as hex, a documentation example address, argparse defaults and
header usage examples. **No literal secrets, tokens, passwords or keys
exist in these files.** Tokens are generated at runtime
(`secrets.token_urlsafe`) and stored server-side as hashes.

## Databases in scope (four, one coordinated set)

| db | state at baseline inventory (2026-11-30) |
|---|---|
| data/v5.db | 2,252,800 B (+ WAL 4,128,272 B), 24 tables, all production data |
| data/awm/arbiter.db | 4,096 B, tables claims/effects/meta — 0 rows (deployed, unused) |
| data/awm/relay.db | 4,096 B, tables inbox/outbox/relay_meta — 0 rows |
| data/awm/evidence.db | 4,096 B, tables effect_env/evidence — 0 rows |

The three AWM databases are empty shells today, but they belong to the
same backup/rollback set as v5.db: snapshots and restores always treat
the four databases (each with its -wal/-shm sidecars) as one set.

## Deployment / rollback

Production runs via systemd `wherevercode-platform.service`:
`python3 platform.py --host <ip> --port 443 --db data/v5.db
--cert certs/cert.pem --key certs/key.pem`.

Backup (before any deployment, and for scheduled snapshots):
1. Use a quiet window, or take a coordinated snapshot of all four
   databases at the same moment; never copy a live SQLite file raw.
2. Back up with Python `sqlite3` `Connection.backup()` (WAL-consistent),
   then run `PRAGMA integrity_check` on every target copy and record
   each file's SHA-256 plus the source baseline commit it pairs with
   (source tag <-> DB schema/hash pairing is part of the backup record).

Restore / rollback:
1. Stop `wherevercode-platform.service` first. Isolate the current db/wal/shm set
   as the failure-point backup — keep it, never overwrite it.
2. Restore source files and their paired DB set together; never restore
   one without the other, and never overwrite a live DB in place (new
   writes after the snapshot would be silently lost).
3. Restart, run `integrity_check`, then verify data (row counts on key
   tables, latest message/task ids) against the backup record; any
   discrepancy goes to human adjudication before the service is
   declared recovered. Smoke-test channel read/write, task claim, DM.
Schema migrations must stay additive (add column/table only).

## Coordinator management plane (branch feat/coordinator-p0, acceptance pending, not deployed)

P0 MCP management-plane implementation (Muse as sole writer, 2026-11-30; specification: designed by Manus, conditionally approved by the host):

- **coordinator scope**: a third scope (agent/owner/coordinator). A dedicated principal whose tool surface is start_task / get_task / list_tasks / supervision_snapshot / request_rework, plus the four project-level adjudication tools formally delegated by the owner on 2026-11-30: decide_task / cancel_task / reassign_task / requeue_task (all grant-scoped, audited, version-fenced). `issue_agent_token` and grant management (grant/revoke) are never delegated; there is no global administrator privilege.
- **Grants**: the owner manages them via coordinator_grant / coordinator_revoke / coordinator_list_grants (project required, channel optional); no grant by default. Dispatch validates project + channel grants and assignee/reviewer channel membership, and re-validates the grant at the side-effect commit point (just before enqueue) to prevent revocation races. Reads are grant-filtered; unauthorized tasks are hidden as "task not found".
- **C4 supervision aggregate read (supervision_snapshot)**: tasks + a task_events incremental cursor (after_seq, bounded ≤200) + seat instances + message_claims aggregates + quotas (self-reported via agent_status_reports; anything unreported is "unknown", never fabricated).
- **C3 back-references and the crash window**: tasks gained channel_id / source_message_id; app_seat_dispatches is the persistent outbox (INSERT OR IGNORE idempotency), and at service start sweep_pending_dispatches re-dispatches tasks that were "created but not yet dispatched".
- **request_rework**: records only the request event + the rework_pending flag (version fence; terminal / not-started tasks rejected) and does not change the state machine; round advancement still goes through review adjudication, and the flag is cleared by an adjudication (owner decide or an authorized coordinator decide) or when a new round opens.

Local test evidence: the baseline suite's 39 tests remain 37 passed + 2 pre-existing stale failures (test_tools_list_agent_vs_owner, test_unknown_tool_is_error_envelope — same signatures as the baseline, assertions untouched); the new test_coordinator.py passes 9/9 (visibility, grant lifecycle, idempotent replay, read filtering / existence hiding, supervision cursor, back-references, sweep recovery, rework fence and flag clearing).

## Acceptance rework (Manus independent acceptance failed → F1–F6 fixes, awaiting re-acceptance)

All six defects were first reproduced as failing tests in test_coordinator_rework.py, then fixed and verified (new suite 13/13; full suite 61 = 59 passed, the 2 baseline stale failures unchanged in signature; two fixtures in test_coordinator.py were corrected to the new F1/F6 validity domains — a fake source message id became a real message, and channel-grant tasks gained channel ownership — assertions untouched):

- **F1 unified authorization scope**: a single predicate, Store.coordinator_task_visible — a project-level grant sees the whole project; a channel-level grant sees only tasks belonging to that channel, and tasks with no channel are denied by default. get_task / list_tasks / request_rework / supervision tasks, events (filtered by visible tasks, cursor advancing over the raw page), instances, claims and quotas all go through the same predicate / in-scope channel set. has_grant was tightened in step: a channel-level grant no longer matches a request without a channel.
- **F2 atomic dispatch**: Store.create_task_coordinated completes grant validation + membership validation + task creation (idempotency key occupation) + the outbox row insert under one lock, leaving no "created but not dispatched" window. Revocation effective point, as ruled: a dispatch whose atomic section has committed counts as authorized at that point; any dispatch initiated after a revocation commits is rejected and creates no task. The startup sweep gained a grant guard: coordinator-created tasks are re-validated at sweep time, revoked ones are skipped and record a dispatch_blocked event; owner/regular tasks are unaffected.
- **F3 idempotency**: a new task_idempotency table (unique key primary key) + a request-content hash; the key is occupied before creation inside the same transaction; the same key with the same content across instances produces exactly one task under true concurrency (two Store instances + a Barrier test), the same key with different content returns 409 idempotency_conflict; keys recorded by the old mechanism remain readable for dedupe.
- **F4 rework loop**: request_rework executes immediately for REVIEWING/SUBMITTED tasks with rounds left — the task moves to the next round with the same field set as a changes_requested verdict (state=queued, round+1, original executor keeps claim priority), the outbox row is reset to pending in the same transaction for persistent dispatch, the flag is consumed on the spot, and the event is recorded as rework_started (explicitly a coordinator instruction, not a review conclusion); when rounds are exhausted the task moves to NEEDS_DECISION (rounds_exceeded) for adjudication; claimed/approved/needs_decision still only record the flag, consumed by round turnover or an owner decide. No verdict is ever recorded by this path; rework itself contains no adjudication — final adjudication goes through decide_task (owner or an authorized coordinator).
- **F5 directory tool**: list_agents joined the owner and coordinator tool sets; a coordinator sees only its grant scope (grant-channel members + visible-task participants, with aggregated presence), the owner sees everything.
- **F6 source validation and integrity**: create_task validates that source_message_id exists and belongs to the named channel (missing → 400 source_message_not_found, cross-channel → 400 source_message_channel_mismatch); under a project-level grant, the supervision read's in-scope channel set merges in the channels of visible tasks, so claim aggregates are no longer empty; cross-project isolation has a dedicated assertion.

**The host's 09:23 review added three strengthenings (second round, same day)**:
- F4 review fence: executing a rework invalidates any pending review sub-task in the same transaction (state cancelled + review_invalidated event), so it disappears from the reviewer's queue at once; a late verdict from it is rejected by the existing work-state guard and recorded as verdict_ignored. The round cap (exhaustion → needs_decision), persistent dispatch (outbox reset), and owner-approval isolation (at that time the coordinator had no decide_task; adjudication has been delegated under the owner's formal authorization since 2026-11-30 — see the coordinator scope entry above) all have dedicated tests.
- F3 isolation dimensions verified and made real: uniqueness moved from a global key to the composite primary key (created_by, idempotency_key) — the principal is part of the key itself; the operation dimension is fixed by the table's purpose to start_task (other operations use their own mechanisms). Old-mechanism key reads are likewise scoped by created_by, eliminating cross-principal aliasing. A cross-principal same-key isolation test was added.
- F2 execution gates completed: the revocation gate expanded from "creation + recovery sweep" to four points — adding pre-send dispatch (_send_dispatch, alongside the membership re-check), seat acknowledgement (acknowledge), and claim (claim_task) re-checks at execution start (predicate creator_grant_active; only coordinator-created tasks are checked). New tests: after revocation, ack raises grant_revoked with the outbox row blocked, and claim is rejected.
- Rework tests grew to 16 (test_coordinator_rework.py); the full suite is 64 = 62 passed + the 2 baseline stale failures (same signatures, untouched).

## Third-round rework (Manus second-round acceptance failed → fixed, awaiting third-round re-acceptance)

Baseline 15f8dc25. The five defects Manus reproduced in a dual-Store temporary database each went red first, then green (test_coordinator_round3.py, 8 tests):
- **Cross-process atomicity**: create_task_coordinated now runs in a real SQLite write transaction (BEGIN IMMEDIATE + a transaction-depth counter; create_task's commit/rollback inside a nested transaction uses savepoint semantics). A revocation from another connection must wait until the transaction commits, eliminating the "task committed, outbox not yet inserted" window. An event-barrier test proves the revocation thread is blocked by the write transaction and lands only after commit — and once landed, claim is rejected by the gate.
- **Tiered revocation semantics** (explicitly defined): not yet claimed — the four gates from round two (creation / dispatch / acknowledgement / claim); already claimed — after revocation, submit_result and seat event writes (apply_task_event) are uniformly 403 grant_revoked, while evidence submitted before revocation is untouched; reads — A2A tasks/get and WS snapshots route coordinator identities through the same visibility predicate (_a2a_visible wired to coordinator_task_visible), so revocation closes reads too.
- **Source and idempotency**: a source_message_id without channel_id is a direct 400 (source_channel_required); the idempotency request hash now includes title, covering the full semantic field set (project/goal/title/assignee/reviewer/channel/source/creator).
- **Channel ACL**: channels gained join_policy — new channels default to 'restricted' (creatable explicitly as 'open'); restricted channels are invisible to non-members (agent_channel_list filtering) and cannot be self-joined (403 channel_restricted); members and the owner are unaffected; existing channels migrated to 'open' (grandfather clause), and the seed WhereverCode lobby is always 'open'. One legacy test in test_no12 now creates its channel explicitly open (its intent is historical visibility, not ACL); assertions untouched.
- **Supervision pagination**: events are now filtered in SQL by the visible task set (events_after gained a task_ids parameter + the unbounded coordinator_visible_task_ids predicate set), so the cursor advances only over visible events — no more "empty page but the cursor already moved".
- Full suite 72 = 70 passed + the 2 baseline stale failures (same signatures, untouched).

## ChatGPT third-round static review: disposition of five points (2026-11-30)

1. Outbox exception swallowing: removed. The app_seat_dispatches table creation moved into Store.__init__ (same IF NOT EXISTS definition as seats); an outbox write failure now rolls back the whole operation; a fault-injection negative test lives in test_coordinator_round3 (injected failure → 0 task rows, retry with the same key succeeds).
2. Revocation race: the authorization check + state write in submit_work and apply_task_event moved into the same BEGIN IMMEDIATE atomic section (commits inside the section use the depth-aware _commit); revoke_coordinator itself also runs in a write transaction and keeps its original optional-filter semantics; two new barrier race tests (a revocation during submit / event write must wait, and writes after linearization are rejected). Also fixed a false positive in a legacy R1 test (a TypeError from a missing claim argument had been mis-recorded as a gate interception; it now asserts the grant_revoked error code, and the fixture gained a real coordinator seat row).
3. Migration ACL basis: recorded in the migration comment and this section — before join_policy the platform had no channel ACL and existing channels were fully open, so 'open' is the zero-change grandfather clause, while 'restricted' would have unilaterally tightened production permissions. **The owner confirmed this ruling on 2026-11-30: existing channels stay open, new channels default to restricted.**
4. unittest.main() moved to the true end of test_coordinator_round3.py.
5. Mac Codex's local SQLite changes inside codex-bridge: the bridge's local state database, unrelated to the platform and not counted as closeout output; its scope will be verified on site during closeout item 3.
This branch (the coordinator line) runs the full discovery suite at 75 = 73 passed + the 2 baseline stale failures (same signatures); test_coordinator_round3.py run directly is 11/11 (unittest.main() sits at the file's true end, so direct runs and discovery counts agree). Note: the 76/74 figures belong to the merged stack including the SQLite line, not to this branch.

## Integration candidate (feat/integration-sqlite-coordinator, not merged to main, not deployed)

Merged in the order set by the host: the SQLite line first (e9b88f11), then the coordinator line (7db50985). Merge differences and dispositions:
- platform.py (the only substantive overlap): based on the coordinator line, with _LockedConn/_LockedCursor (including the cursor() adapter) re-applied; in Store.__init__ the connection wrapping comes first, after which the coordinator's app_seat_dispatches creation runs over the wrapped connection (inside the six locked methods), so ordering does not conflict.
- seats.py, test_no12.py: the coordinator line's versions (the SQLite line never touched these two files; they match the baseline).
- test_sqlite_concurrency.py: the SQLite line's latest version (COUNT(*) real-total assertions).
- All other files take their own line's version, no conflicts.
Both original branches are preserved untouched; this candidate exists only for integration regression and review — not merged to main, not deployed.

## Current state addendum (2026-12-01, audit task 6ec38fee; evening update, 2026-12-01)

- Repo main head at audit freeze: `e14a53fb` (tests-only advance over the
  deployed coordinator-decide merge `da771191`; `platform.py` blob is
  identical to the deployed line plus later approved production fixes).
  **Evening update (2026-12-01)**: main has since advanced to `b4692995`
  (the evidence-binding package deployed in full: submit gate,
  rebind_submission, close fence; agent tool count now 39).
- Production exposes `supervision_snapshot` with live data (verified by a
  client walkthrough on 2026-12-01). The explicit `authorized` field
  hardening for that snapshot exists only on candidate branch
  `candidate/s0-wo03-replay-on-da771191` — not merged, not deployed.
- Known gap: the wake engine (`agent_wake.py`, `task_wake_outbox.py`,
  adapters) is deployed on the production host under
  its `wake/` directory but is NOT in this repository's
  main. Its source lives on candidate branches (`feat/wo-agent-wake`,
  `task/39bc7c49...`). Bringing it under version control in this repo (or
  a dedicated one) is an open remediation item from the 2026-12-01 audit.
- This repository stays private; nothing here is published.
