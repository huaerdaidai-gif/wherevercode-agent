"""Exponential backoff with optional multiplicative jitter.

Pure standard library. No platform imports and no side effects.
"""

from __future__ import annotations

import random


def next_delay(
    attempt: int,
    *,
    base: float = 1.0,
    factor: float = 2.0,
    cap: float = 60.0,
    jitter: float = 0.0,
    rng=None,
) -> float:
    """Delay for one attempt, ``min(cap, base * factor ** attempt)``."""
    if attempt < 0:
        raise ValueError("attempt must be >= 0")
    if base <= 0:
        raise ValueError("base must be > 0")
    if cap <= 0:
        raise ValueError("cap must be > 0")

    value = min(cap, base * factor ** attempt)
    if jitter > 0:
        sampler = rng.uniform if rng is not None else random.uniform
        value = value * (1.0 + sampler(-jitter, jitter))
    return float(value)


def delay_schedule(n: int, **kwargs) -> list[float]:
    """Delays for attempts ``0..n-1``, with ``kwargs`` passed to ``next_delay``."""
    if n < 0:
        raise ValueError("n must be >= 0")
    return [next_delay(attempt, **kwargs) for attempt in range(n)]
