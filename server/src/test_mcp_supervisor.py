import unittest
from awm.mcp_checkpoint import Checkpoints
from awm.mcp_supervisor import supervise_once

class SupervisorTests(unittest.TestCase):
    def setUp(self): self.db=Checkpoints(':memory:')
    def tearDown(self): self.db.close()
    def run_page(self,page,consume=lambda p,e:None):
        return supervise_once('p',self.db,[lambda n,a:page],consume)
    def test_success(self):
        seen=[]
        self.assertEqual(self.run_page({'authorized':True,'events':[{'seq':4}],'next_after_seq':4},lambda p,e:seen.append((p,e['seq'])))['cursor'],4)
        self.assertEqual(seen,[('p',4)])
    def test_fail_closed(self):
        for page in [{'authorized':False}, {'authorized':True,'events':[],'next_after_seq':4}, {'authorized':True,'events':[{'seq':4,'_record_stub':True}],'next_after_seq':4}]:
            with self.assertRaises((ValueError,PermissionError)): self.run_page(page)
        self.assertEqual(self.db.read('p','events'),0)
    def test_consumer_failure(self):
        def fail(p,e): raise RuntimeError()
        with self.assertRaises(RuntimeError): self.run_page({'authorized':True,'events':[{'seq':4}],'next_after_seq':4},fail)
        self.assertEqual(self.db.read('p','events'),0)
