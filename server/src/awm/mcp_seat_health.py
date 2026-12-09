"""Conservative seat diagnosis. Recommendations are not execution grants."""

def diagnose(instances, active_tasks, pending_wake):
    if not isinstance(instances,list) or not isinstance(active_tasks,list) or type(pending_wake) is not bool:
        raise ValueError('explicit observations required')
    if any(not isinstance(i,dict) for i in instances):
        raise ValueError('invalid instance')
    fresh=[i for i in instances if i.get('fresh') is True and i.get('state')=='online']
    if active_tasks or pending_wake or any(i.get('answering') is True for i in instances):
        return 'reconcile_inflight'
    if any(i.get('healthy') is True and i.get('accepting') is True for i in fresh):
        return 'available'
    if fresh or any(i.get('fresh') is True and i.get('state')=='background' for i in instances):
        return 'inspect_health_or_pause'
    if any(i.get('state') in ('online','background') and i.get('fresh') is not False for i in instances):
        return 'verify_heartbeat'
    return 'verify_offline_before_wake'


def normalize_instance(row, now, ttl):
    """Adapt raw snapshot rows; unknown timestamps/flags remain unknown."""
    import math
    def number(v):
        return type(v) in (int,float) and math.isfinite(v)
    def flag(v):
        return bool(v) if type(v) in (bool,int) and v in (0,1) else None
    if not isinstance(row,dict) or not number(now) or not number(ttl) or ttl <= 0:
        raise ValueError('invalid observation')
    seen=row.get('last_seen')
    state=row.get('state')
    fresh=None
    if number(seen) and 0 <= seen <= now and state in ('online','background','offline'):
        fresh=state!='offline' and now-seen<=ttl
    return dict(row, fresh=fresh, healthy=flag(row.get('healthy')), accepting=flag(row.get('accepting')))
