"""One bounded read-only supervision cycle using an injected MCP transport."""
from .mcp_recovery import probe_readonly


def supervise_once(project, checkpoints, transports, consume, limit=100):
    if not isinstance(project, str) or not project.strip():
        raise ValueError('explicit project required')
    if type(limit) is not int or not 1 <= limit <= 200:
        raise ValueError('invalid limit')
    cursor = checkpoints.read(project, 'events')
    args = {'project_id': project, 'after_seq': cursor, 'limit': limit}
    observed = probe_readonly((lambda t=t: t('supervision_snapshot', dict(args))) for t in transports)
    if observed.state != 'observed':
        return {'state': 'blocked', 'attempts': observed.attempts}
    page = observed.value
    if not isinstance(page, dict) or page.get('authorized') is not True:
        raise PermissionError('snapshot authorization not established')
    events = page.get('events')
    end = page.get('next_after_seq')
    if not isinstance(events, list) or type(end) is not int or not cursor <= end <= 2**63-1:
        raise ValueError('invalid event page')
    last = cursor
    for event in events:
        if not isinstance(event, dict) or event.get('_record_stub') or type(event.get('seq')) is not int or not last < event['seq'] <= end:
            raise ValueError('incomplete or unordered event page')
        last = event['seq']
    if last != end:
        raise ValueError('cursor exceeds delivered events')
    # Consumer must be durable and idempotent by project/seq. Failure leaves cursor unchanged.
    for event in events:
        consume(project, event)
    if not checkpoints.advance(project, 'events', cursor, end):
        return {'state': 'conflict', 'cursor': checkpoints.read(project, 'events')}
    return {'state': 'observed', 'cursor': end, 'events': len(events)}
