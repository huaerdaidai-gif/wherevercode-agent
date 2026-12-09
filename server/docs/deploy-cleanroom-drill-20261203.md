# V5 self-host clean-room drill report

- Temporary root: `/tmp/v5-cleanroom-cd3ctsao`
- Result: PASSED
- Network boundary: localhost only; no production host, production data, or real operator credential is touched.
- Generated agent tokens are represented by SHA-256 fingerprints only; plaintext tokens are not recorded.

## Per-step records

| Step | Return code | Command | Output summary |
| --- | ---: | --- | --- |
| loop-1-install | 0 | `sh <package>/scripts/install.sh /tmp/v5-cleanroom-cd3ctsao/install-loop-1` | Package staged at /tmp/v5-cleanroom-cd3ctsao/install-loop-1; data directory: /tmp/v5-cleanroom-cd3ctsao/data-loop-1 Review /tmp/v5-cleanroom-cd3ctsao/install-loop-1/config/env, then issue agent tokens with src/v5adm.py and enable one of the |
| loop-1-owner-token | 0 | `/opt/python3.12/bin/python3 /tmp/v5-cleanroom-cd3ctsao/install-loop-1/src/v5adm.py --db /tmp/v5-cleanroom-cd3ctsao/data-loop-1/v5.db issue-token --agent cleanroom-owner --name Cleanroom Owner --scope owner` | agent: cleanroom-owner name:  Cleanroom Owner scope: owner roles: (无)  令牌（只显示这一次，马上收好）： token:66a5a0bbfe98  服务端只存了这个令牌的 SHA-256 哈希，查不回原文。丢了只能重新发一个（先 revoke 再 issue）。; stderr: warning: v5adm is running as a non-root user; make sure this account owns the database file |
| loop-1-dev-token | 0 | `/opt/python3.12/bin/python3 /tmp/v5-cleanroom-cd3ctsao/install-loop-1/src/v5adm.py --db /tmp/v5-cleanroom-cd3ctsao/data-loop-1/v5.db issue-token --agent cleanroom-dev --name Cleanroom Dev` | agent: cleanroom-dev name:  Cleanroom Dev scope: agent roles: (无)  令牌（只显示这一次，马上收好）： token:5fd2b6167b64  服务端只存了这个令牌的 SHA-256 哈希，查不回原文。丢了只能重新发一个（先 revoke 再 issue）。; stderr: warning: v5adm is running as a non-root user; make sure this account owns the database file |
| loop-1-token-fingerprints | 0 | `sha256 owner dev` | owner=66a5a0bbfe98 dev=5fd2b6167b64 |
| health-after-start | 0 | `GET /api/open/v1/mcp/health` | {"ok": true, "server": "V5-Platform", "version": "1.3.0", "endpoint": "/api/open/v1/mcp"} |
| loop-1-mcp-initialize | 0 | `JSON-RPC initialize` | {"jsonrpc": "2.0", "id": 1, "result": {"protocolVersion": "2024-11-05", "capabilities": {"tools": {"listChanged": false}}, "serverInfo": {"name": "V5-Platform", "version": "1.3.0"}, "instructions": "这是 WhereverCode V5 平台端点：任务队列 + 频道。先调 tool |
| loop-1-smoke-round-trip | 0 | `tools/call agent_channel_create start_task` | {"channel_id": "6531ea6240ad4c47a029e78dd84f3472", "task_id": "0e8e4c79ee144a07b64d8b64f3d0373e"} |
| stop-before-backup | -15 | `terminate v5_platform.py` | ; stderr: 2026-12-03 14:19:24,464 INFO V5-Platform 1.3.0 listening on http://127.0.0.1:51683 (db=/tmp/v5-cleanroom-cd3ctsao/data-loop-1/v5.db, lease=7200s) 2026-12-03 14: |
| loop-1-backup | 0 | `sh <package>/scripts/backup.sh /tmp/v5-cleanroom-cd3ctsao/backup-loop-1` | Backup created at /tmp/v5-cleanroom-cd3ctsao/backup-loop-1 (contains credentials; protect it accordingly). |
| loop-1-restore | 0 | `sh <package>/scripts/restore.sh /tmp/v5-cleanroom-cd3ctsao/backup-loop-1` | Databases restored to /tmp/v5-cleanroom-cd3ctsao/data-loop-1. Keep the service stopped until health checks pass. |
| health-after-start | 0 | `GET /api/open/v1/mcp/health` | {"ok": true, "server": "V5-Platform", "version": "1.3.0", "endpoint": "/api/open/v1/mcp"} |
| loop-1-post-restore-smoke | 0 | `tools/call list_tasks` | {"task_id": "0e8e4c79ee144a07b64d8b64f3d0373e", "task_ids": ["0e8e4c79ee144a07b64d8b64f3d0373e"]} |
| stop-after-restore-smoke | -15 | `terminate v5_platform.py` | ; stderr: 2026-12-03 14:19:25,197 INFO V5-Platform 1.3.0 listening on http://127.0.0.1:39329 (db=/tmp/v5-cleanroom-cd3ctsao/data-loop-1/v5.db, lease=7200s) 2026-12-03 14: |
| upgrade-check | 0 | `sh <package>/scripts/upgrade.sh /tmp/v5-cleanroom-cd3ctsao/install-loop-1` | Scaffold upgraded at /tmp/v5-cleanroom-cd3ctsao/install-loop-1; config and data were preserved. Stop the service during runtime upgrades; verify health after the reviewed server package is installed. |
| loop-2-install | 0 | `sh <package>/scripts/install.sh /tmp/v5-cleanroom-cd3ctsao/install-loop-2` | Package staged at /tmp/v5-cleanroom-cd3ctsao/install-loop-2; data directory: /tmp/v5-cleanroom-cd3ctsao/data-loop-2 Review /tmp/v5-cleanroom-cd3ctsao/install-loop-2/config/env, then issue agent tokens with src/v5adm.py and enable one of the |
| loop-2-owner-token | 0 | `/opt/python3.12/bin/python3 /tmp/v5-cleanroom-cd3ctsao/install-loop-2/src/v5adm.py --db /tmp/v5-cleanroom-cd3ctsao/data-loop-2/v5.db issue-token --agent cleanroom-owner --name Cleanroom Owner --scope owner` | agent: cleanroom-owner name:  Cleanroom Owner scope: owner roles: (无)  令牌（只显示这一次，马上收好）： token:2c705245a321  服务端只存了这个令牌的 SHA-256 哈希，查不回原文。丢了只能重新发一个（先 revoke 再 issue）。; stderr: warning: v5adm is running as a non-root user; make sure this account owns the database file |
| loop-2-dev-token | 0 | `/opt/python3.12/bin/python3 /tmp/v5-cleanroom-cd3ctsao/install-loop-2/src/v5adm.py --db /tmp/v5-cleanroom-cd3ctsao/data-loop-2/v5.db issue-token --agent cleanroom-dev --name Cleanroom Dev` | agent: cleanroom-dev name:  Cleanroom Dev scope: agent roles: (无)  令牌（只显示这一次，马上收好）： token:ec75ba662493  服务端只存了这个令牌的 SHA-256 哈希，查不回原文。丢了只能重新发一个（先 revoke 再 issue）。; stderr: warning: v5adm is running as a non-root user; make sure this account owns the database file |
| loop-2-token-fingerprints | 0 | `sha256 owner dev` | owner=2c705245a321 dev=ec75ba662493 |
| health-after-start | 0 | `GET /api/open/v1/mcp/health` | {"ok": true, "server": "V5-Platform", "version": "1.3.0", "endpoint": "/api/open/v1/mcp"} |
| loop-2-mcp-initialize | 0 | `JSON-RPC initialize` | {"jsonrpc": "2.0", "id": 1, "result": {"protocolVersion": "2024-11-05", "capabilities": {"tools": {"listChanged": false}}, "serverInfo": {"name": "V5-Platform", "version": "1.3.0"}, "instructions": "这是 WhereverCode V5 平台端点：任务队列 + 频道。先调 tool |
| loop-2-smoke-round-trip | 0 | `tools/call agent_channel_create start_task` | {"channel_id": "c1fe3f158cae4aecacaec0b4bdb6985d", "task_id": "9b96c41369094a7590a8f47bec25f6ae"} |
| stop-before-backup | -15 | `terminate v5_platform.py` | ; stderr: 2026-12-03 14:19:27,055 INFO V5-Platform 1.3.0 listening on http://127.0.0.1:57347 (db=/tmp/v5-cleanroom-cd3ctsao/data-loop-2/v5.db, lease=7200s) 2026-12-03 14: |
| loop-2-backup | 0 | `sh <package>/scripts/backup.sh /tmp/v5-cleanroom-cd3ctsao/backup-loop-2` | Backup created at /tmp/v5-cleanroom-cd3ctsao/backup-loop-2 (contains credentials; protect it accordingly). |
| loop-2-restore | 0 | `sh <package>/scripts/restore.sh /tmp/v5-cleanroom-cd3ctsao/backup-loop-2` | Databases restored to /tmp/v5-cleanroom-cd3ctsao/data-loop-2. Keep the service stopped until health checks pass. |
| health-after-start | 0 | `GET /api/open/v1/mcp/health` | {"ok": true, "server": "V5-Platform", "version": "1.3.0", "endpoint": "/api/open/v1/mcp"} |
| loop-2-post-restore-smoke | 0 | `tools/call list_tasks` | {"task_id": "9b96c41369094a7590a8f47bec25f6ae", "task_ids": ["9b96c41369094a7590a8f47bec25f6ae"]} |
| stop-after-restore-smoke | -15 | `terminate v5_platform.py` | ; stderr: 2026-12-03 14:19:27,782 INFO V5-Platform 1.3.0 listening on http://127.0.0.1:59367 (db=/tmp/v5-cleanroom-cd3ctsao/data-loop-2/v5.db, lease=7200s) 2026-12-03 14: |

## Database manifests

### Loop 1

| Database | Bytes | SHA-256 |
| --- | ---: | --- |
| `v5.db` | 294912 | `4b3d6cb8c24e4857c8551414a6e0ed3d01ef9ed09a707f05980913bb995f730d` |
| `awm/arbiter.db` | 32768 | `53391d2bec6145730adfa183462270ddffb87a9a9b95009b848e70cde7746896` |
| `awm/evidence.db` | 24576 | `db1d97d73f1d2d216dcaf4515f1f1d806a4867612f6468ec0287bf383677a144` |
| `awm/relay.db` | 28672 | `baea6e3052e619565a89448b36445069fbd47c0a5392a6d2b73924e1905485ab` |

### Loop 2

| Database | Bytes | SHA-256 |
| --- | ---: | --- |
| `v5.db` | 294912 | `499f6d6f54af3516488f6ca1c97bda446781734077caea5870130c8c52d08407` |
| `awm/arbiter.db` | 32768 | `53391d2bec6145730adfa183462270ddffb87a9a9b95009b848e70cde7746896` |
| `awm/evidence.db` | 24576 | `db1d97d73f1d2d216dcaf4515f1f1d806a4867612f6468ec0287bf383677a144` |
| `awm/relay.db` | 28672 | `baea6e3052e619565a89448b36445069fbd47c0a5392a6d2b73924e1905485ab` |
