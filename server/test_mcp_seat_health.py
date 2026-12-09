import unittest
from awm.mcp_seat_health import diagnose

class SeatHealthTests(unittest.TestCase):
    def test_available(self):
        self.assertEqual(diagnose([dict(state='online',fresh=True,healthy=True,accepting=True)],[],False),'available')
    def test_inflight(self):
        for tasks,wake in [(['task'],False),([],True)]:
            self.assertEqual(diagnose([],tasks,wake),'reconcile_inflight')
    def test_uncertain(self):
        self.assertEqual(diagnose([dict(state='online')],[],False),'verify_heartbeat')
        self.assertEqual(diagnose([],[],False),'verify_offline_before_wake')
        self.assertEqual(diagnose([dict(state='online',fresh=True,healthy=False)],[],False),'inspect_health_or_pause')

    def test_raw_snapshot(self):
        from awm.mcp_seat_health import normalize_instance
        row=dict(state='online',last_seen=95,healthy=1,accepting=0)
        self.assertEqual(diagnose([normalize_instance(row,100,10)],[],False),'inspect_health_or_pause')
        self.assertFalse(normalize_instance(row,110,10)['fresh'])
        self.assertIsNone(normalize_instance(row,90,10)['fresh'])
        self.assertIsNone(normalize_instance(dict(row,healthy='1'),100,10)['healthy'])

class BackgroundSafetyTests(unittest.TestCase):
    def test_background_not_offline(self):
        from awm.mcp_seat_health import diagnose
        self.assertEqual(diagnose([dict(state='background',fresh=True)],[],False),'inspect_health_or_pause')
        self.assertEqual(diagnose([dict(state='background',fresh=None)],[],False),'verify_heartbeat')
