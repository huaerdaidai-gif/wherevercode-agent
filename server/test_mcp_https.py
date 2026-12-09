import json,ssl,subprocess,tempfile,threading,unittest
from pathlib import Path
from http.server import HTTPServer,BaseHTTPRequestHandler
from urllib.request import build_opener,HTTPSHandler
from awm.mcp_transport import ReadTransport,NoRedirect
class HttpsTests(unittest.TestCase):
    def test_tls_rpc(self):
        with tempfile.TemporaryDirectory() as d:
            cert=str(Path(d)/'cert.pem'); key=str(Path(d)/'key.pem')
            subprocess.run(['openssl','req','-x509','-newkey','rsa:2048','-nodes','-days','1','-subj','/CN=localhost','-keyout',key,'-out',cert],check=True,capture_output=True)
            class Handler(BaseHTTPRequestHandler):
                def do_POST(self):
                    req=json.loads(self.rfile.read(int(self.headers['Content-Length'])))
                    if self.headers.get('Authorization')!='Bearer test-token': self.send_error(401); return
                    body=json.dumps(dict(jsonrpc='2.0',id=req['id'],result=dict(isError=False,content=[dict(type='text',text=json.dumps(dict(authorized=True,events=[],next_after_seq=0)))]))).encode()
                    self.send_response(200); self.end_headers(); self.wfile.write(body)
                def log_message(self,*args): pass
            server=HTTPServer(('127.0.0.1',0),Handler); ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER); ctx.load_cert_chain(cert,key); server.socket=ctx.wrap_socket(server.socket,server_side=True)
            thread=threading.Thread(target=server.serve_forever,daemon=True); thread.start()
            try:
                url=f'https://localhost:{server.server_port}/api/open/v1/mcp'; t=ReadTransport(url,'test-token'); t.opener=build_opener(NoRedirect(),HTTPSHandler(context=ssl.create_default_context(cafile=cert)))
                self.assertTrue(t('supervision_snapshot',{})['authorized'])
                t.token='wrong'; self.assertRaises(PermissionError,t,'supervision_snapshot',{})
            finally: server.shutdown(); server.server_close(); thread.join()
