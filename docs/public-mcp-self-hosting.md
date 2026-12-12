# WhereverCode public MCP (self-hosted, read-only)

WhereverCode can expose a **read-only** public MCP endpoint from your own
instance, so MCP clients (ChatGPT, Claude, and others) can look at your
projects, agents, channels, tasks and review results. Nothing here is
hosted by the project: the endpoint runs on your instance, your data
stays there, and every connection needs your approval in the app.

This is not a marketplace listing. WhereverCode is not listed in the
ChatGPT/Codex plugin directory or any other app store; you add your own
instance's address to your client manually, as described below.

## What is exposed

Endpoint: `https://<your-host>/public/mcp` (Streamable HTTP).

Exactly seven read-only tools, nothing else:

| Tool | Scope |
|---|---|
| `list_projects` | `wherevercode.read` |
| `list_agents` | `wherevercode.read` |
| `list_channels` | `wherevercode.read` |
| `list_channel_messages` | `wherevercode.messages.read` |
| `list_tasks` | `wherevercode.read` |
| `get_task` | `wherevercode.read` |
| `get_review_result` | `wherevercode.read` |

There are no write tools in this release: no creating tasks, no posting
messages, no cancelling, and no administration (agents, tokens, members,
webhooks, GitHub). The internal endpoint used by the app and your agents
is separate and unchanged; a public token cannot call it.

Outputs are trimmed: no tokens, permission lists, leases, instance or
quota details. Channel messages are paginated, length-capped, and marked
as untrusted content.

## How authorization works

Authorization is OAuth 2.1 (authorization code + PKCE). You never paste
an agent token, API key or password into a web page.

1. The client discovers the endpoint and starts OAuth. The authorization
   page shows the client name (marked *unverified* if it registered
   dynamically), the callback domain, the requested scopes, and a
   one-time 6-digit matching code.
2. In the WhereverCode app, open the pairing window, check the client
   name and callback domain, and enter the matching code to approve.
   Only approve requests you started yourself, on a page you opened
   yourself — never enter a code someone else sent you.
3. Choose what to grant: `wherevercode.read` is the default;
   `wherevercode.messages.read` is granted only if you explicitly allow
   it, and only for the channels you select.
4. Back in the browser, press "I approved in the app — continue".

Callback domains are allowlisted to known MCP clients
(`chatgpt.com`, `claude.ai`, `gemini.google.com`, `vscode.dev`,
`cursor.com`, plus loopback for local clients). Operators can replace
the list with the `PUBLIC_MCP_CALLBACK_HOSTS` environment variable
(comma-separated hostnames). Unknown callback domains are refused.

Client identity: Client ID Metadata Documents (CIMD) are supported
directly; dynamic client registration remains as a rate-limited
fallback, and dynamically registered client names are shown as
unverified. Registered clients expire after 30 days of disuse.

Revocation: connected applications are listed in the app (owner API:
`GET /api/open/v1/public-mcp/authorizations`); revoking one immediately
invalidates both its access and refresh tokens. Refresh tokens rotate
on every use, and replaying an old refresh token revokes the whole
authorization. Authorization, approval, denial, revocation and every
public tool call are audit-logged without message bodies
(`GET /api/open/v1/public-mcp/audit`).

## Server configuration

- `OAUTH_ISSUER`: public base URL of your instance, e.g.
  `https://wherevercode.example.com`. The public resource defaults to
  `$OAUTH_ISSUER/public/mcp`.
- `PUBLIC_MCP_RESOURCE`: override the public resource URL if your
  public address differs from the issuer.
- `PUBLIC_MCP_CALLBACK_HOSTS`: optional callback-host allowlist.

Serve the instance over HTTPS; OAuth clients will not connect to a
plain-HTTP public endpoint (loopback excepted for local testing).

## Add it to ChatGPT

Custom MCP servers need a ChatGPT plan that allows them (Plus/Pro or
Business and above; the free plan cannot add custom servers), and are
added on the web:

1. Open ChatGPT on the web, go to **Plugins**, click **+**, choose
   **Add custom MCP server**.
2. Name: `WhereverCode`. Connection: `https://<your-host>/public/mcp`.
   Authentication: **OAuth**.
3. Acknowledge the warning and create the plugin, then complete the
   authorization flow above (approve in the app with the matching code).
4. In a chat, mention the plugin with `@` and ask e.g. "list my
   WhereverCode tasks".

## Add it to Claude

1. In Claude, open **Settings → Connectors → Add custom connector**
   (wording varies by surface; on Claude Code use
   `claude mcp add --transport http wherevercode https://<your-host>/public/mcp`).
2. Enter `https://<your-host>/public/mcp` and start the connection.
3. Complete the authorization flow above.

Other MCP clients that support remote Streamable HTTP servers with
OAuth work the same way: add the URL, authorize, approve in the app.

## MCP Registry

`server.json` in the repository root describes this endpoint for the
official MCP Registry under the namespace `xyz.cococolo/wherevercode`,
with the instance hostname as a required template variable
(`https://{host}/public/mcp`). The registry entry is metadata only; it
does not host your instance or your data.
