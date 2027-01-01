# Coday server

`@whoz-oss/coday-server` is the Express server behind Coday web. The launcher, the ports and the runtime are described in
[apps/web/README.md](../web/README.md); this page is about what the server itself is, and is not, for.

## Scope of the web server

The server is a thin gateway. `createWebApp` (`src/lib/web-server.ts`) mounts, in this order:

| Mounted | What it is |
|---|---|
| `/api/setup` | The first-run wizard API. Its routes that write or browse the file system only answer when the wizard is enabled (unmanaged profile, no `--auth`) and the caller is a page served from this machine. Under `--auth` and in the managed profile it only reports its status. |
| `/api/agentos` | Proxy to AgentOS. |
| `/api/factory` | Proxy to the Factory. Not mounted with `CODAY_NO_FACTORY` unless `FACTORY_URL` is set. |
| the client and `/factory` | The built Angular apps with the fallback to `index.html` for client-side routes, or, in development, proxies to the Angular dev servers. |

The list is enforced by `src/lib/web-server.routes.spec.ts`: it builds the app in production and development, with and
without the Factory, and fails when a handler appears or disappears without the list being updated.

### What is removed before proxying

The proxies forward the request to AgentOS or the Factory, but first remove every identity header a client may have
sent (`x-external-user-id`, `x-forwarded-email`, `cf-access-jwt-assertion`, `x-gateway-token`) and set the identity
that the server itself resolved (`src/lib/proxy-identity.ts`). The `Authorization` bearer is removed too when it is an ID
token of the configured OIDC issuer, which is meant for this server only.

### Where a new API belongs

In AgentOS (or the Factory), never in Express. The server does not own any domain capability: a new route here would
be a second place, next to AgentOS, where rights, history and configuration have to be kept in step. Add the endpoint to
AgentOS, and the client reaches it through `/api/agentos`. If a change to the list of routes is really needed, update
`EXPECTED_ROUTES` in `web-server.routes.spec.ts` in the same pull request and explain why.

### Removed routes

The former server routes for projects, configuration, webhooks and the scheduler no longer exist in this server. Their
removal reaches users with the release of the workstream that removed them; a client or script that still calls them
must be moved to the AgentOS API, reachable through `/api/agentos`.
