# Server maintenance: log rotation, backup retention, dbus reaping

`maintenance.py` is the periodic housekeeping job for a self-hosted
server (written for the production phone, where `server.log` reached
155 MB with no rotation, database backups accumulated to gigabytes,
and 232 leaked `dbus-daemon --session` copies piled up). It is
stdlib-only and **dry-run by default** — nothing changes without
`--apply`.

## What it does

1. **Log rotation (copytruncate).** Any `logs/*.log` over
   `--log-max-bytes` (default 5 MiB) is copied to `<name>.log.1`
   (older rotations shift, `--log-keep` default 3) and truncated in
   place. The inode is preserved, so a server appending through an
   already-open descriptor keeps writing to the same file; no restart
   and no lost tail beyond the copy instant.
2. **Backup retention, newest 2 per category** (`--keep-backups`):
   `data/v5.db.bak-*` sets (base file plus `-wal`/`-shm` sidecars,
   kept or deleted together), `backup-*` directories in the platform
   root, and entries under `backups/`. The live database never
   matches the pattern. Symlinks are skipped, and deletions are
   refused outside `--root`.
3. **dbus-daemon leak reaping.** Some agent CLIs spawn a private
   `dbus-daemon --session` per invocation and never exit it. The job
   keeps the newest `--dbus-keep` (default 1) same-user session
   daemons and SIGTERMs the rest. This bounds the leak; fixing the
   spawner is separate work. `--no-dbus` skips it.

## Wiring it up

Run it from whatever already wakes up periodically. On the
production phone the watchdog loop runs every minute, so the job
throttles itself to every 10 minutes (the dbus leak
re-accumulates within minutes, and a run only stats a few files) with a stamp file, and `|| true` keeps a
maintenance failure from ever breaking the watchdog:

```sh
python3 "$BASE/bin/maintenance.py" --root "$BASE" --apply \
    --min-interval-seconds 600 \
    --stamp-file "$BASE/logs/.maintenance.stamp" \
    >> "$BASE/logs/maintenance.log" 2>&1 || true
```

`maintenance.log` itself is rotated by the same job. On a systemd
host, a timer running the same command (without the throttle flags)
is equivalent.

Before the first `--apply` on a new host, run without it and read
the dry-run list — especially the backup deletions, which are
permanent. Retention keeps the two newest sets; if a backup is the
only copy of a state you still need, move it out of the matched
patterns first.

## Tests

```sh
cd server/scripts && python3 -m unittest test_maintenance -v
```
