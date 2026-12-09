"""
Unit tests for Seat Status Governance & State Machine
Verifies:
1. Muse fresh presence activity yet offline bug reproduced and resolved.
2. Differentiation between online, working, unknown, and offline.
3. Bridge instance fresh/age consistency and transient disconnect resilience.
4. Old instance purging on restart and no-instance fallback.
"""
import unittest
import time
from seat_state_governance import (
    SeatInstance,
    SeatPresence,
    SeatStatusGovernor,
    HEARTBEAT_TIMEOUT_FRESH,
    HEARTBEAT_TIMEOUT_UNKNOWN,
    STALE_INSTANCE_PURGE
)


class TestSeatStateGovernance(unittest.TestCase):

    def setUp(self):
        self.base_time = 1796083800.0
        self.governor = SeatStatusGovernor(now_fn=lambda: self.base_time)

    def test_muse_fresh_heartbeat_not_offline(self):
        """
        Reproduces the Muse root-cause:
        Muse instance is stale (age = 137394s), but presence activity is fresh (age = 15s).
        Prior system erroneously reported 'offline'.
        The governed evaluator must correctly determine 'online' (available).
        """
        stale_instance = SeatInstance(
            instance_id="muse-vm-selftest",
            alias="Muse VM 自检",
            platform="server",
            last_seen=self.base_time - 137394.0,  # 38+ hours old
            state="offline",
            healthy=True,
            accepting=True
        )
        fresh_presence = SeatPresence(
            agent_id="muse",
            last_seen=self.base_time - 15.0,     # 15s ago
            state="offline",
            instance_count=0
        )

        res = self.governor.evaluate_status(
            agent_id="muse",
            instances=[stale_instance],
            presence=fresh_presence,
            is_task_claimed=False
        )

        self.assertEqual(res["status"], "online")
        self.assertTrue(res["is_available"])
        self.assertFalse(res["is_working"])
        self.assertIn("Channel presence active", res["reason"])
        # Ensure stale instance is filtered out from retained instances
        self.assertEqual(res["retained_instance_count"], 0)

    def test_working_vs_online_differentiation(self):
        """
        Differentiates between 'online' (idle/available) and 'working' (processing task or answering).
        """
        active_inst = SeatInstance(
            instance_id="xiaomi12-agy-bridge",
            alias="小米 12",
            platform="android-termux",
            last_seen=self.base_time - 10.0,
            answering=False
        )
        # 1. Idle instance -> online
        res_idle = self.governor.evaluate_status("agy", [active_inst], is_task_claimed=False)
        self.assertEqual(res_idle["status"], "online")
        self.assertTrue(res_idle["is_available"])
        self.assertFalse(res_idle["is_working"])

        # 2. Instance marked answering -> working
        active_inst.answering = True
        res_answering = self.governor.evaluate_status("agy", [active_inst], is_task_claimed=False)
        self.assertEqual(res_answering["status"], "working")
        self.assertTrue(res_answering["is_working"])
        self.assertFalse(res_answering["is_available"])

        # 3. Instance idle but task claimed -> working
        active_inst.answering = False
        res_claimed = self.governor.evaluate_status("agy", [active_inst], is_task_claimed=True)
        self.assertEqual(res_claimed["status"], "working")
        self.assertTrue(res_claimed["is_working"])

    def test_transient_disconnect_to_unknown(self):
        """
        Covers network jitter / disconnect:
        Heartbeat age is between 45s and 180s, and no fresh presence.
        Should enter 'unknown' state to prevent premature offline flapping.
        """
        inst = SeatInstance(
            instance_id="mac-codex",
            alias="Mac Mini",
            platform="darwin",
            last_seen=self.base_time - 80.0,  # 80s ago (> 45s, <= 180s)
            answering=False
        )
        res = self.governor.evaluate_status("codex", [inst], presence=None)
        self.assertEqual(res["status"], "unknown")
        self.assertEqual(res["reconnecting_instance_count"], 1)
        self.assertIn("jitter", res["reason"])

    def test_stale_instance_purging_and_clean_restart(self):
        """
        Covers host restart:
        Old instance from prior boot (age > 24h) is automatically purged,
        new instance (age = 5s) successfully registers and sets status to online.
        """
        old_inst = SeatInstance(
            instance_id="xiaomi12-old-proc",
            alias="小米 12 (旧进程)",
            platform="android-termux",
            last_seen=self.base_time - 90000.0
        )
        new_inst = SeatInstance(
            instance_id="xiaomi12-new-proc",
            alias="小米 12 (新进程)",
            platform="android-termux",
            last_seen=self.base_time - 5.0
        )

        res = self.governor.evaluate_status("agy", [old_inst, new_inst])
        self.assertEqual(res["status"], "online")
        self.assertEqual(res["fresh_instance_count"], 1)
        self.assertEqual(res["retained_instance_count"], 1)

    def test_no_instance_and_no_presence_is_offline(self):
        """
        Covers truly offline state:
        No instances, or all instances dead, and presence last seen > 120s.
        """
        presence = SeatPresence(
            agent_id="unknown_bot",
            last_seen=self.base_time - 3600.0,  # 1 hour ago
            state="offline",
            instance_count=0
        )
        res = self.governor.evaluate_status("unknown_bot", [], presence=presence)
        self.assertEqual(res["status"], "offline")
        self.assertFalse(res["is_available"])
        self.assertFalse(res["is_working"])

    def test_daemonless_bot_presence_fallback(self):
        """
        Covers pure API bots without seat daemons (e.g. ChatGPT, Claude Chat).
        Fresh channel activity within 120s grants 'online' or 'working' status.
        """
        presence = SeatPresence(
            agent_id="chatgpt",
            last_seen=self.base_time - 30.0,
            state="offline",
            instance_count=0
        )
        # Idle -> online
        res = self.governor.evaluate_status("chatgpt", [], presence=presence, is_task_claimed=False)
        self.assertEqual(res["status"], "online")

        # Reviewing/working on task -> working
        res_work = self.governor.evaluate_status("chatgpt", [], presence=presence, is_task_claimed=True)
        self.assertEqual(res_work["status"], "working")


if __name__ == "__main__":
    unittest.main()
