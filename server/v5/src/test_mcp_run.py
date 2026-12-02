import tempfile
import unittest
from pathlib import Path
from awm.mcp_run import run_cycle
from awm.mcp_event_inbox import EventInbox

class RunTests(unittest.TestCase):
    def test_two_cycles(self):
        with tempfile.TemporaryDirectory() as d:
            def transport(name,args):
                seq=args['after_seq']+1
                return {'authorized':True,'events':[{'seq':seq}],'next_after_seq':seq}
            self.assertEqual(run_cycle('p',d,[transport])['cursor'],1)
            self.assertEqual(run_cycle('p',d,[transport])['cursor'],2)
            inbox=EventInbox(Path(d)/'events.db')
            try: self.assertEqual(inbox.read('p'),[{'seq':1},{'seq':2}])
            finally: inbox.close()
    def test_public_dir(self):
        with tempfile.TemporaryDirectory() as d:
            p=Path(d)/'public'; p.mkdir(); p.chmod(0o755)
            with self.assertRaises(PermissionError): run_cycle('p',p,[])
