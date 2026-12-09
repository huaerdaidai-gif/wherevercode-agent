"""Bounded recovery for read-only MCP probes; mutations require reconciliation."""
from dataclasses import dataclass

@dataclass(frozen=True)
class ProbeResult:
    state: str
    attempts: int
    value: object = None
    errors: tuple = ()


def probe_readonly(probes):
    """Try at most three caller-supplied read-only diagnostic paths.

    The caller must supply genuinely read-only, independently bounded probes.
    Authorization failures and unexpected programming errors propagate.
    """
    errors = []
    for attempt, probe in enumerate(probes, 1):
        if attempt > 3:
            break
        try:
            return ProbeResult('observed', attempt, probe(), tuple(errors))
        except (TimeoutError, ConnectionError) as exc:
            errors.append(type(exc).__name__)
    return ProbeResult('blocked', len(errors), errors=tuple(errors))


def mutation_recovery(receipt):
    """Unknown outcomes are never automatically retried."""
    if receipt == 'confirmed_applied':
        return 'complete'
    if receipt == 'confirmed_not_applied':
        return 'reauthorize'
    return 'reconcile_only'
