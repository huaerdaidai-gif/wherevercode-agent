import unittest
import tempfile
from pathlib import Path
from awm.mcp_event_inbox import EventInbox
from awm.mcp_checkpoint import Checkpoints
from awm.mcp_supervisor import supervise_once

class InboxTests(unittest.TestCase):
    def test_replay_restart_conflict(self):
        with tempfile.TemporaryDirectory() as d:
            path=Path(d)/'inbox.db'
            a=EventInbox(path)
            a.consume('p',{'seq':1,'kind':'a'}); a.close()
            a=EventInbox(path)
            try:
                a.consume('p',{'kind':'a','seq':1})
                with self.assertRaises(ValueError): a.consume('p',{'seq':1,'kind':'b'})
                self.assertEqual(len(a.read('p')),1)
                self.assertEqual(a.read('q'),[])
            finally: a.close()
    def test_cycle_replay(self):
        a=EventInbox(':memory:'); c=Checkpoints(':memory:')
        try:
            a.consume('p',{'seq':3})
            result=supervise_once('p',c,[lambda n,args:{'authorized':True,'events':[{'seq':3}],'next_after_seq':3}],a.consume)
            self.assertEqual(result['cursor'],3)
            self.assertEqual(a.read('p'),[{'seq':3}])
        finally: a.close(); c.close()
