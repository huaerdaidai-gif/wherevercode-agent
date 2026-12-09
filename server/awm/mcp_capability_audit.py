"""Read-only capability negotiation; never infer authorization from tool names."""

GROUPS = {
    'queue': ('list_my_tasks', 'claim_task', 'start_rework', 'heartbeat', 'report_progress', 'submit_result', 'release_task'),
    'coordination': ('start_task', 'get_task', 'list_tasks', 'list_agents', 'decide_task', 'request_rework', 'cancel_task', 'reassign_task', 'requeue_task'),
    'supervision': ('supervision_snapshot', 'get_task_field', 'get_event_field'),
    'presence': ('agent_channel_seat_register', 'agent_channel_seat_heartbeat', 'agent_channel_seat_instances'),
    'channel': ('agent_channel_post', 'agent_channel_messages', 'agent_channel_claim', 'agent_channel_claim_renew', 'agent_channel_claim_release'),
}


def audit_tools(response):
    """Accept a complete MCP tools/list result; fail closed on partial pages."""
    if not isinstance(response, dict) or response.get('nextCursor') is not None:
        raise ValueError('complete tools/list required')
    tools = response.get('tools')
    if not isinstance(tools, list):
        raise ValueError('tools list required')
    names = set()
    for tool in tools:
        if not isinstance(tool, dict) or not isinstance(tool.get('name'), str) or not tool['name'] or tool['name'] in names:
            raise ValueError('invalid or duplicate tool name')
        names.add(tool['name'])
    return {group: {'advertised': [n for n in required if n in names],
                    'missing': [n for n in required if n not in names],
                    'authorization_verified': False}
            for group, required in GROUPS.items()}
