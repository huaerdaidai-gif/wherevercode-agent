"""Regression tests for Gemini's long opaque OAuth authorize state."""
import html
import io
import os
import re
import sys
import unittest
from urllib.parse import parse_qs, urlencode, urlsplit

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from oauth import MAX_AUTHORIZE_STATE_LENGTH, MCP_RESOURCE, PlatformOAuth


REDIRECT_URI = (
    "https://oauth-redirect.googleusercontent.com/r/"
    "user_bound_custom-mcp-test123_cococolo_xyz"
)
CODE_CHALLENGE = "A" * 43


def _state(length):
    pattern = "GeminiState+/=~._-0123456789"
    return (pattern * ((length // len(pattern)) + 1))[:length]


class _Store:
    def __init__(self):
        self.client = {
            "client_id": "client-test",
            "client_name": "Gemini",
            "redirect_uris": [REDIRECT_URI],
            "grant_types": ["authorization_code", "refresh_token"],
        }
        self.touched = []

    def get_oauth_client(self, client_id):
        return self.client if client_id == "client-test" else None

    def touch_oauth_client(self, client_id):
        self.touched.append(client_id)

    def authenticate_credential(self, credential):
        if credential != "test-agent-credential":
            raise ValueError("invalid credential")
        return {"id": "gemini-web", "enabled": True}, "test-source"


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

    def header(self, name):
        return dict(self.response_headers)[name]


def _params(state):
    return {
        "client_id": ["client-test"],
        "redirect_uri": [REDIRECT_URI],
        "response_type": ["code"],
        "code_challenge_method": ["S256"],
        "code_challenge": [CODE_CHALLENGE],
        "state": [state],
        "resource": [MCP_RESOURCE],
        "scope": ["wherevercode"],
    }


class GeminiAuthorizeStateTests(unittest.TestCase):
    def test_gemini_sized_state_is_accepted(self):
        state = _state(1300)
        client, request, error = PlatformOAuth(_Store())._authorize_values(
            _params(state))

        self.assertIsNotNone(client)
        self.assertIsNone(error)
        self.assertEqual(request["state"], state)

    def test_state_length_boundary(self):
        oauth = PlatformOAuth(_Store())

        _client, request, error = oauth._authorize_values(
            _params(_state(MAX_AUTHORIZE_STATE_LENGTH)))
        self.assertIsNone(error)
        self.assertEqual(len(request["state"]), MAX_AUTHORIZE_STATE_LENGTH)

        _client, request, error = oauth._authorize_values(
            _params(_state(MAX_AUTHORIZE_STATE_LENGTH + 1)))
        self.assertIsNone(request)
        self.assertEqual(error, "invalid_request")

    def test_state_is_returned_exactly_after_authorization(self):
        state = _state(1300)
        oauth = PlatformOAuth(_Store())
        page = _Handler()
        oauth._authorize_page(page, _params(state))
        self.assertEqual(page.status, 200)

        match = re.search(
            rb'name="transaction" value="([^"]+)"', page.wfile.getvalue())
        self.assertIsNotNone(match)
        form = urlencode({
            "transaction": match.group(1).decode("ascii"),
            "agent_token": "test-agent-credential",
        }).encode("utf-8")
        submit = _Handler(form)
        oauth._authorize_submit(submit)

        self.assertEqual(submit.status, 200)
        refresh = re.search(
            r'content="0;url=([^"]+)"',
            submit.wfile.getvalue().decode("utf-8"))
        self.assertIsNotNone(refresh)
        location = html.unescape(refresh.group(1))
        returned = parse_qs(urlsplit(location).query)
        self.assertEqual(returned["state"], [state])
        self.assertTrue(returned["code"][0].startswith("code_"))

    def test_overlong_state_diagnostic_is_safe(self):
        state = _state(MAX_AUTHORIZE_STATE_LENGTH + 1)
        handler = _Handler()

        with self.assertLogs("wherevercode-oauth-diagnostic", level="INFO") as logs:
            PlatformOAuth(_Store())._authorize_page(handler, _params(state))

        self.assertEqual(handler.status, 302)
        output = "\n".join(logs.output)
        self.assertIn("result=invalid_request", output)
        self.assertIn("reason=state_too_long", output)
        self.assertIn("state_present=true", output)
        self.assertIn(f"state_len={MAX_AUTHORIZE_STATE_LENGTH + 1}", output)
        self.assertIn("resource_match=true", output)
        self.assertIn("pkce_method_ok=true", output)
        self.assertNotIn(state, output)
        self.assertNotIn(CODE_CHALLENGE, output)
        self.assertNotIn(REDIRECT_URI, output)


if __name__ == "__main__":
    unittest.main()
