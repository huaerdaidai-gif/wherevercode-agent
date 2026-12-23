# CI queue watch host

Resident scheduler (systemd/cron/supervisor): run `python3 scripts/ci_queue_watch.py --watch 60 --apply --notify-cmd '<channel post cmd>' --state /var/lib/ci-watch/state.json --record /var/lib/ci-watch/watch.jsonl --execute-mac-build --mac-build-cmd '<mac route cmd {sha} {branch}>'`. Dry-run default without --apply. Cancel requires GH_TOKEN Actions write; failures recorded verbatim and retried after a 15-minute backoff (never deduped away). Findings deduped by rule+run+sha in state file; history lookup failure yields superseded_unknown diagnostic, never silent.

## Xiaomi 12 (Funk ruling 2026-12-23: resident on the platform phone)

Deployed beside the V5 platform, not inside it: script at
`~/v5-platform/bin/ci_queue_watch.py`, wrapper
`~/v5-platform/bin/ci-queue-watch-loop.sh` (sources `config/env`,
exports the existing GitHub token as `GH_TOKEN`, `--watch 120 --apply`,
state/record under `~/v5-platform/data/ci-watch/`, log
`~/v5-platform/logs/ci-queue-watch.log`), boot hook
`~/.termux/boot/55-ci-queue-watch`. No Mac-build command is wired on
the phone (rule 1 emits the Mac instruction + notify only). The
resident token currently has Actions read only, so rule 2/3 cancels
fail verbatim in the record until Funk upgrades it to Actions write.
## Channel notification (continuation 279bbbe5, blocker 2)

Two equivalent notifiers; configure exactly one. `--notify-cmd '<cmd>'`
receives the finding JSON on stdin. `--notify-channel` posts the finding
directly to the team channel endpoint, configured only via environment
(no endpoint or credential in code or in this repo):

- `CI_WATCH_CHANNEL_URL` — full POST endpoint for a channel post
- `CI_WATCH_CHANNEL_TOKEN` — bearer credential for that endpoint
- `CI_WATCH_CHANNEL_ID` — target channel id
- `CI_WATCH_CHANNEL_MENTIONS` — optional comma-separated seat ids

Request: `POST <url>`, `Authorization: Bearer <token>`, JSON body
`{"channel_id", "text", "mentions", "idempotency_key": "ci-watch-<dedup_key>"}`.
The text carries rule, run id, branch, full head SHA, mode, cancel/Mac
results and the dedup key. A missing env var fails startup naming the
missing variables (never their values). A non-2xx or transport error is
recorded verbatim as `NOTIFY FAILED`, lands in `failed` with the
15-minute backoff, and retries without repeating a completed cancel or
Mac build. Wiring the resident host is therefore: export the four env
vars in the wrapper's env file and add `--notify-channel`; until that is
done on the phone the notification is NOT_SENT and the finding stays
`reported`, never `done`.

## Mac build route: staged acceptance boundary (blocker 3)

- Stage A (current, Xiaomi 12 resident): no Mac route on the phone.
  Rule 1 emits the exact-SHA Mac instruction and the channel
  notification only; `mac_build_result` is `NOT_RUN` and the finding
  cannot reach `done`. Nobody may claim a local build ran.
- Stage B (a host that owns the Mac route): add
  `--execute-mac-build --mac-build-cmd '<route cmd {sha} {branch}>'`,
  e.g. an ssh/xcodebuild wrapper that checks out `{sha}` on the Mac,
  builds, and exits with the build's exit code. Acceptance: exit 0 is
  the only `mac_done`; a non-zero exit, timeout or template error is
  recorded verbatim (`mac_build_result.exit_code` / `error`), lands in
  `failed`, and retries only after the 15-minute backoff — a broken
  route is never re-triggered every watch cycle. The cloud run is not
  cancelled by rule 1 in either stage.
- Moving from A to B is a host wiring change (route command + who owns
  the Mac), not a code change; it needs the chair seat to name the
  route owner. Real-device verification remains NOT_RUN in both stages.

## Real cancel / superseded evidence ledger (blocker 4)

Not yet run for real, and not faked: the resident token has Actions
read only, so rule 2/3 `POST /repos/{repo}/actions/runs/{id}/cancel`
returns HTTP 403, recorded verbatim as `CANCEL FAILED: GitHub HTTP 403
...`, status `failed`, retried after the 15-minute backoff. The same
applies to a superseded-run cancel: detection evidence (branch head
re-read live, newer run present, SHA mismatch) is complete in the
finding, but the cancel itself has no success evidence yet.

Runnable path once authorized: give the resident `GH_TOKEN` Actions
write permission on this repo (fine-grained PAT: Actions = Read and
write; the read-only token is the current blocker), keep `--apply` on,
and wait for a rule 2/3 finding. Success evidence to record: the
finding's `cancel_result` = `cancel requested, HTTP 202`, the state
file entry `cancel_done: true` / status `done` (with notification
delivered), and the run's status re-read as `cancelled` via
`GET /repos/{repo}/actions/runs/{id}`. Until a 202 is observed, every
report must say cancel NOT_RUN/403, never cancelled.
