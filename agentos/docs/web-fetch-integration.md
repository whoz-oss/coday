# Web fetch integration (`WEB_FETCH`)

The `WEB_FETCH` integration type gives an agent a native tool that fetches a public web page and returns it as
markdown. It lives in `agentos-http-plugin`, next to `HTTP_API`, and shares its outbound URL policy
([Outbound URL policy](http-api-integration.md#outbound-url-policy)).

The shipped `integrations/FETCH.yaml` is a `WEB_FETCH` integration named `FETCH`, so the tool keeps the name
`FETCH__fetch` and the contract of the tool it replaces: agents that name `FETCH` in their `integrations` need no change.

## The tool

`<INTEGRATION>__fetch(url, max_length?, start_index?, raw?)`

| Argument | Default | Meaning |
|---|---|---|
| `url` | required | Absolute URL. |
| `max_length` | `5000` | Characters returned, 1 to 999999. |
| `start_index` | `0` | First character returned, to read a long page in chunks. |
| `raw` | `false` | Return the body as is instead of markdown. |

An HTML page is cleaned of scripts, styles, frames and the like and converted to markdown. Any other accepted text
(plain text, JSON, XML) is returned as is, with a line saying it was not simplified. When the page is longer than
`max_length` the answer ends with a hint naming the `start_index` to continue from. A page is fetched with a GET and no
JavaScript is run. The result always starts with `Contents of <url>:`, the URL without its query string and fragment.

An argument the tool does not declare is refused with `INVALID_INPUT`, so that a misspelled name reaches the model.

## What a fetch may reach

Every URL, the first one and each redirect target, goes through the same checks, before any connection:

- `https` only, no userinfo, a valid port;
- no internal host name (`localhost`, `*.localhost`, `*.local`, `*.internal` which covers the cloud metadata name, the
  bare `metadata`), refused without any lookup;
- no address of a restricted range, whether written as a literal or resolved: loopback, private, link-local,
  carrier-grade NAT, multicast, broadcast, reserved, documentation and benchmarking ranges, every IPv6 address outside
  `2000::/3`, Teredo, and the IPv4 address carried by an IPv4-mapped, NAT64 or 6to4 address;
- the allowed domains, when they restrict (below).

Names are resolved by the plugin's own resolver, which keeps only the addresses the policy allows and is asked again for
every request: the client keeps no idle connection, so a name whose answer changes between two requests, a redirect
back to the same name included, is checked again each time.

Redirects (`301`, `302`, `303`, `307`, `308`) are followed by hand, at most `maxRedirects`. A redirect from `https` to
`http` is refused. No header is carried from one request to the next: the only headers sent are `User-Agent` and
`Accept`, and no credential ever is.

## Limits

- The body is streamed and cut at `maxResponseBytes`; the rest is not downloaded, and the answer says so.
- Only `text/*`, HTML, JSON, XML (and the `+json` / `+xml` suffixes) are read; an answer without a content type is read
  as text. Images, PDFs, archives and the like are refused with `CONTENT_TYPE_REFUSED` before their body is read.
- A connect timeout, a read timeout (longest wait between two reads) and a total budget for the whole fetch, redirects
  included.

## Configuration (`parameters`)

Every key is optional; an empty configuration is valid.

| Key | Default | Meaning |
|---|---|---|
| `allowedDomains` | `[]` | Exact hosts (`docs.example.com`) or `*.` wildcards (`*.example.com`, which matches the hosts below it but not `example.com` itself: list both to allow both). When not empty, only matching hosts are reachable, redirects included. Empty allows any public host. |
| `maxRedirects` | `5` | 0 to 10. |
| `maxResponseBytes` | `5242880` | 1024 to 52428800. |
| `timeoutSeconds` | `30` | Whole fetch, 1 to 300. |
| `connectTimeoutSeconds` | `10` | 1 to 120. |
| `readTimeoutSeconds` | `15` | 1 to 120. |

A key the type does not declare is refused and the integration exposes no tool; the reason is shown in the namespace
description. `WEB_FETCH` is in `agentos.integrations.user-scope-denied-types`: it is created at platform or namespace
scope only, so that a user overlay cannot clear the allowed domains of a shared integration.

## Platform settings

Read once, when the plugin starts, from a JVM system property or, failing that, the environment variable (the plugin has
no access to `application.yml`):

| Property | Environment variable | Default | Meaning |
|---|---|---|---|
| `agentos.web-fetch.allowed-domains` | `AGENTOS_WEB_FETCH_ALLOWED_DOMAINS` | empty | Ceiling over every `WEB_FETCH` integration: comma, semicolon or space separated patterns, same syntax as `allowedDomains`. When set, a host must match it **and** the list of the integration. An entry that cannot be read denies every host, never the opposite. |
| `agentos.web-fetch.allow-plain-http` | `AGENTOS_WEB_FETCH_ALLOW_PLAIN_HTTP` | `false` | Accepts `http` URLs. A redirect from `https` to `http` stays refused. |
| `agentos.web-fetch.allow-private-addresses` | `AGENTOS_WEB_FETCH_ALLOW_PRIVATE_ADDRESSES` | `false` | Lets a fetch reach private and local addresses and internal names. For local development only. |

Only an explicit `true` turns a flag on. `AGENTOS_HTTP_API_DISALLOW_UNSECURE`, which governs `HTTP_API` only, has no
effect on `WEB_FETCH`.

## Errors

`errorType` of a failed call: `INVALID_INPUT`, `URL_POLICY_REJECTED` (URL, redirect target or resolved address refused,
or too many redirects), `DOMAIN_NOT_ALLOWED`, `REDIRECT_REFUSED` (https to http, no target), `CONTENT_TYPE_REFUSED`,
`HTTP_CLIENT_ERROR`, `HTTP_SERVER_ERROR`, `RATE_LIMITED`, `TIMEOUT`, `TRANSPORT_ERROR`. A message is fixed text or a host
name: it never echoes a URL with its query string, a response body or an exception message.

## Logs

One line per call: the integration, the host, the status or the error type, the duration and the size. Never a URL, a
query string, a header or a body.

## Running the former Python server instead

The `FETCH` integration used to run the `mcp-server-fetch` Python server through `MCP_STDIO`. It can still be used, as
an integration with another name, for a deployment that prefers it; its networking is its own and AgentOS does not
wrap it. Pin the version, so that a new release never changes what runs:

```yaml
name: "FETCH_PYTHON"
integrationType: "MCP_STDIO"
parameters:
  command: "uvx"
  args:
    - "mcp-server-fetch==2026.12.25"
    - "--ignore-robots-txt"
  timeoutSeconds: 30
  toolCallTimeoutSeconds: 60
  idleTimeoutMinutes: 10
```

The agents then name `FETCH_PYTHON` instead of `FETCH`. That release requires the MCP Python SDK 2.x, which `uvx`
resolves by itself; an older release of the server needs `--with "mcp<2"` in front of it.
