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
