#!/usr/bin/env python3
"""admin — admin tool for the WhereverCode platform endpoint (runs on the VPS).

Usage (in the server directory):
    python3 admin.py issue-token --agent <agent-id> --name "<display name>"
        [--scope agent|owner] [--role dev|review|pack]...
    python3 admin.py list-agents
    python3 admin.py revoke-token --agent <agent-id>
    python3 admin.py create-agent-token --agent <agent-id> --name "ChatGPT MCP"
    python3 admin.py list-agent-tokens [--agent <agent-id>]
    python3 admin.py rotate-agent-token --token-id <token-id>
    python3 admin.py revoke-agent-token --token-id <token-id>
    python3 admin.py disable-agent --agent <agent-id>
    python3 admin.py enable-agent --agent <agent-id>
    python3 admin.py set-tool-profile --agent <agent-id> \
        --profile worker_core|worker_review|worker_code|worker_chat|worker_full|none
    python3 admin.py channel-id            # print the WhereverCode channel id
    python3 admin.py list-tasks [--project <id>] [--limit N]
    python3 admin.py show-task --task <task-id>

IMPORTANT: `issue-token` prints the plaintext token ONCE, to this terminal.
The server stores only its SHA-256 hash. Give the printed value to the
token holder yourself (paste it into the App's platform credential form,
or hand it to the token holder) — never write it into a file, a log,
a chat message, or a shell history entry you share. Run this only in a
terminal you trust.
"""

import argparse
import json
import os
import secrets
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from platform import Store, TOKEN_PREFIX, V5_CHANNEL_NAME  # noqa: E402

DEFAULT_DB = os.environ.get("V5_DB") or os.environ.get("V5_DB_PATH") or "data/v5.db"


def new_token():
    return TOKEN_PREFIX + secrets.token_urlsafe(32)


def cmd_issue(args, store):
    if args.scope not in ("agent", "owner"):
        print(f"error: --scope 只能是 agent 或 owner", file=sys.stderr)
        return 2
    token = new_token()
    agent = store.create_agent(args.agent, args.name, token, [args.scope], args.role or [])
    print(f"agent: {agent['id']}")
    print(f"name:  {agent['name']}")
    print(f"scope: {agent['scopes']}")
    print(f"roles: {agent['roles'] or '(无)'}")
    print()
    print("令牌（只显示这一次，马上收好）：")
    print(token)
    print()
    print("服务端只存了这个令牌的 SHA-256 哈希，查不回原文。"
          "丢了只能重新发一个（先 revoke 再 issue）。")
    return 0


def _print_new_token(token, metadata):
    """Display a secret once to the authorized local administrator."""
    print(f"token_id: {metadata['token_id']}")
    print(f"agent:    {metadata['agent_id']}")
    print(f"name:     {metadata['name']}")
    print(f"scope:    {metadata['scopes'] or '(无)'}")
    print(f"roles:    {metadata['roles'] or '(无)'}")
    print("令牌（仅此一次显示，请立即保存到安全凭据库）：")
    print(token)


def cmd_create_agent_token(args, store):
    token = new_token()
    metadata = store.create_agent_token(args.agent, args.name, token)
    _print_new_token(token, metadata)
    return 0


def cmd_list_agent_tokens(args, store):
    for item in store.list_agent_tokens(args.agent):
        state = "已撤销" if item["revoked_at"] else "有效"
        print(f"{item['token_id']}  {item['agent_id']}  {item['name'][:24]:24} "
              f"{item['token_hint']:32} {state}  scope={item['scopes'] or '-'} "
              f"roles={item['roles'] or '-'} created={int(item['created_at'])}")
    return 0


def cmd_revoke_agent_token(args, store):
    if not store.revoke_agent_token(args.token_id):
        print("error: 活跃令牌不存在", file=sys.stderr)
        return 1
    print(f"已撤销令牌 {args.token_id}；基于该令牌签发的 OAuth 凭证也会失效。")
    return 0


def cmd_rotate_agent_token(args, store):
    old = store.get_agent_token(args.token_id)
    if not old or old["revoked_at"] is not None:
        print("error: 活跃令牌不存在", file=sys.stderr)
        return 1
    token = new_token()
    metadata = store.create_agent_token(
        old["agent_id"], args.name or old["name"], token, rotated_from=old["token_id"])
    _print_new_token(token, metadata)
    print("原令牌已撤销。")
    return 0


def cmd_list_agents(args, store):
    for a in store.list_agents():
        state = "启用" if a["enabled"] else "停用"
        print(f"{a['id']:24} {a['name']:20} {a['scopes']:10} "
              f"{a['roles'] or '-':16} {a.get('tool_profile') or '-':14} {state}")
    return 0


def cmd_set_tool_profile(args, store):
    profile = "" if args.profile == "none" else args.profile
    agent = store.set_agent_tool_profile(args.agent, profile)
    print(f"{agent['id']} tool_profile = {agent['tool_profile'] or '(全量)'}")
    return 0


def cmd_revoke(args, store):
    store.revoke_agent(args.agent)
    print(f"已撤销 {args.agent}：它的令牌立即失效。")
    return 0


def cmd_enable(args, store, enabled):
    store.set_agent_enabled(args.agent, enabled)
    print(f"{args.agent} 已{'启用' if enabled else '停用'}。")
    return 0


def cmd_channel(args, store):
    print(store.platform_channel_id())
    return 0


def cmd_list_tasks(args, store):
    tasks = store.for_owner(args.project, limit=args.limit, offset=0)
    for t in tasks:
        print(f"{t['task_id']}  {t['state']:14} {t['assignee_name']:16} {t['title'][:80]}")
    return 0


def cmd_show_task(args, store):
    from platform import owner_view

    task = store.get_task(args.task)
    if task is None:
        print("任务不存在", file=sys.stderr)
        return 1
    print(json.dumps(owner_view(task, store, with_events=True),
                     ensure_ascii=False, indent=2))
    return 0


def main():
    parser = argparse.ArgumentParser(description="WhereverCode platform endpoint admin tool")
    parser.add_argument("--db", default=os.environ.get("V5_DB", DEFAULT_DB))
    sub = parser.add_subparsers(dest="command", required=True)

    p = sub.add_parser("issue-token", help="签发一个 Agent 令牌（只显示一次）")
    p.add_argument("--agent", required=True, help="agent id，如 grok-bot")
    p.add_argument("--name", required=True, help="显示名，如 Grok Bot")
    p.add_argument("--scope", default="agent", help="agent 或 owner（默认 agent）")
    p.add_argument("--role", action="append", default=[],
                   help="dev / review / pack，可重复")

    sub.add_parser("list-agents", help="列出所有 Agent（不显示令牌）")
    p = sub.add_parser("revoke-token", help="撤销一个 Agent（令牌立即失效）")
    p.add_argument("--agent", required=True)
    p = sub.add_parser("create-agent-token", help="为已有 Agent 签发一个可单独撤销的令牌")
    p.add_argument("--agent", required=True)
    p.add_argument("--name", required=True, help="令牌用途/设备名")
    p = sub.add_parser("list-agent-tokens", help="列出令牌元数据（不显示明文）")
    p.add_argument("--agent", help="只查看指定 Agent；默认查看全部")
    p = sub.add_parser("revoke-agent-token", help="撤销单个受管理令牌")
    p.add_argument("--token-id", required=True)
    p = sub.add_parser("rotate-agent-token", help="轮换一个受管理令牌并撤销旧令牌")
    p.add_argument("--token-id", required=True)
    p.add_argument("--name", help="可选的新用途名；默认沿用旧名称")
    p = sub.add_parser("disable-agent", help="停用一个 Agent")
    p.add_argument("--agent", required=True)
    p = sub.add_parser("enable-agent", help="启用一个 Agent")
    p.add_argument("--agent", required=True)
    p = sub.add_parser("set-tool-profile",
                       help="指派 Worker 静态工具 Profile（none=全量）")
    p.add_argument("--agent", required=True)
    p.add_argument("--profile", required=True,
                   choices=["worker_core", "worker_review", "worker_code",
                            "worker_chat", "worker_full", "none"])
    sub.add_parser("channel-id", help=f"打印 {V5_CHANNEL_NAME} 频道 id")
    p = sub.add_parser("list-tasks", help="列出开发任务")
    p.add_argument("--project", default=None)
    p.add_argument("--limit", type=int, default=50)
    p = sub.add_parser("show-task", help="看一个任务的完整状态")
    p.add_argument("--task", required=True)

    args = parser.parse_args()
    # The WhereverCode management surface is intentionally a local CLI owned by the
    # account that owns the database; there is no unauthenticated HTTP
    # endpoint for token administration. Self-host installs usually run it
    # as that account rather than root, so non-root only warns.
    if os.geteuid() != 0:
        print("warning: admin is running as a non-root user; make sure this "
              "account owns the database file", file=sys.stderr)
    store = Store(args.db)
    try:
        if args.command == "issue-token":
            return cmd_issue(args, store)
        if args.command == "list-agents":
            return cmd_list_agents(args, store)
        if args.command == "revoke-token":
            return cmd_revoke(args, store)
        if args.command == "create-agent-token":
            return cmd_create_agent_token(args, store)
        if args.command == "list-agent-tokens":
            return cmd_list_agent_tokens(args, store)
        if args.command == "revoke-agent-token":
            return cmd_revoke_agent_token(args, store)
        if args.command == "rotate-agent-token":
            return cmd_rotate_agent_token(args, store)
        if args.command == "disable-agent":
            return cmd_enable(args, store, False)
        if args.command == "enable-agent":
            return cmd_enable(args, store, True)
        if args.command == "set-tool-profile":
            return cmd_set_tool_profile(args, store)
        if args.command == "channel-id":
            return cmd_channel(args, store)
        if args.command == "list-tasks":
            return cmd_list_tasks(args, store)
        if args.command == "show-task":
            return cmd_show_task(args, store)
        parser.error("未知命令")
    finally:
        store.close()


if __name__ == "__main__":
    raise SystemExit(main())
