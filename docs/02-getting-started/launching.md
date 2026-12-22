# Launching Coday

Coday provides a modern web interface for interacting with AI agents. This is the primary way to use Coday.

## Standard Launch

From any directory:

```bash
  npx --yes @whoz-oss/coday-web
```

This will:
1. Start the Coday server on `http://localhost:3000`. The ports are always the same (the redirect URIs registered at OAuth providers are tied to them): if one is already taken by another program, Coday refuses to start and names the program holding it. Stop it and start again
2. Display the URL in your terminal
3. Open the browser on `/welcome`: the setup wizard on a first run, then your personal namespace

Open your browser and navigate to the displayed URL (`http://localhost:3000`).

## Preflight

Before starting, Coday checks the few things it needs and prints a short report:

```
Coday preflight
  ok  node     v24.4.0
  ok  java     openjdk 25 2025-09-16
  ok  config   /home/me/.coday
  !!  ripgrep  not found
               Agents search files with it. Install it with: brew install ripgrep
  XX  ports    Port 3000 is already in use (by node, pid 42). Stop what uses it or choose another port (PORT=<n>, or CODAY_PORT_BASE=<n> for a whole block).
```

- `ok` nothing to do.
- `!!` a warning: Coday starts anyway.
- `XX` a blocker: Coday stops there and says what to install or fix. For `ports`, it names the program holding a port
  Coday needs (often a Coday you already have running): stop it and start again.

A missing Java only blocks a start that needs one right away. On a first run it is a warning: Coday comes up, the
setup wizard explains how to install it and waits. With an external AgentOS and Factory, no JVM is started at all
and the check passes.

Run the preflight on its own with `npx --yes @whoz-oss/coday-web doctor`, which reports and exits without starting
anything, and skip it with `--skip-doctor` (or `CODAY_SKIP_DOCTOR=1`). The desktop applications do not run it: their
installer handles the prerequisites and their first-run wizard reports the same facts.

## Command Line Options

```bash
  npx --yes @whoz-oss/coday-web [options]
```

- `--port <number>` - Choose the address port yourself (default: Coday uses 3000, always). Either way it is strict: if it is taken, Coday stops and names the program holding it. `PORT=<number>` does the same. The redirect URIs registered at OAuth providers are tied to the default ports
- `--host <addr>` - Interface to listen on (default `127.0.0.1`; `0.0.0.0` with `--auth`). `CODAY_HOST` does the same
- `--auth` - Enable authentication. Identity sources:
  1. **Cloudflare Access**, only when configured with `CODAY_CF_ACCESS_TEAM_DOMAIN` (e.g. `myteam.cloudflareaccess.com`)
     and `CODAY_CF_ACCESS_AUD` (the Application Audience tag, several separated by commas): the
     `Cf-Access-Jwt-Assertion` JWT is verified (signature against the team keys, issuer, audience, expiry) before its
     `email` claim is used. Not configured, the header is ignored: any client can write it.
  2. **OIDC ID token**, only when configured with `CODAY_OIDC_ISSUER` (e.g. `https://accounts.google.com`) and
     `CODAY_OIDC_AUDIENCE` (the OAuth client id, several separated by commas): the ID token that oauth2-proxy passes in
     `Authorization: Bearer <id_token>` is verified (RS256 signature against the issuer keys, issuer, audience, expiry,
     `email_verified` true) before its `email` claim is used. For Google the keys are those of
     `https://www.googleapis.com/oauth2/v3/certs`; for any other issuer set `CODAY_OIDC_JWKS_URL` (https), there is no
     OIDC discovery. The issuer is compared exactly, without a trailing slash, and `email_verified` must be the boolean
     `true` (not the string `"true"`, not absent). A bearer issued by the configured issuer is **never forwarded** to
     AgentOS or Factory, whether it verified or not and whichever source gave the identity; any other `Authorization`
     header (a Factory bearer) is forwarded unchanged.
  3. **Reverse-proxy header** — the `x-forwarded-email` header set by an upstream auth proxy (e.g. oauth2-proxy). Any
     client that can reach Coday can write it, so it is read **only when neither Cloudflare Access nor OIDC is
     configured**: with a verifier configured, `x-forwarded-email` is ignored entirely. Without a verifier, the proxy must
     overwrite or strip it on every inbound request, and the server must only be reachable through it.

  **Migration:** a deployment that works on `x-forwarded-email` stops identifying anyone the moment a verifier is
  configured. Set `CODAY_OIDC_ISSUER` and `CODAY_OIDC_AUDIENCE` and make the proxy pass the ID token (below) in the same
  change.

  With oauth2-proxy and Google, run it in reverse-proxy mode (it forwards the requests to Coday) with
  `OAUTH2_PROXY_PASS_AUTHORIZATION_HEADER=true` so the ID token reaches Coday. In `auth_request` mode (an ingress asks
  oauth2-proxy, then forwards the request itself) use `OAUTH2_PROXY_SET_AUTHORIZATION_HEADER=true` and make the ingress
  pass the `Authorization` header of the auth response on to Coday. Set `OAUTH2_PROXY_COOKIE_REFRESH` shorter than one
  hour: the Google ID token lives one hour, and a longer refresh interval would send an expired token (rejected, so the
  user is no longer identified).

  Coday authenticates the token, but it does not re-apply the allow-list of oauth2-proxy (allowed emails, groups,
  domains): any valid ID token issued for the configured audience is accepted. Use an OAuth client dedicated to this
  deployment, so that no other application's tokens carry its audience, and set `AGENTOS_SECURITY_ALLOWED_EMAIL_DOMAINS`.

  Express forwards the resolved identity to AgentOS and Factory with a shared gateway token (`CODAY_GATEWAY_TOKEN`, or
  `AGENTOS_SECURITY_GATEWAY_TOKEN`), which AgentOS and Factory in `auth` mode require before reading any identity header.
  Set the same value in `AGENTOS_SECURITY_GATEWAY_TOKEN` for AgentOS and `FACTORY_SECURITY_GATEWAY_TOKEN` for Factory
  (a random string of 32 characters or more). In `auth` mode AgentOS no longer creates users on their first request: an
  administrator adds them, unless `AGENTOS_SECURITY_AUTO_PROVISION_USERS=true`. `AGENTOS_SECURITY_ALLOWED_EMAIL_DOMAINS`
  restricts the accepted identities to the listed email domains (comma-separated).
- `--configDir <path>` - Custom path to the config directory (default: `~/.coday`)
- `--no-open` - Do not open the browser on start. `CODAY_NO_OPEN=1` does the same
- `--managed` - Run everything in one process, with a plain console (what the desktop apps use)
- `--skip-doctor` - Skip the preflight checks (see above). `CODAY_SKIP_DOCTOR=1` does the same

The full list of options and environment variables is in `apps/web/README.md`.

### Examples

```bash
# Custom port
npx --yes @whoz-oss/coday-web --port 3100

# Behind an authenticating reverse proxy
npx --yes @whoz-oss/coday-web --auth

# Custom config directory
npx --yes @whoz-oss/coday-web --configDir ~/.my-coday
```
