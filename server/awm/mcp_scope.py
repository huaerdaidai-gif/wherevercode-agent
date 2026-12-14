"""Internal scope predicate over canonical WhereverCode records, not request claims."""
def verify_scope(store,actor,project,channel,seat,message_id):
    if actor==seat or not store.authorizing_grant(actor,project,channel): return False
    members=store.channel_member_ids(channel)
    if actor not in members or seat not in members: return False
    for identity in (actor,seat):
        agent=store.get_agent(identity)
        if not agent or not agent.get('enabled'): return False
    msg=store._message_dict(message_id)
    return bool(msg and msg.get('channel_id')==channel and msg.get('agent_id')==actor and not msg.get('recalled') and isinstance(msg.get('mentions'),list) and seat in msg['mentions'])
