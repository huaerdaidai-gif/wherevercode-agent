"""Wake adapters. The engine does not import this package.

Each adapter registers itself through ``AgentWakeEngine.register_transport``
or the built-in webhook sender. None of them edit lease, dedup, budget,
unknown, or receipt code.
"""
