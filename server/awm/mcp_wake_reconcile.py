"""Classify canonical wake evidence without inferring execution from transport."""
def reconcile(approval,event,platform_verified=False):
    if not isinstance(approval,dict) or not isinstance(event,dict):
        return 'reconcile_only'
    payload=event.get('payload')
    if not isinstance(payload,dict) or event.get('kind')!='mention' or event.get('source_ref')!='msg:'+approval['message_id'] or event.get('source_agent_id')!=approval['actor'] or event.get('target_agent_id')!=approval['seat'] or payload.get('channel_id')!=approval['channel'] or payload.get('message_id')!=approval['message_id']:
        return 'evidence_mismatch'
    if platform_verified is True:
        return 'platform_execution_verified'
    state=event.get('state')
    if state=='completed' and event.get('execution_complete') is True:
        return 'engine_completion_reported'
    if state in ('queued','leased','transport_accepted'):
        return state
    return 'reconcile_only'
