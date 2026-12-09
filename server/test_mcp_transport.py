import json
import unittest
from awm.mcp_transport import ReadTransport, decode_snapshot

class TransportTests(unittest.TestCase):
    def test_envelope(self):
        obj={'jsonrpc':'2.0','id':'a','result':{'isError':False,'content':[{'type':'text','text':'{"authorized":true}'}]}}
        self.assertEqual(decode_snapshot(json.dumps(obj),'a'),{'authorized':True})
        with self.assertRaises(ValueError): decode_snapshot(json.dumps(obj),'b')
        obj['result']['isError']=True
        with self.assertRaises(ValueError): decode_snapshot(json.dumps(obj),'a')
    def test_restricted(self):
        for url in ['http://example.com/api/open/v1/mcp','https://u@example.com/api/open/v1/mcp','https://example.com/other']:
            with self.assertRaises(ValueError): ReadTransport(url,'token')
        t=ReadTransport('https://example.com/api/open/v1/mcp','token')
        with self.assertRaises(PermissionError): t('start_task',{})
