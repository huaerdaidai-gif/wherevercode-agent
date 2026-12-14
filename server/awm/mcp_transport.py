"""Restricted WhereverCode JSON-RPC read transport. No mutation methods exposed."""
import json
import uuid
from urllib.request import Request, build_opener, HTTPRedirectHandler
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit

class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None

class ReadTransport:
    def __init__(self, url, token, timeout=15):
        p = urlsplit(url)
        if p.scheme != 'https' or not p.hostname or p.username or p.password or p.query or p.fragment or p.path != '/api/open/v1/mcp':
            raise ValueError('explicit HTTPS WhereverCode MCP endpoint required')
        if not isinstance(token,str) or not token or any(c.isspace() for c in token):
            raise ValueError('invalid token')
        if not 0 < timeout <= 60: raise ValueError('invalid timeout')
        self.url, self.token, self.timeout = url, token, timeout
        self.opener = build_opener(NoRedirect())

    def __call__(self, name, args):
        if name != 'supervision_snapshot': raise PermissionError('read allowlist')
        rid = uuid.uuid4().hex
        req = Request(self.url, data=json.dumps({'jsonrpc':'2.0','id':rid,'method':'tools/call','params':{'name':name,'arguments':args}}).encode(), headers={'Authorization':'Bearer '+self.token,'Content-Type':'application/json','Accept':'application/json'})
        try:
            with self.opener.open(req, timeout=self.timeout) as response:
                raw = response.read(262145)
        except HTTPError as exc:
            if exc.code in (401,403): raise PermissionError('MCP authorization denied') from None
            if exc.code in (502,503,504): raise ConnectionError('MCP unavailable') from None
            raise ValueError('MCP HTTP error') from None
        except URLError:
            raise ConnectionError('MCP connection failed') from None
        if len(raw)>262144: raise ValueError('MCP response too large')
        return decode_snapshot(raw,rid)

def decode_snapshot(raw,rid):
    obj=json.loads(raw)
    if not isinstance(obj,dict) or obj.get('jsonrpc')!='2.0' or obj.get('id')!=rid or 'error' in obj:
        raise ValueError('invalid RPC response')
    result=obj.get('result')
    if not isinstance(result,dict) or result.get('isError') is not False:
        raise ValueError('MCP tool failed')
    content=result.get('content')
    if not isinstance(content,list) or len(content)!=1 or not isinstance(content[0],dict) or content[0].get('type')!='text':
        raise ValueError('invalid tool content')
    return json.loads(content[0]['text'])
