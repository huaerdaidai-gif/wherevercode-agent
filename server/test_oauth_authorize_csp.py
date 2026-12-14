"""Regression tests for CSP form-action on the internal authorize page."""
import html
import json
import io
import os
import re
import sys
import unittest
from urllib.parse import parse_qs, urlencode, urlsplit

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from oauth import MCP_RESOURCE, PlatformOAuth, _form_action_source


GOOGLE_REDIRECT = (
    "https://oauth-redirect.googleusercontent.com/r/"
    "user_bound_custom-mcp-test123_cococolo_xyz"
)
CODE_CHALLENGE = "A" * 43


class _Store:
    def __init__(self, redirect_uri=GOOGLE_REDIRECT):
        self.client = {
            "client_id": "client-test",
            "client_name": "Google",
            "redirect_uris": [redirect_uri],
            "grant_types": ["authorization_code", "refresh_token"],
        }

    def get_oauth_client(self, client_id):
        return self.client if client_id == "client-test" else None

    def touch_oauth_client(self, client_id):
        pass

    def authenticate_credential(self, credential):
        if credential != "test-agent-credential":
            raise ValueError("invalid credential")
        return {"id": "gemini-web"}, "source-token-id"


class _Handler:
    def __init__(self):
        self.headers = {"Content-Length": "0"}
        self.rfile = io.BytesIO()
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

    def header(self, name):
        return dict(self.response_headers)[name]

    @property
    def body(self):
        return self.wfile.getvalue().decode("utf-8")


def _params(redirect_uri=GOOGLE_REDIRECT):
    return {
        "client_id": ["client-test"],
        "redirect_uri": [redirect_uri],
        "response_type": ["code"],
        "code_challenge_method": ["S256"],
        "code_challenge": [CODE_CHALLENGE],
        "state": ["test-state"],
        "resource": [MCP_RESOURCE],
        "scope": ["wherevercode"],
    }


def _submit_authorization(oauth, redirect_uri=GOOGLE_REDIRECT):
    page = _Handler()
    oauth._authorize_page(page, _params(redirect_uri))
    match = re.search(r'name="transaction" value="([^"]+)"', page.body)
    assert match, page.body
    return _post_authorization(oauth, match.group(1))


def _post_authorization(oauth, transaction):
    body = urlencode({
        "transaction": transaction,
        "agent_token": "test-agent-credential",
    }).encode("utf-8")
    handler = _Handler()
    handler.headers = {"Content-Length": str(len(body))}
    handler.rfile = io.BytesIO(body)
    oauth._authorize_submit(handler)
    return handler


class AuthorizeCspTests(unittest.TestCase):
    def test_discovery_advertises_cimd_and_dcr(self):
        handler = _Handler()
        self.assertTrue(PlatformOAuth(_Store()).get(
            handler, "/.well-known/oauth-authorization-server", ""))
        metadata = json.loads(handler.body)
        self.assertIs(
            metadata["client_id_metadata_document_supported"], True)
        self.assertTrue(metadata["registration_endpoint"].endswith(
            "/oauth/register"))

    def test_google_callback_origin_is_allowed_exactly(self):
        handler = _Handler()
        PlatformOAuth(_Store())._authorize_page(handler, _params())

        self.assertEqual(handler.status, 200)
        csp = handler.header("Content-Security-Policy")
        self.assertIn(
            "form-action 'self' "
            "https://oauth-redirect.googleusercontent.com;",
            csp,
        )
        self.assertNotIn("form-action 'self' https:;", csp)

    def test_google_relay_uses_non_form_navigation(self):
        oauth = PlatformOAuth(_Store())
        page = _Handler()
        oauth._authorize_page(page, _params())
        transaction = re.search(
            r'name="transaction" value="([^"]+)"', page.body).group(1)

        handler = _post_authorization(oauth, transaction)

        self.assertEqual(handler.status, 200)
        self.assertNotIn("Location", dict(handler.response_headers))
        self.assertIn('<meta http-equiv="refresh" content="0;url=', handler.body)
        self.assertIn(">Continue</a>", handler.body)
        self.assertNotIn("form-action", handler.header("Content-Security-Policy"))
        refresh = re.search(r'content="0;url=([^"]+)"', handler.body).group(1)
        location = html.unescape(refresh)
        parsed = urlsplit(location)
        self.assertEqual(
            f"{parsed.scheme}://{parsed.netloc}{parsed.path}", GOOGLE_REDIRECT)
        values = parse_qs(parsed.query)
        self.assertTrue(values["code"][0].startswith("code_"))
        self.assertEqual(values["state"], ["test-state"])

        duplicate = _post_authorization(oauth, transaction)
        self.assertEqual(duplicate.status, 200)
        duplicate_refresh = re.search(
            r'content="0;url=([^"]+)"', duplicate.body).group(1)
        self.assertEqual(html.unescape(duplicate_refresh), location)

    def test_ordinary_callback_keeps_standard_redirect(self):
        redirect_uri = "https://client.example.com/oauth/callback"
        handler = _submit_authorization(
            PlatformOAuth(_Store(redirect_uri)), redirect_uri)

        self.assertEqual(handler.status, 302)
        location = handler.header("Location")
        self.assertTrue(location.startswith(redirect_uri + "?"))
        values = parse_qs(urlsplit(location).query)
        self.assertTrue(values["code"][0].startswith("code_"))
        self.assertEqual(values["state"], ["test-state"])

    def test_loopback_callback_keeps_explicit_port(self):
        redirect_uri = "http://127.0.0.1:49152/callback"
        handler = _Handler()
        PlatformOAuth(_Store(redirect_uri))._authorize_page(
            handler, _params(redirect_uri))

        self.assertEqual(handler.status, 200)
        self.assertIn(
            "form-action 'self' http://127.0.0.1:49152;",
            handler.header("Content-Security-Policy"),
        )

    def test_form_action_source_rejects_unsafe_authorities(self):
        self.assertEqual(
            _form_action_source("https://user@example.com/callback"), "")
        self.assertEqual(
            _form_action_source("https://example.com;form-action/callback"),
            "",
        )
        self.assertEqual(
            _form_action_source("javascript://example.com/callback"), "")


if __name__ == "__main__":
    unittest.main()
