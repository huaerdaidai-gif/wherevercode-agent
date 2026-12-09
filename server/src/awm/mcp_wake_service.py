"""Internal composition of canonical scope checks and single-use approval."""
from .mcp_scope import verify_scope
from .mcp_owner_gate import issue_wake_approval
from .mcp_wake_dispatch import dispatch_approved

def issue(store, approvals, token, audience, request_id, actor, project, channel, seat, message_id, expires):
    return issue_wake_approval(store,approvals,token,audience,request_id,actor,project,channel,seat,message_id,expires,lambda owner,*scope:verify_scope(store,*scope))

def dispatch(store, approvals, engine, token, audience, request_id, project, channel, seat, message_id):
    actor=store.authenticate(token,audience)['id']
    if not verify_scope(store,actor,project,channel,seat,message_id):
        raise PermissionError('scope revoked or invalid')
    message=store._message_dict(message_id)
    return dispatch_approved(engine,approvals,request_id,actor,project,message,seat)
