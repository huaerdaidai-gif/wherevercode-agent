"""Server-side composition; caller must supply authenticated actor and canonical message."""
from awm.mcp_wake_adapter import enqueue_existing_mention

def dispatch_approved(engine, approvals, request_id, actor, project, message, target):
    def authorize(message_id, channel, sender, seat):
        if sender != actor:
            return False
        return approvals.consume(request_id,actor,project,channel,seat,message_id)
    try:
        return enqueue_existing_mention(engine,message,target,authorize)
    except PermissionError:
        raise
    except (TimeoutError,ConnectionError,OSError):
        return {'state':'reconcile_only','execution_verified':False}
