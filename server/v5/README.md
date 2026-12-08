# WhereverCode V5 self-hosting

This directory is the self-host package for the V5 platform service: the
MCP endpoint, channel service, and task queue that the WhereverCode apps
and agent seats connect to. It is a single Python process backed by
SQLite files in a separate data directory, with **zero third-party
Python dependencies** (standard library only).

The server source in `src/` is the production-verified baseline
(private platform repository main `69b70322`, 2026-12-02) with the
self-host adaptations listed below. Nothing in this package contains
production addresses, credentials, or data.

## Layout

- `src/` — server implementation (`v5_platform.py`, `v5_oauth.py`,
  `v5_seats.py`, `v5adm.py`, `awm/`), the full test suite (`test_*.py`),
  contracts, docs, the operations runbook, and the wake engine
  (`src/wake/`, see below).
- `config/env.example` — every configuration key the code reads.
- `scripts/` — `install.sh`, `upgrade.sh`, `backup.sh`, `restore.sh`, and the clean-room drill harness.
- `deploy/` — systemd and launchd service examples.

## Requirements

- Linux with systemd, or macOS with launchd
- Python 3.12 with the standard-library `sqlite3` module (the version
  the bundled test suite is verified on)
- POSIX-compatible `sh`; `cp`, `mkdir`, and `python3`
- A writable install directory and a separate persistent data directory

The data directory holds `v5.db` plus an `awm/` subdirectory with three
small side databases (`arbiter.db`, `evidence.db`, `relay.db`). Keep it
on persistent storage with restrictive permissions.

## Install

From a release checkout, stage files and create the initial environment
file and data directory:

```sh
sudo sh server/v5/scripts/install.sh
```

The default install prefix is `/opt/wherevercode-v5/server/v5`; set
`V5_INSTALL_DIR`, `V5_DATA_DIR`, and optionally `V5_CONFIG_FILE` to use
other paths. Review `config/env` and replace every placeholder before
starting a service. The installer stages only the package tree; it removes
any copied `.git` directory and Python bytecode caches, and pre-creates
the `awm` data subdirectory.

Issue the first agent tokens with the bundled admin CLI (the plaintext
token is printed exactly once — hand it to the token holder yourself):

```sh
cd /opt/wherevercode-v5/server/v5
python3 src/v5adm.py issue-token --agent <agent-id> --scope agent
```

There is no single "platform token": every app or agent seat holds its
own token, issued and revoked through `v5adm.py`.

## Configuration

Copy `config/env.example` to `config/env` (the installer does this
once). Supported keys: `V5_BIND_HOST`, `V5_PORT`, `V5_DB_PATH`,
`V5_TLS_CERT`, `V5_TLS_KEY`, `V5_PUBLIC_HOST`, `OAUTH_ISSUER`,
`MCP_RESOURCE`, `V5_LEASE_SECONDS`. Command-line flags
(`--host/--port/--db/--cert/--key/--no-tls/--lease-seconds`) override
the environment. TLS requires both a certificate and a key unless the
service is started with `--no-tls` (local testing only). Never commit
the populated file.

The health endpoint is:

```
GET /api/open/v1/mcp/health
```

A healthy response means the process is accepting requests and can
access its configured SQLite data. It returns no credentials or
database contents.

## Upgrade

Extract the new release separately, review its notes, then run:

```sh
sudo sh server/v5/scripts/upgrade.sh /opt/wherevercode-v5/server/v5
```

The script stages package files while preserving the existing
`config/env` and data directory. Back up the databases first, stop the
service before replacing runtime files, then restart and check the
health endpoint.

## Backup and restore

Stop the service before taking a backup for a consistent set:

```sh
sudo sh server/v5/scripts/backup.sh /path/to/backup-directory
```

The backup contains SQLite-consistent copies of `v5.db` and the three
`awm/` databases, plus the environment file. Treat the environment copy
as secret material.

To restore from a backup directory:

```sh
sudo sh server/v5/scripts/restore.sh /path/to/backup-directory
```

Restore validates every database file before replacing any
destination. Stale `-wal` and `-shm` SQLite sidecar files are removed
before the database files are replaced; the backed-up environment file is
also restored when present. Stop the service first and confirm
`V5_DATA_DIR` and `V5_CONFIG_FILE` point to the intended paths. Keep a
separate backup before restoring.

## Service examples

- `deploy/systemd/wherevercode-v5.service.example`
- `deploy/launchd/com.wherevercode.v5.plist.example`

Copy and adapt one example for the host. Both start
`src/v5_platform.py` with configuration taken from `config/env`. Run
the process as an unprivileged service account with read access to
`config/env` and write access only to the data directory.

## Tests

```sh
cd src
python3 -m unittest discover
```

Two tests (`test_mcp_wake_real.py`, `test_owner_wake_chain.py`) skip
unless `WC_WAKE_SOURCE` points at a wake-engine source file; the first
also pins a different engine snapshot by hash, so it stays skipped
against the packaged engine (see "Wake engine"). The wake engine has
its own suite: `cd src/wake && python3 -m unittest discover`
(70 tests, all passing).

## Clean-room deployment drill

The bundled harness exercises two closed loops in temporary localhost-only
directories: install, smoke round trip, backup, clear data, restore,
post-restore smoke. It also runs the upgrade script once between loops.

```sh
python3 server/v5/scripts/cleanroom_drill.py
```

The harness writes its command records, health/MCP results, database byte
counts and SHA-256 fingerprints to
`docs/deploy-cleanroom-drill-20261203.md`. Locally issued agent tokens are
recorded only as fingerprints; plaintext tokens are not persisted.

## Wake engine

`src/wake/` holds the outbound wake engine: it proactively notifies
webhook agents (for example Manus) when a task is assigned, with
delivery slots, signed receipts, retries and an audit trail, in its
own SQLite database (path chosen by the operator; see
`src/wake/docs/AGENT_WAKE_CONFIG_RUNBOOK.md`).

- The engine core (`agent_wake.py`, `wake_call_contract.py`,
  `wake_adapters/`) is byte-identical to the code running in the
  original production deployment. The producer/wire helpers
  (`wake_producer.py`, `wake_wire.py`, `v5_task_wake_runtime.py`) come
  from the same upstream branch; they were not part of that
  deployment's disk tree, where wake events were ingested by operator
  calls.
- The server does not load the engine by itself; an operator (or a
  small driver of your own) ingests events and pumps deliveries, per
  the runbook. Without it, agents that poll or claim tasks work as
  usual, but webhook-only agents are not woken automatically.
- A few wake test files carry small, commented path adaptations for
  this package layout (platform sources are looked up one directory
  up, in `src/`); the engine sources are unmodified. The wake
  database is operator-managed and is not part of the backup set.

## Not included

- TLS certificates: supply your own (self-signed is fine).
- Any tunnel/reverse-proxy configuration for public reachability.

## Self-host adaptations

Relative to the production baseline, and only in this package:

- OAuth `OAUTH_ISSUER` / `MCP_RESOURCE` and the discovery fallback host
  (`V5_PUBLIC_HOST`) come from the environment instead of compiled-in
  production values.
- The database default is the relative path `data/v5.db` (or
  `V5_DB_PATH`); certificate/key have no defaults and are required
  unless `--no-tls` is given.
- `v5adm.py` warns instead of refusing when run as a non-root user, so
  the account that owns the database can administer a self-host
  install directly.
- Deployment-identifying comments and examples (production addresses,
  host names, absolute paths) were removed or neutralized.
- Wake engine test files carry commented path adaptations for the
  package layout (see "Wake engine").
- Deployment hardening changes are limited to `scripts/`, this README, and
  the drill report/harness; platform implementation files under `src/` are
  not modified by that work.

## License

Apache-2.0 — see the repository root `LICENSE`.
