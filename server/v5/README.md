# WhereverCode V5 self-hosting

This directory is the deployment scaffold for a self-hosted V5 service: a Python 3 process serves the HTTP API, with SQLite files kept in a separate data directory.

> **Scaffold status:** this change intentionally contains deployment documentation and examples only. It does not contain the server implementation or an executable Python module. The install and upgrade scripts stage this scaffold and initialize configuration/data paths; they do not start a service. Add the reviewed server package before enabling the example service units.

## Requirements

- Linux with systemd, or macOS with launchd
- Python 3.11 or newer, with the standard-library `sqlite3` module
- POSIX-compatible `sh`; `cp`, `mkdir`, and `python3`
- A writable install directory and a separate data directory

Keep the data directory on persistent storage with restrictive permissions. It contains `v5.db` and `wake.db`. Do not place it inside a temporary checkout.

## Install

From a release checkout, stage files and create the initial environment file and data directory:

```sh
sudo sh server/v5/scripts/install.sh
```

The default install prefix is `/opt/wherevercode-v5/server/v5`; set `V5_INSTALL_DIR` and `V5_DATA_DIR` to use other paths. Review `config/env` and replace every placeholder before configuring or starting a service. The platform token must be supplied by the operator and kept private.

## Configuration

Copy `config/env.example` to `config/env` (the installer does this once). The template documents the supported environment variable names. Set the bind host, port, persistent data directory, platform token, and externally reachable base URL there. Never commit the populated file.

The intended health endpoint is:

```
GET /api/open/v1/mcp/health
```

A healthy response means the process is accepting requests and can access its configured SQLite data. The endpoint should not return credentials or database contents. Until the service implementation is added, this endpoint is not available from this scaffold.

## Upgrade

Extract the new release separately, review its notes, then run:

```sh
sudo sh server/v5/scripts/upgrade.sh /opt/wherevercode-v5/server/v5
```

The script stages package files while preserving the existing `config/env` and data directory. Back up the databases first, stop the service before replacing runtime files, then restart and check the health endpoint after the service implementation is installed.

## Backup and restore

Stop the service before taking a backup for a consistent pair of databases:

```sh
sudo sh server/v5/scripts/backup.sh /path/to/backup-directory
```

The backup contains SQLite-consistent copies of `v5.db` and `wake.db`, plus the environment file. Treat the environment copy as secret material.

To restore both databases from a backup directory:

```sh
sudo sh server/v5/scripts/restore.sh /path/to/backup-directory
```

Restore validates both database files before replacing either destination. Stop the service first and confirm `V5_DATA_DIR` points to the intended data directory. Keep a separate backup before restoring.

## Service examples

- `deploy/systemd/wherevercode-v5.service.example`
- `deploy/launchd/com.wherevercode.v5.plist.example`

Copy and adapt one example for the host. Do not enable it until the reviewed server implementation and its Python module are installed. Run the process as an unprivileged service account with read access to `config/env` and write access only to the data directory.

## Uninstall

Stop and disable the chosen service with the host's service manager, then remove the staged install directory. The scripts deliberately do not delete the data directory or backups:

```sh
rm -rf /opt/wherevercode-v5/server/v5
```

Remove data separately only after verifying that retained records and backups are no longer needed.
