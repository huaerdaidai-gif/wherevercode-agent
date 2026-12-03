# V5 self-host clean-room drill report

- Temporary root: `/tmp/v5-cleanroom-kl77srx_`
- Result: PASSED
- Network boundary: localhost only; no production host, production data, or real operator credential is touched.
- Generated agent tokens are represented by SHA-256 fingerprints only; plaintext tokens are not recorded.

## Per-step records

| Step | Return code | Command | Output summary |
| --- | ---: | --- | --- |
| restore-corrupt-third-preserves-targets | 1 | `sh <package>/scripts/restore.sh /tmp/v5-cleanroom-kl77srx_/backup-restore-fail` | ; stderr: restore: database restore failed: file is not a database |
| install-nested-package-in-install-rejected | 1 | `sh /tmp/v5-cleanroom-kl77srx_/nested-install/package/scripts/install.sh /tmp/v5-cleanroom-kl77srx_/nested-install` | ; stderr: install: package and install directories must not nest in either direction |
| upgrade-nested-package-in-install-rejected | 1 | `sh /tmp/v5-cleanroom-kl77srx_/nested-install/package/scripts/upgrade.sh /tmp/v5-cleanroom-kl77srx_/nested-install` | ; stderr: upgrade: package and install directories must not nest in either direction |
| loop-1-install | 0 | `sh <package>/scripts/install.sh /tmp/v5-cleanroom-kl77srx_/install-loop-1` | Package staged at /tmp/v5-cleanroom-kl77srx_/install-loop-1; data directory: /tmp/v5-cleanroom-kl77srx_/data-loop-1 Review /tmp/v5-cleanroom-kl77srx_/install-loop-1/config/env, then issue agent tokens with src/v5adm.py and enable one of the |
| loop-1-owner-token | 0 | `/usr/bin/python3 /tmp/v5-cleanroom-kl77srx_/install-loop-1/src/v5adm.py --db /tmp/v5-cleanroom-kl77srx_/data-loop-1/v5.db issue-token --agent cleanroom-owner --name Cleanroom Owner --scope owner` | agent: cleanroom-owner name:  Cleanroom Owner scope: owner roles: (无)  令牌（只显示这一次，马上收好）： token:5d29bb4c0903  服务端只存了这个令牌的 SHA-256 哈希，查不回原文。丢了只能重新发一个（先 revoke 再 issue）。 |
| loop-1-dev-token | 0 | `/usr/bin/python3 /tmp/v5-cleanroom-kl77srx_/install-loop-1/src/v5adm.py --db /tmp/v5-cleanroom-kl77srx_/data-loop-1/v5.db issue-token --agent cleanroom-dev --name Cleanroom Dev` | agent: cleanroom-dev name:  Cleanroom Dev scope: agent roles: (无)  令牌（只显示这一次，马上收好）： token:2b335d214bc4  服务端只存了这个令牌的 SHA-256 哈希，查不回原文。丢了只能重新发一个（先 revoke 再 issue）。 |
| loop-1-token-fingerprints | 0 | `sha256 owner dev` | owner=5d29bb4c0903 dev=2b335d214bc4 |
| health-after-start | 0 | `GET /api/open/v1/mcp/health` | {"ok": true, "server": "V5-Platform", "version": "1.3.0", "endpoint": "/api/open/v1/mcp"} |
| loop-1-mcp-initialize | 0 | `JSON-RPC initialize` | {"jsonrpc": "2.0", "id": 1, "result": {"protocolVersion": "2024-11-05", "capabilities": {"tools": {"listChanged": false}}, "serverInfo": {"name": "V5-Platform", "version": "1.3.0"}, "instructions": "这是 WhereverCode V5 平台端点：任务队列 + 频道。先调 tool |
| loop-1-smoke-round-trip | 0 | `tools/call agent_channel_create start_task` | {"channel_id": "91ef1b16aa774e28bdda41d60d46b4c6", "task_id": "b80eb5e2526947a79bfe1e8605ad2d79"} |
| stop-before-backup | -15 | `terminate v5_platform.py` | ; stderr: 2026-12-03 07:24:17,015 INFO V5-Platform 1.3.0 listening on http://127.0.0.1:58359 (db=/tmp/v5-cleanroom-kl77srx_/data-loop-1/v5.db, lease=7200s) 2026-12-03 07: |
| loop-1-backup | 0 | `sh <package>/scripts/backup.sh /tmp/v5-cleanroom-kl77srx_/backup-loop-1` | Backup created at /tmp/v5-cleanroom-kl77srx_/backup-loop-1 (contains credentials; protect it accordingly). |
| loop-1-restore | 0 | `sh <package>/scripts/restore.sh /tmp/v5-cleanroom-kl77srx_/backup-loop-1` | Databases restored to /tmp/v5-cleanroom-kl77srx_/data-loop-1. Keep the service stopped until health checks pass. |
| health-after-start | 0 | `GET /api/open/v1/mcp/health` | {"ok": true, "server": "V5-Platform", "version": "1.3.0", "endpoint": "/api/open/v1/mcp"} |
| loop-1-post-restore-smoke | 0 | `tools/call list_tasks` | {"task_id": "b80eb5e2526947a79bfe1e8605ad2d79", "task_ids": ["b80eb5e2526947a79bfe1e8605ad2d79"]} |
| stop-after-restore-smoke | -15 | `terminate v5_platform.py` | ; stderr: 2026-12-03 07:24:17,688 INFO V5-Platform 1.3.0 listening on http://127.0.0.1:51721 (db=/tmp/v5-cleanroom-kl77srx_/data-loop-1/v5.db, lease=7200s) 2026-12-03 07: |
| upgrade-check | 0 | `sh <package>/scripts/upgrade.sh /tmp/v5-cleanroom-kl77srx_/install-loop-1` | Scaffold upgraded at /tmp/v5-cleanroom-kl77srx_/install-loop-1; config and data were preserved. Stop the service during runtime upgrades; verify health after the reviewed server package is installed. |
| loop-2-install | 0 | `sh <package>/scripts/install.sh /tmp/v5-cleanroom-kl77srx_/install-loop-2` | Package staged at /tmp/v5-cleanroom-kl77srx_/install-loop-2; data directory: /tmp/v5-cleanroom-kl77srx_/data-loop-2 Review /tmp/v5-cleanroom-kl77srx_/install-loop-2/config/env, then issue agent tokens with src/v5adm.py and enable one of the |
| loop-2-owner-token | 0 | `/usr/bin/python3 /tmp/v5-cleanroom-kl77srx_/install-loop-2/src/v5adm.py --db /tmp/v5-cleanroom-kl77srx_/data-loop-2/v5.db issue-token --agent cleanroom-owner --name Cleanroom Owner --scope owner` | agent: cleanroom-owner name:  Cleanroom Owner scope: owner roles: (无)  令牌（只显示这一次，马上收好）： token:486e696baa1d  服务端只存了这个令牌的 SHA-256 哈希，查不回原文。丢了只能重新发一个（先 revoke 再 issue）。 |
| loop-2-dev-token | 0 | `/usr/bin/python3 /tmp/v5-cleanroom-kl77srx_/install-loop-2/src/v5adm.py --db /tmp/v5-cleanroom-kl77srx_/data-loop-2/v5.db issue-token --agent cleanroom-dev --name Cleanroom Dev` | agent: cleanroom-dev name:  Cleanroom Dev scope: agent roles: (无)  令牌（只显示这一次，马上收好）： token:4eee5f546824  服务端只存了这个令牌的 SHA-256 哈希，查不回原文。丢了只能重新发一个（先 revoke 再 issue）。 |
| loop-2-token-fingerprints | 0 | `sha256 owner dev` | owner=486e696baa1d dev=4eee5f546824 |
| health-after-start | 0 | `GET /api/open/v1/mcp/health` | {"ok": true, "server": "V5-Platform", "version": "1.3.0", "endpoint": "/api/open/v1/mcp"} |
| loop-2-mcp-initialize | 0 | `JSON-RPC initialize` | {"jsonrpc": "2.0", "id": 1, "result": {"protocolVersion": "2024-11-05", "capabilities": {"tools": {"listChanged": false}}, "serverInfo": {"name": "V5-Platform", "version": "1.3.0"}, "instructions": "这是 WhereverCode V5 平台端点：任务队列 + 频道。先调 tool |
| loop-2-smoke-round-trip | 0 | `tools/call agent_channel_create start_task` | {"channel_id": "5273f52fa5f549ffb9e78a5cabbad89f", "task_id": "b8220c7a68c64044b53d803f527ee163"} |
| stop-before-backup | -15 | `terminate v5_platform.py` | ; stderr: 2026-12-03 07:24:19,399 INFO V5-Platform 1.3.0 listening on http://127.0.0.1:56677 (db=/tmp/v5-cleanroom-kl77srx_/data-loop-2/v5.db, lease=7200s) 2026-12-03 07: |
| loop-2-backup | 0 | `sh <package>/scripts/backup.sh /tmp/v5-cleanroom-kl77srx_/backup-loop-2` | Backup created at /tmp/v5-cleanroom-kl77srx_/backup-loop-2 (contains credentials; protect it accordingly). |
| loop-2-restore | 0 | `sh <package>/scripts/restore.sh /tmp/v5-cleanroom-kl77srx_/backup-loop-2` | Databases restored to /tmp/v5-cleanroom-kl77srx_/data-loop-2. Keep the service stopped until health checks pass. |
| health-after-start | 0 | `GET /api/open/v1/mcp/health` | {"ok": true, "server": "V5-Platform", "version": "1.3.0", "endpoint": "/api/open/v1/mcp"} |
| loop-2-post-restore-smoke | 0 | `tools/call list_tasks` | {"task_id": "b8220c7a68c64044b53d803f527ee163", "task_ids": ["b8220c7a68c64044b53d803f527ee163"]} |
| stop-after-restore-smoke | -15 | `terminate v5_platform.py` | ; stderr: 2026-12-03 07:24:19,956 INFO V5-Platform 1.3.0 listening on http://127.0.0.1:42703 (db=/tmp/v5-cleanroom-kl77srx_/data-loop-2/v5.db, lease=7200s) 2026-12-03 07: |

## Database manifests

### Loop 1

| Database | Bytes | SHA-256 |
| --- | ---: | --- |
| `v5.db` | 294912 | `3fcdc3b968d7d1348deed3dbb224938e9ad365bb044183e3a8de8293e672e894` |
| `awm/arbiter.db` | 32768 | `921c104d444defb5df76ace0196be2ea1978c7de2d3df4cb9f82f41df955286b` |
| `awm/evidence.db` | 24576 | `eb0d7d9c221a2a5647c7198218229edbf0a5fd1e3f8f4ceed43fa474d4fde8b1` |
| `awm/relay.db` | 28672 | `104413c6f558f50ed693bd989c79685848be2516d38b502a3ad963c629061f65` |

### Loop 2

| Database | Bytes | SHA-256 |
| --- | ---: | --- |
| `v5.db` | 294912 | `63b0dca83c6a705d7a4d8503ec895b31df356cfd073891640e52a046d56e3da9` |
| `awm/arbiter.db` | 32768 | `921c104d444defb5df76ace0196be2ea1978c7de2d3df4cb9f82f41df955286b` |
| `awm/evidence.db` | 24576 | `eb0d7d9c221a2a5647c7198218229edbf0a5fd1e3f8f4ceed43fa474d4fde8b1` |
| `awm/relay.db` | 28672 | `104413c6f558f50ed693bd989c79685848be2516d38b502a3ad963c629061f65` |

