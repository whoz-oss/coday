# Management endpoints

How AgentOS serves its Spring Boot Actuator endpoints (base path `/management`), and how to expose more of them.

## What is served by default

| Endpoint | Exposed by default | Who may call it |
|---|---|---|
| `health`, `info` | yes | anyone: the launcher, the orchestrator and the service registry probe them without an identity |
| `metrics` | yes | a resolved user with `SUPER_ADMIN`; anyone else gets a 404 |
| `prometheus`, `scheduler`, `gitworkspaces`, `jolokia` | no (see below) | a super-admin once exposed; anyone else gets a 404 |

The web exposure is `health,info,metrics`. The JMX exposure (`management.endpoints.jmx.exposure.include`) does not change.

The Coday web server never forwards `/management` or `/actuator` paths: `/api/agentos/management/...` and
`/api/factory/actuator/...` answer 404 there. The launcher reaches the health endpoint directly on the loopback port of
AgentOS, which is unaffected.

## Exposing the extended endpoints

Set `agentos.management.extended-exposure` to `true` (environment variable `AGENTOS_MANAGEMENT_EXTENDED_EXPOSURE`) to
expose `prometheus`, `scheduler`, `gitworkspaces` and `jolokia` next to the default ones. It is read at startup, and only
the exact value `true` turns it on. It is meant for the deployment that is observed through Spring Boot Admin, which
needs `scheduler`, `gitworkspaces` and `jolokia`, or scraped with Prometheus:

```yaml
# application-<your-profile>.yml, or the matching environment variable
agentos:
  management:
    extended-exposure: true
```

The extended endpoints stay restricted to a super-admin on the main port. A client that cannot send an identity (a
scraper, for instance) should use the separate port below.

## A separate local port

The management endpoints can be served on their own port, apart from the API:

```yaml
management:
  server:
    port: 9124
    address: 127.0.0.1
```

or `MANAGEMENT_SERVER_PORT=9124` and `MANAGEMENT_SERVER_ADDRESS=127.0.0.1`. The API port then no longer serves them, and
the health probes of the launcher must follow the new port.

At startup AgentOS checks the address of a separate management port, like it does for `server.address`: outside
`agentos.security.mode=auth`, an address that is not a loopback one (including no address at all, which listens on every
interface) stops the startup. In `auth` mode the address is free.

## Plugin upload

`POST /api/plugins/upload` is off by default and answers 404. Set `agentos.plugins.upload-enabled=true` (environment variable
`AGENTOS_PLUGINS_UPLOAD_ENABLED`) to accept jars from a super-admin; otherwise install plugins in the plugins directory
(`agentos.plugins.dir`). Neither the Coday web client, the desktop apps nor the first-run wizard use this endpoint, so the
managed AgentOS does not set it. The `whoz` profile sets it to `false` explicitly.
