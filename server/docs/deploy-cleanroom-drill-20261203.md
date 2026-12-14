# WhereverCode self-host clean-room drill report

- Temporary root: `/data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz`
- Result: PASSED
- Network boundary: localhost only; no production host, production data, or real operator credential is touched.
- Generated agent tokens are represented by SHA-256 fingerprints only; plaintext tokens are not recorded.

## Per-step records

| Step | Return code | Command | Output summary |
| --- | ---: | --- | --- |
| loop-1-install | 0 | `sh <package>/scripts/install.sh /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/install-loop-1` | Package staged at /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/install-loop-1; data directory: /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/data-loop-1 Review /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7 |
| loop-1-owner-token | 0 | `/data/data/com.termux/files/usr/bin/python3 /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/install-loop-1/src/admin.py --db /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/data-loop-1/v5.db issue-token --agent cleanroom-owner --name Cleanroom Owner --scope owner` | agent: cleanroom-owner name:  Cleanroom Owner scope: owner roles: (无)  令牌（只显示这一次，马上收好）： token:fcc6ac7e6a29  服务端只存了这个令牌的 SHA-256 哈希，查不回原文。丢了只能重新发一个（先 revoke 再 issue）。; stderr: warning: admin is running as a non-root user; make sure this account owns the database file |
| loop-1-dev-token | 0 | `/data/data/com.termux/files/usr/bin/python3 /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/install-loop-1/src/admin.py --db /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/data-loop-1/v5.db issue-token --agent cleanroom-dev --name Cleanroom Dev` | agent: cleanroom-dev name:  Cleanroom Dev scope: agent roles: (无)  令牌（只显示这一次，马上收好）： token:659e4d7f0b8a  服务端只存了这个令牌的 SHA-256 哈希，查不回原文。丢了只能重新发一个（先 revoke 再 issue）。; stderr: warning: admin is running as a non-root user; make sure this account owns the database file |
| loop-1-token-fingerprints | 0 | `sha256 owner dev` | owner=fcc6ac7e6a29 dev=659e4d7f0b8a |
| health-after-start | 0 | `GET /api/open/v1/mcp/health` | {"ok": true, "server": "WhereverCode-Platform", "version": "1.3.0", "endpoint": "/api/open/v1/mcp"} |
| loop-1-mcp-initialize | 0 | `JSON-RPC initialize` | {"jsonrpc": "2.0", "id": 1, "result": {"protocolVersion": "2024-11-05", "capabilities": {"tools": {"listChanged": false}}, "serverInfo": {"name": "WhereverCode-Platform", "version": "1.3.0"}, "instructions": "这是 WhereverCode 平台端点：任务队列 + 频道。先调 tool |
| loop-1-smoke-round-trip | 0 | `tools/call agent_channel_create start_task` | {"channel_id": "09f986d8b7e24bc98a17f0c628bbec74", "task_id": "3d496031201342f288779af04a753f5a"} |
| stop-before-backup | -15 | `terminate platform.py` | ; stderr: 2026-12-09 12:13:04,090 INFO WhereverCode-Platform 1.3.0 listening on http://127.0.0.1:39057 (db=/data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/data-loop-1/wherevercode. |
| loop-1-backup | 0 | `sh <package>/scripts/backup.sh /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/backup-loop-1` | Backup created at /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/backup-loop-1 (contains credentials; protect it accordingly). |
| loop-1-restore | 0 | `sh <package>/scripts/restore.sh /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/backup-loop-1` | Databases restored to /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/data-loop-1. Keep the service stopped until health checks pass. |
| health-after-start | 0 | `GET /api/open/v1/mcp/health` | {"ok": true, "server": "WhereverCode-Platform", "version": "1.3.0", "endpoint": "/api/open/v1/mcp"} |
| loop-1-post-restore-smoke | 0 | `tools/call list_tasks` | {"task_id": "3d496031201342f288779af04a753f5a", "task_ids": ["3d496031201342f288779af04a753f5a"]} |
| stop-after-restore-smoke | -15 | `terminate platform.py` | ; stderr: 2026-12-09 12:13:04,891 INFO WhereverCode-Platform 1.3.0 listening on http://127.0.0.1:37627 (db=/data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/data-loop-1/wherevercode. |
| upgrade-check | 0 | `sh <package>/scripts/upgrade.sh /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/install-loop-1` | Scaffold upgraded at /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/install-loop-1; config and data were preserved. Stop the service during runtime upgrades; verify health after the reviewed server package is installed. |
| loop-2-install | 0 | `sh <package>/scripts/install.sh /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/install-loop-2` | Package staged at /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/install-loop-2; data directory: /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/data-loop-2 Review /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7 |
| loop-2-owner-token | 0 | `/data/data/com.termux/files/usr/bin/python3 /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/install-loop-2/src/admin.py --db /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/data-loop-2/v5.db issue-token --agent cleanroom-owner --name Cleanroom Owner --scope owner` | agent: cleanroom-owner name:  Cleanroom Owner scope: owner roles: (无)  令牌（只显示这一次，马上收好）： token:c314682ddff9  服务端只存了这个令牌的 SHA-256 哈希，查不回原文。丢了只能重新发一个（先 revoke 再 issue）。; stderr: warning: admin is running as a non-root user; make sure this account owns the database file |
| loop-2-dev-token | 0 | `/data/data/com.termux/files/usr/bin/python3 /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/install-loop-2/src/admin.py --db /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/data-loop-2/v5.db issue-token --agent cleanroom-dev --name Cleanroom Dev` | agent: cleanroom-dev name:  Cleanroom Dev scope: agent roles: (无)  令牌（只显示这一次，马上收好）： token:70af3f724807  服务端只存了这个令牌的 SHA-256 哈希，查不回原文。丢了只能重新发一个（先 revoke 再 issue）。; stderr: warning: admin is running as a non-root user; make sure this account owns the database file |
| loop-2-token-fingerprints | 0 | `sha256 owner dev` | owner=c314682ddff9 dev=70af3f724807 |
| health-after-start | 0 | `GET /api/open/v1/mcp/health` | {"ok": true, "server": "WhereverCode-Platform", "version": "1.3.0", "endpoint": "/api/open/v1/mcp"} |
| loop-2-mcp-initialize | 0 | `JSON-RPC initialize` | {"jsonrpc": "2.0", "id": 1, "result": {"protocolVersion": "2024-11-05", "capabilities": {"tools": {"listChanged": false}}, "serverInfo": {"name": "WhereverCode-Platform", "version": "1.3.0"}, "instructions": "这是 WhereverCode 平台端点：任务队列 + 频道。先调 tool |
| loop-2-smoke-round-trip | 0 | `tools/call agent_channel_create start_task` | {"channel_id": "248f551697594ab881bcea9a70044ace", "task_id": "70d0c2a5ad3f4591ab073bea2313590a"} |
| stop-before-backup | -15 | `terminate platform.py` | ; stderr: 2026-12-09 12:13:06,778 INFO WhereverCode-Platform 1.3.0 listening on http://127.0.0.1:45199 (db=/data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/data-loop-2/wherevercode. |
| loop-2-backup | 0 | `sh <package>/scripts/backup.sh /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/backup-loop-2` | Backup created at /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/backup-loop-2 (contains credentials; protect it accordingly). |
| loop-2-restore | 0 | `sh <package>/scripts/restore.sh /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/backup-loop-2` | Databases restored to /data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/data-loop-2. Keep the service stopped until health checks pass. |
| health-after-start | 0 | `GET /api/open/v1/mcp/health` | {"ok": true, "server": "WhereverCode-Platform", "version": "1.3.0", "endpoint": "/api/open/v1/mcp"} |
| loop-2-post-restore-smoke | 0 | `tools/call list_tasks` | {"task_id": "70d0c2a5ad3f4591ab073bea2313590a", "task_ids": ["70d0c2a5ad3f4591ab073bea2313590a"]} |
| stop-after-restore-smoke | -15 | `terminate platform.py` | ; stderr: 2026-12-09 12:13:07,702 INFO WhereverCode-Platform 1.3.0 listening on http://127.0.0.1:46051 (db=/data/data/com.termux/files/usr/tmp/cleanroom-bmcn_7rz/data-loop-2/wherevercode. |

## Database manifests

### Loop 1

| Database | Bytes | SHA-256 |
| --- | ---: | --- |
| `v5.db` | 294912 | `464e1f1b04fd040c8edd97600f46b60e5b457f1a35823dc3b53e0a79c3d963b1` |
| `awm/arbiter.db` | 32768 | `394dd2e145f6fb7905c96249782a1e6402b8a1ddcde11dc0b4c038ce87f915f4` |
| `awm/evidence.db` | 24576 | `7993bba8dd1d08d4d51da22a9dff58abd456889637c5a9d14dd27f8518231fee` |
| `awm/relay.db` | 28672 | `225b7d131a0a5f61da2d0f4a752a5fc9745bf479086122c32485a5617e4d1b83` |

### Loop 2

| Database | Bytes | SHA-256 |
| --- | ---: | --- |
| `v5.db` | 294912 | `741cbc4524cef544b8453407972262d6175d7e061cb9b2d7283e908c37368f10` |
| `awm/arbiter.db` | 32768 | `394dd2e145f6fb7905c96249782a1e6402b8a1ddcde11dc0b4c038ce87f915f4` |
| `awm/evidence.db` | 24576 | `7993bba8dd1d08d4d51da22a9dff58abd456889637c5a9d14dd27f8518231fee` |
| `awm/relay.db` | 28672 | `225b7d131a0a5f61da2d0f4a752a5fc9745bf479086122c32485a5617e4d1b83` |

