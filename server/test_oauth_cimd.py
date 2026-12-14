"""CIMD (Client ID Metadata Document) tests for the internal OAuth bridge."""
import base64
import hashlib
import io
import json
import os
import sys
import unittest
from urllib.parse import parse_qs, urlencode, urlsplit

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from oauth import (MCP_RESOURCE, PlatformOAuth, _CimdError, _cimd_url_parts,
                   _fetch_cimd_document, _resolve_public_addresses)

CLIENT_ID = "https://claude.ai/oauth/mcp-oauth-client-metadata"
REDIRECT = "https://claude.ai/api/mcp/auth_callback"
VERIFIER = "v" * 64
CHALLENGE = base64.urlsafe_b64encode(
    hashlib.sha256(VERIFIER.encode("ascii")).digest()).rstrip(b"=").decode()


def _document(**overrides):
    document = {
        "client_id": CLIENT_ID,
        "client_name": "Claude",
        "client_uri": "https://claude.ai",
        "redirect_uris": [REDIRECT],
        "grant_types": ["authorization_code", "refresh_token",
                        "urn:ietf:params:oauth:grant-type:jwt-bearer"],
        "response_types": ["code"],
        "token_endpoint_auth_method": "none",
    }
    document.update(overrides)
    return document


class _Store:
    def __init__(self):
        self.touched = []
        self.issued = []
        self.rotated = []

    def get_oauth_client(self, client_id):
        return None

    def touch_oauth_client(self, client_id):
        self.touched.append(client_id)

    def authenticate_credential(self, credential):
        if credential != "test-agent-credential":
            raise ValueError("invalid credential")
        return {"id": "claude-web"}, "source-token-id"

    def get_agent(self, agent_id):
        return {"id": agent_id, "enabled": True}

    def issue_oauth_tokens(self, agent_id, client_id, resource,
                           allow_refresh=True, source_token_id=None):
        self.issued.append((agent_id, client_id, resource, allow_refresh))
        return "access-value", "refresh-value", 9999999999

    def rotate_oauth_refresh(self, refresh, client_id, resource):
        self.rotated.append((refresh, client_id, resource))
        return "access-2", "refresh-2", 9999999999


class _Handler:
    def __init__(self, body=b""):
        self.headers = {"Content-Length": str(len(body))}
        self.rfile = io.BytesIO(body)
        self.wfile = io.BytesIO()
        self.client_address = ("127.0.0.1", 12345)
        self.status = None
        self.response_headers = []

    def send_response(self, status):
        self.status = status

    def send_header(self, name, value):
        self.response_headers.append((name, value))

    def end_headers(self):
        pass

    @property
    def body(self):
        return self.wfile.getvalue().decode("utf-8")


def _oauth(document=None, store=None):
    calls = []

    def fetcher(client_id):
        calls.append(client_id)
        return (document if document is not None else _document()), 300

    oauth = PlatformOAuth(store or _Store(), cimd_fetcher=fetcher)
    return oauth, calls


def _params(**overrides):
    params = {
        "client_id": [CLIENT_ID],
        "redirect_uri": [REDIRECT],
        "response_type": ["code"],
        "code_challenge_method": ["S256"],
        "code_challenge": [CHALLENGE],
        "state": ["test-state"],
        "resource": [MCP_RESOURCE],
        "scope": ["wherevercode"],
    }
    params.update(overrides)
    return params


class CimdAuthorizeTests(unittest.TestCase):
    def test_discovery_advertises_cimd_and_dcr(self):
        handler = _Handler()
        oauth, _ = _oauth()
        self.assertTrue(oauth.get(
            handler, "/.well-known/oauth-authorization-server", ""))
        metadata = json.loads(handler.body)
        self.assertIs(metadata["client_id_metadata_document_supported"], True)
        self.assertIn("none", metadata["token_endpoint_auth_methods_supported"])
        self.assertTrue(metadata["registration_endpoint"].endswith(
            "/oauth/register"))

    def test_authorize_accepts_published_identity(self):
        store = _Store()
        oauth, calls = _oauth(store=store)
        handler = _Handler()
        oauth._authorize_page(handler, _params())
        self.assertEqual(handler.status, 200)
        self.assertIn("Authorize Claude", handler.body)
        self.assertEqual(calls, [CLIENT_ID])
        self.assertEqual(store.touched, [])  # CIMD clients are not in the DB

    def test_authorize_rejects_redirect_not_in_document(self):
        oauth, _ = _oauth()
        handler = _Handler()
        oauth._authorize_page(handler, _params(
            redirect_uri=["https://evil.example.com/callback"]))
        self.assertEqual(handler.status, 400)
        self.assertEqual(json.loads(handler.body), {"error": "invalid_client"})

    def test_document_must_name_its_own_url(self):
        oauth, _ = _oauth(_document(
            client_id="https://claude.ai/oauth/other-metadata"))
        handler = _Handler()
        oauth._authorize_page(handler, _params())
        self.assertEqual(handler.status, 400)

    def test_token_auth_method_must_be_none(self):
        for document in (_document(token_endpoint_auth_method="client_secret_basic"),
                         {k: v for k, v in _document().items()
                          if k != "token_endpoint_auth_method"}):
            oauth, _ = _oauth(document)
            handler = _Handler()
            oauth._authorize_page(handler, _params())
            self.assertEqual(handler.status, 400)

    def test_extra_grants_are_not_granted(self):
        oauth, _ = _oauth()
        client = oauth._resolve_client(CLIENT_ID)
        self.assertEqual(client["grant_types"],
                         ["authorization_code", "refresh_token"])

    def test_resolution_is_cached(self):
        oauth, calls = _oauth()
        oauth._resolve_client(CLIENT_ID)
        oauth._resolve_client(CLIENT_ID)
        self.assertEqual(calls, [CLIENT_ID])

    def test_loopback_redirect_ignores_port(self):
        document = _document(
            client_id="https://claude.ai/oauth/claude-code-client-metadata",
            redirect_uris=["http://localhost/callback",
                           "http://127.0.0.1/callback"])
        oauth, _ = _oauth(document)
        client = oauth._resolve_client(document["client_id"])
        self.assertIsNotNone(oauth._client_for(
            document["client_id"], "http://localhost:61264/callback"))
        self.assertIsNotNone(oauth._client_for(
            document["client_id"], "http://127.0.0.1:61264/callback"))
        self.assertIsNone(oauth._client_for(
            document["client_id"], "http://localhost:61264/other"))


class CimdTokenTests(unittest.TestCase):
    def _code(self, oauth):
        import re
        page = _Handler()
        oauth._authorize_page(page, _params())
        transaction = re.search(
            r'name="transaction" value="([^"]+)"', page.body).group(1)
        body = urlencode({"transaction": transaction,
                          "agent_token": "test-agent-credential"}).encode()
        handler = _Handler(body)
        oauth._authorize_submit(handler)
        self.assertEqual(handler.status, 302)
        location = dict(handler.response_headers)["Location"]
        return parse_qs(urlsplit(location).query)["code"][0]

    def _token(self, oauth, fields):
        handler = _Handler(urlencode(fields).encode())
        oauth._token(handler)
        return handler

    def test_code_exchange_and_refresh_resolve_cimd(self):
        store = _Store()
        oauth, calls = _oauth(store=store)
        code = self._code(oauth)
        handler = self._token(oauth, {
            "grant_type": "authorization_code",
            "client_id": CLIENT_ID,
            "code": code,
            "redirect_uri": REDIRECT,
            "code_verifier": VERIFIER,
            "resource": MCP_RESOURCE,
        })
        self.assertEqual(handler.status, 200)
        self.assertEqual(store.issued[0][1], CLIENT_ID)
        handler = self._token(oauth, {
            "grant_type": "refresh_token",
            "client_id": CLIENT_ID,
            "refresh_token": "refresh-value",
            "resource": MCP_RESOURCE,
        })
        self.assertEqual(handler.status, 200)
        self.assertEqual(store.rotated[0][1], CLIENT_ID)
        self.assertEqual(calls, [CLIENT_ID])  # cache covers both stages


class CimdFetchGuardTests(unittest.TestCase):
    def test_url_shape_rejections(self):
        bad = [
            "http://claude.ai/oauth/meta",
            "https://127.0.0.1/oauth/meta",
            "https://[::1]/oauth/meta",
            "https://localhost/oauth/meta",
            "https://metadata.google.internal/oauth/meta",
            "https://claude.ai:8443/oauth/meta",
            "https://user@claude.ai/oauth/meta",
            "https://claude.ai/oauth/meta?x=1",
            "https://claude.ai/oauth/meta#frag",
            "https://claude.ai/",
            "https://claude_ai.example.com/oauth/meta",
        ]
        for client_id in bad:
            with self.assertRaises(_CimdError, msg=client_id):
                _cimd_url_parts(client_id)
        self.assertEqual(_cimd_url_parts(CLIENT_ID),
                         ("claude.ai", "/oauth/mcp-oauth-client-metadata"))

    def test_private_dns_answer_rejected(self):
        import oauth as oauth_module
        original = oauth_module.socket.getaddrinfo
        try:
            oauth_module.socket.getaddrinfo = lambda *a, **k: [
                (2, 1, 6, "", ("93.184.216.34", 443)),
                (2, 1, 6, "", ("169.254.169.254", 443)),
            ]
            with self.assertRaises(_CimdError):
                _resolve_public_addresses("claude.ai")
        finally:
            oauth_module.socket.getaddrinfo = original

    def test_fetch_rejects_redirect_status_and_non_json(self):
        def resolver(host):
            return ["93.184.216.34"]

        def redirect_transport(host, address, path, timeout):
            return 302, {"location": "https://evil.example.com/"}, b""

        with self.assertRaises(_CimdError):
            _fetch_cimd_document(CLIENT_ID, resolver=resolver,
                                 transport=redirect_transport)

        def html_transport(host, address, path, timeout):
            return 200, {"content-type": "text/html"}, b"<html></html>"

        with self.assertRaises(_CimdError):
            _fetch_cimd_document(CLIENT_ID, resolver=resolver,
                                 transport=html_transport)

        def big_transport(host, address, path, timeout):
            return 200, {"content-type": "application/json"}, b"x" * 65_537

        with self.assertRaises(_CimdError):
            _fetch_cimd_document(CLIENT_ID, resolver=resolver,
                                 transport=big_transport)

    def test_fetch_connects_to_validated_address(self):
        seen = {}

        def resolver(host):
            return ["93.184.216.34"]

        def transport(host, address, path, timeout):
            seen.update(host=host, address=address, path=path)
            return (200, {"content-type": "application/json",
                          "cache-control": "max-age=60"},
                    json.dumps(_document()).encode())

        document, cache_seconds = _fetch_cimd_document(
            CLIENT_ID, resolver=resolver, transport=transport)
        self.assertEqual(document["client_name"], "Claude")
        self.assertEqual(cache_seconds, 60)
        self.assertEqual(seen, {"host": "claude.ai",
                                "address": "93.184.216.34",
                                "path": "/oauth/mcp-oauth-client-metadata"})


if __name__ == "__main__":
    unittest.main()
