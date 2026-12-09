"""Internal owner gate; never accept identity dictionaries from request bodies."""
def issue_wake_approval(store, approvals, token, audience, request_id, actor, project, channel, seat, message_id, expires, verify_scope):
    owner=store.authenticate(token,audience)
    if 'owner' not in owner.get('scopes',[]) or not owner.get('enabled'):
        raise PermissionError('owner required')
    if verify_scope(owner['id'],actor,project,channel,seat,message_id) is not True:
        raise PermissionError('scope not established')
    approvals.record_owner_approval(request_id,actor,project,channel,seat,message_id,expires)
    return {'request_id':request_id,'state':'approved','issued_by':owner['id']}
