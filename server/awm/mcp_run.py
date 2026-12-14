"""Explicit single-cycle WhereverCode supervision entry point; no background daemon."""
import argparse
import json
import os
from pathlib import Path
from .mcp_checkpoint import Checkpoints
from .mcp_event_inbox import EventInbox
from .mcp_supervisor import supervise_once
from .mcp_transport import ReadTransport


def run_cycle(project, state_dir, transports):
    directory = Path(state_dir)
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    if directory.is_symlink() or directory.stat().st_mode & 0o077:
        raise PermissionError('private state directory required')
    checkpoint = Checkpoints(directory/'checkpoint.db')
    try:
        inbox = EventInbox(directory/'events.db')
        try:
            return supervise_once(project, checkpoint, transports, inbox.consume)
        finally:
            inbox.close()
    finally:
        checkpoint.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--project', required=True)
    parser.add_argument('--state-dir', required=True)
    parser.add_argument('--endpoint', required=True)
    args = parser.parse_args()
    token = os.environ.get('V5_MCP_TOKEN')
    if not token:
        parser.error('V5_MCP_TOKEN required')
    result = run_cycle(args.project, args.state_dir, [ReadTransport(args.endpoint, token)])
    print(json.dumps(result))
    return 0 if result['state'] == 'observed' else 1

if __name__ == '__main__':
    raise SystemExit(main())
