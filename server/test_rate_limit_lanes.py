# Rate-limit lanes (2026-12-20): app poll/heartbeat traffic must not
# starve the same seat's connector tool calls (Claude review search
# hit 429 because both shared one 60/min bucket).
import unittest

import platform as vp


class _Store:
    pass


def _store():
    # check_rate_limit only needs _lock and _rate; build a bare Store
    # without touching disk.
    import threading
    store = object.__new__(vp.Store)
    store._lock = threading.RLock()
    store._rate = {}
    return store


class TestRateLimitLanes(unittest.TestCase):
    def test_poll_lane_does_not_consume_tool_lane(self):
        store = _store()
        for _ in range(vp.RATE_POLL_PER_MINUTE):
            self.assertEqual(store.check_rate_limit("claude", "poll"), 0)
        self.assertGreater(store.check_rate_limit("claude", "poll"), 0)
        # Tool lane untouched: connector calls still pass.
        for _ in range(50):
            self.assertEqual(store.check_rate_limit("claude", "tool"), 0)

    def test_tool_lane_limit_and_other_agent_isolated(self):
        store = _store()
        for _ in range(vp.RATE_PER_MINUTE):
            self.assertEqual(store.check_rate_limit("claude"), 0)
        self.assertGreater(store.check_rate_limit("claude"), 0)
        self.assertEqual(store.check_rate_limit("gemini"), 0)
        self.assertEqual(store.check_rate_limit("claude", "device"), 0)

    def test_poll_tools_classified(self):
        for name in ("agent_channel_messages",
                     "agent_channel_seat_heartbeat",
                     "agent_channel_claim_renew", "inbox_poll",
                     "heartbeat"):
            self.assertIn(name, vp.RATE_POLL_TOOLS)
        for name in ("github_search_code", "github_compare",
                     "agent_channel_post", "claim_task"):
            self.assertNotIn(name, vp.RATE_POLL_TOOLS)


if __name__ == "__main__":
    unittest.main()
