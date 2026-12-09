"""Adapter for already-authorized structured channel events.
No pump, credential issuance or synthetic message creation.
"""

def enqueue_existing_mention(engine, message, target, authorize):
    if not isinstance(message,dict) or not isinstance(target,str) or not target:
        raise ValueError('invalid event')
    fields=('id','channel_id','agent_id')
    if any(not isinstance(message.get(k),str) or not message[k] for k in fields):
        raise ValueError('missing message identity')
    mentions=message.get('mentions')
    if not isinstance(mentions,list) or any(not isinstance(x,str) for x in mentions) or target not in mentions or target==message['agent_id']:
        raise PermissionError('not an explicit recipient')
    if authorize(message['id'],message['channel_id'],message['agent_id'],target) is not True:
        raise PermissionError('authorization not verified')
    result=engine.ingest_structured_mention(message_id=message['id'],channel_id=message['channel_id'],sender_id=message['agent_id'],target_agent_id=target,mentions=mentions)
    if not isinstance(result,dict) or result.get('accepted') is not True:
        return {'state':'not_confirmed','execution_verified':False}
    event_id=result.get('event_id')
    if not isinstance(event_id,str) or not event_id or result.get('target_agent_id')!=target:
        raise ValueError('invalid wake receipt')
    return {'state':'enqueued','event_id':event_id,'duplicate':result.get('duplicate') is True,'execution_verified':False}
