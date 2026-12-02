"""Fail-closed wake preflight; does not grant or execute a wake."""

def wake_preflight(observation):
    if not isinstance(observation,dict):
        raise ValueError('observation required')
    required=('offline_verified','tasks_clear','claims_clear','wake_clear','scope_verified','quota_verified')
    missing=[key for key in required if observation.get(key) is not True]
    return {'eligible_for_authorization':not missing,'blockers':missing,'executed':False}
