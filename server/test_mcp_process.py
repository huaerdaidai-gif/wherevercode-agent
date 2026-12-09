import os,sys,tempfile,subprocess,unittest,json
from pathlib import Path
class ProcessTests(unittest.TestCase):
    def test_independent_process_resume(self):
        code='''import sys,json
from awm.mcp_run import run_cycle
def transport(name,args):
    cursor=args['after_seq']; end=max(cursor,int(sys.argv[2])); return dict(authorized=True,events=[dict(seq=i) for i in range(cursor+1,end+1)],next_after_seq=end)
print(json.dumps(run_cycle('p',sys.argv[1],[transport])))'''
        with tempfile.TemporaryDirectory() as d:
            def run(n):
                p=subprocess.run([sys.executable,'-c',code,d,str(n)],capture_output=True,text=True,timeout=15,check=True)
                return json.loads(p.stdout)
            self.assertEqual(run(2)['events'],2)
            self.assertEqual(run(2)['events'],0)
            self.assertEqual(run(3)['cursor'],3)
