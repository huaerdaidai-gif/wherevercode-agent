# CI queue watch host

Resident scheduler (systemd/cron/supervisor): run `python3 scripts/ci_queue_watch.py --watch 60 --apply --notify-cmd '<channel post cmd>' --state /var/lib/ci-watch/state.json --record /var/lib/ci-watch/watch.jsonl --execute-mac-build --mac-build-cmd '<mac route cmd {sha} {branch}>'`. Dry-run default without --apply. Cancel requires GH_TOKEN Actions write; failures recorded verbatim. Findings deduped by rule+run+sha in state file; history lookup failure yields superseded_unknown diagnostic, never silent.
