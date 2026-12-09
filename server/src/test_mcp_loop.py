import unittest
from unittest.mock import patch
from threading import Event
from awm.mcp_loop import supervise_loop
class LoopTests(unittest.TestCase):
    def test_stop_and_denial(self):
        stop=Event(); reports=[]
        with patch('awm.mcp_loop.run_cycle',side_effect=PermissionError):
            self.assertEqual(supervise_loop('p','d',[],stop,reports.append),'authorization_denied')
        self.assertEqual(reports,[{'state':'authorization_denied'}])
        stop.set()
        with patch('awm.mcp_loop.run_cycle') as run:
            self.assertEqual(supervise_loop('p','d',[],stop,reports.append),'stopped'); run.assert_not_called()
    def test_bounded(self):
        stop=Event(); reports=[]
        with patch('awm.mcp_loop.run_cycle',return_value={'state':'observed'}) as run, patch.object(stop,'wait',return_value=False):
            self.assertEqual(supervise_loop('p','d',[],stop,reports.append,max_cycles=2),'cycle_limit')
            self.assertEqual(run.call_count,2)
