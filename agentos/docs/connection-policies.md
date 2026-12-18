# Platform connection policies

ConnectionPolicy is server-owned configuration, not a tenant CRUD entity or a prompt restriction. AuthSetting storage, DTOs, encrypted data and settings forms remain unchanged. Stable policy IDs live in server configuration; exact names and persistent UUIDs bind settings to policy IDs outside the overlay. This avoids a tenant-writable `policyId` that could be cleared or replaced. There is no policy-editing API.

## Configuration

```yaml
agentos:
  connections:
    mode: STRICT
    auth-setting-names:
      ACME_READ: [acme-read]
    # Optional UUID binding; use the base setting ID preserved by overlay resolution.
    auth-setting-ids:
      "00000000-0000-0000-0000-000000000001": [acme-read]
    policies:
      acme-read:
        allowed-auth-types: [OAUTH_REGISTERED]
        authorization-urls: ["https://auth.example.test/authorize"]
        token-urls: ["https://auth.example.test/token"]
        discovery-urls: []
        registration-urls: []
        allowed-scopes: [read]
        allowed-integration-types: [HTTP_API]
        resource-origins: ["https://api.example.test"]
        # Optional: the provider's domains. Any Auth Setting with an endpoint on one of them (or a subdomain)
        # is governed by this policy, in every mode.
        provider-domains: [example.test]
        # Optional: the services of a provider and the scopes each one needs. They are part of the allowed
        # scopes, so a scope is declared once; a plugin reads them through the connection capability.
        service-scopes:
          READ: [read]
        # Optional: a service reached through another protocol (an MCP server of the provider), by service name.
        # HTTPS with a path, on one of provider-domains. Given to the plugin only for the services offered.
        service-endpoints:
          READ: "https://mcp.example.test/mcp/v1"
```

Bind the existing AuthSetting `ACME_READ` to an integration with `authSettingName: ACME_READ`. Its OAuth endpoints and scopes must fit this policy. For API_KEY, BEARER_TOKEN or BASIC_AUTH, bind by name/UUID and allow the exact auth type; endpoint fields and scopes are irrelevant. Resource origins are HTTPS scheme/host/port tuples, not path grants. HTTP_API's own path/SSRF/redirect policy still applies independently.

All matching policy bindings intersect. An OAuth setting with **any** endpoint (authorization, token, discovery or MCP resource URL) whose host is one of a policy's `provider-domains`, or a subdomain of one, is classified into that policy too. The host is the one the HTTP client parses (userinfo, query and path removed, percent-encoding decoded, IDN converted to ASCII, lower-cased, final dot removed), matched exactly or on a label boundary: `accounts.example.test` matches `example.test`; `example.test.evil.io` and `evilexample.test` do not. An unparsable URL that names a provider domain is classified too. The setting is then judged against the policy's exact endpoints, even in compatibility mode. Two policies with equal or nested domains fail startup: one provider, one policy. Endpoints actually used are also checked: a setting outside a provider's policy is refused when a discovery document returns that provider's endpoints, or when a redirect of its token or discovery request leads to a provider domain (each hop is checked before its request is written). An OAuth setting using **any** configured authorization, token or discovery endpoint is also classified into that endpoint's policy. This follows renamed aliases and denies a setting that redirects just one endpoint. Explicit name/UUID bindings are required to prevent escape by replacing *all* endpoints between runs; strict mode denies unclassified settings. Names are exact and case-sensitive. UUID bindings refer to persisted base identities. Unknown IDs, empty bindings, malformed URLs and unknown configuration properties fail startup. Tenant JSON cannot add policy ceilings.

Authentication endpoints are exact normalized HTTPS URLs (host case and default port normalize). Path and query remain part of the match. No wildcards, suffix matching, userinfo, fragments, backslashes, dot segments or encoded path separators. Governed OAuth requests disable redirects and retries. Standard OIDC discovery checks the discovery URL before fetch and returned authorization/token URLs before use. Governed MCP dynamic discovery/registration is refused in this release; allowlist fields reserve the endpoint contract without claiming dynamic MCP support.

## Plugin declarations

A plugin may declare the services it calls and the scopes each one needs at minimum (`ToolPlugin.requiredServiceScopes()`): what its code requires, written where that code lives. It is a declaration, never a grant: the policy above stays the only place where a scope is allowed, so a plugin release cannot widen what a platform allows.

At startup `ConnectionPolicyPluginCheck` compares each policy with the loaded plugins of its `allowed-integration-types` that declare something:

| Finding | Effect |
|---|---|
| the policy lists a service no such plugin declares (a typo, a removed service) | startup fails |
| the policy does not allow a scope a declared service needs (it could never work) | startup fails |
| a declared service the policy does not offer | warning: it will never be available |
| the policy allows more scopes for a service than the plugin needs | warning: least privilege |

A plugin that is not deployed, or an older JAR that declares nothing, is not checked. The Google Workspace plugin declares `DRIVE`, `CALENDAR`, `GMAIL`, `GMAIL_DRAFTS`, `CALENDAR_WRITE` and `DRIVE_WRITE`.

## Effective overlays and lifecycle

The platform-owned binding never participates in tenant overlay merging. A governed lower layer freezes auth type and endpoint fields; overlays may only narrow scopes. Effective settings are validated again before credential use. Actual saved/new/refreshed OAuth scopes must be known, nonempty, within both requested scopes and every policy ceiling. Editing requested scopes does not downgrade an old broad grant: reconnect with narrow consent. Only a validated same-refresh-grant may preserve scope evidence when refresh **omits** scope; explicit blank/null fails. Credential user, base setting ID and credential type are checked.

ToolResolverService checks the runtime-resolved integration type before calling the credential factory or plugin initialization (`GovernedConnection`). A Google-only policy rejects HTTP_API, MCP_HTTP, MCP_STDIO and BASH using that connection, including integration aliases, effective overlays and `/api/tools/invoke`. Direct execution has no credential supplier today: a governed HTTP call refuses a missing credential rather than sending anonymously. Bound anonymous runs fail closed: an integration bound to an Auth Setting fails to load in a run without an identified user. Existing Google grant checks remain an additional provider-specific ceiling.

The guardrails have no permissive default. `ToolResolverService`, `OAuthFlowService`, `AuthSettingMergeStrategy`, `AuthSettingServiceImpl` and `IntegrationConfigServiceImpl` require the `ConnectionPolicyRegistry` (and the first two the `AuthSettingService`): a wiring that lacks one fails to start instead of running unguarded. A registry is always built from the server configuration; an empty one (nothing governed) has to be written.

## Refusals

A refusal is a `ConnectionPolicyDeniedException` (SDK, `io.whozoss.agentos.sdk.auth`). Callers recognise it by its type, never by the text of a message: any other exception, whatever its message, is not a policy decision. Its message is `CONNECTION_POLICY_DENIED: <reason>`, where the reason names the rule that refused (for instance `the destination is not a resource origin of the policy`, `the Auth Setting requests a scope the policy does not allow`, `the Auth Setting changed since the tools were resolved`). The reason is constant text written by the host: never a URL, a scope, a credential or a value of the configuration or the caller. A tool call refused this way answers with `errorType` `CONNECTION_POLICY_DENIED` and that message.

A configuration error fails startup with an `IllegalStateException` naming the policy and the rule, for instance `Invalid connection policy configuration (google-workspace): service endpoint 'DRIVE' must be on one of the provider domains`.

Tools capture a host-installed SDK ConnectionCapability, bound to namespace/user/setting/integration type. Besides the credential, it tells a plugin what the policy allows right now: `allowedServiceScopes()` (the policy's `service-scopes`, intersected across governing policies and narrowed to the services whose scopes the bound setting requests), `allowedResourceOrigins()` and `allowedServiceEndpoints()` (the `service-endpoints` identical in every governing policy, for the offered services). A plugin therefore keeps no provider scope or origin of its own, and a configuration change reaches it without a release. Both are read at each call, so withdrawing a service applies to tools already resolved. Caller execution contexts and tool arguments cannot replace that captured binding. HTTP_API uses the final request URL to obtain a validated credential and checks again after waiting for its transport permit. Governed HTTP credentials do not use RunAuth's cached auth header. Other plugins are trusted and must adopt the capability for per-request resource enforcement; integration usage denial still happens centrally. The Google plugin reads its scopes and its single origin from the capability and keeps its own object policy.

Native account connection retains the requested resolution namespace and initiating user through pending consent, token exchange and credential storage. A null-namespace base may therefore use a permitted user×namespace scope-narrowing overlay without losing its preserved base UUID binding. Requests genuinely lacking a resolution namespace intentionally use raw-row validation instead; the base row's namespace is never inferred as the effective resolution context. Changed effective data or base identity while consent is pending is refused before exchange; a change during exchange is refused before storage.

HTTP_API converts and validates the freshly retrieved credential again after acquiring the transport permit. Missing or blank OAuth access tokens, bearer tokens, either Basic field, and API keys return `AUTH_MISSING` locally, without dispatching a request, and release the permit. The final request uses the fresh material rather than cached headers.

Server policy configuration is an immutable startup snapshot: changing config requires restart and stopping old instances/runs. AuthSettings are re-read at active tool invocation and before OAuth side effects/storage; changing pinned endpoints or base identity invalidates active tools. OAuth checks effective data again after waiting for consent and before storing refresh/new credentials. These checks reduce races; they do not revoke an already-dispatched request atomically. Stop active runs for immediate administrative revocation.

## Audit

Every use of a governed connection and every change that opens or widens one is written to a dedicated `AUDIT` logger, by the host and in one place (`AuditLog`), so that every governed connector is covered and plugins carry no audit code. Its level is pinned to `INFO` in `application.yml` (`logging.level.AUDIT`), so lowering the root level does not silence it. One event is one log line, `AUDIT event=... outcome=... key=value ...`, and each field is also put in the logging context: with the `docker` profile the Logstash encoder writes them as JSON fields next to `caseId`, `namespaceId`, `agentName` and `userId`.

| Event | When | Fields (besides `event`, `outcome`) |
|---|---|---|
| `connection.tool.call` | a tool of a governed connection ran or was refused | `namespaceId`, `userId`, `caseId`, `agentName`, `integrationName`, `integrationType`, `toolName`, `authSettingName`, `authSettingId`, `policyId`, `objectIds` |
| `connection.config.create`, `.update`, `.delete` | an integration configuration of a type some policy allows (`allowed-integration-types`) is changed | `userId`, `namespaceId`, `integrationName`, `integrationType`, `authSettingName`, `objectIds` |
| `connection.authsetting.create`, `.update`, `.delete` | an Auth Setting that a policy governs (by name, ID or endpoints) is changed, or an update moves one out of its policy | `userId`, `namespaceId`, `authSettingName`, `authSettingId`, `policyId` |
| `connection.policy.loaded` | startup, once | `policyId`, `mode` |

`outcome` is `SUCCESS`, `DENIED` (a refused configuration change), `ERROR`, or the refusal code of the tool (`POLICY_DENIED`, `CONNECTION_POLICY_DENIED`, `AUTH_MISSING`...). `objectIds` holds only the arguments that name an object (`fileId`, `calendarId`, `eventId`, `messageId`: a key ending with `Id`). The host does not see the IDs of the objects a list returned, so those are not recorded.

**Never recorded:** what a tool returned, any free-text argument such as a search query, a token, a client secret, the parameters of an integration. Values are bounded and stripped of control characters, so a value chosen by a caller cannot forge a line.

**Tamper-proof is a deployment property, not a code property.** The service only writes the events to its standard output. To make them irrepudiable, ship them (Filebeat on the host) to a store that is append-only and that the people who administer AgentOS cannot edit or delete, and restrict who can reach it. Restricting who may change the connection policy files is part of the same requirement: the policy is server configuration, and `connection.policy.loaded` only records what a restart loaded.

The field list is a starting point: it follows the keys the platform already logs and is meant to be adjusted to the log specification of the security team (for instance, an endpoint identifier).

## Migration

The shipped default is `COMPATIBILITY` (`AGENTOS_CONNECTIONS_MODE`). Unbound legacy connections retain old behavior, **not** a governance guarantee. Configured endpoint policies still apply in compatibility mode. The shipped `google-workspace` endpoint policy limits registered Google OAuth to the Workspace scopes it declares in `service-scopes` (the read-only ones, plus `gmail.compose`, `calendar.events` and `drive.file` for the three opt-in write services of the Google plugin, offered only to an Auth Setting that requests them) and to GOOGLE_WORKSPACE usage, even through aliases; installations using generic broad Google OAuth must migrate or explicitly review/replace that policy. **Breaking change:** any Auth Setting with an endpoint on `google.com` or `googleapis.com` is governed by `google-workspace`, in every mode. A generic Google OAuth setting (an HTTP_API on Drive with a broad scope, a legacy `/o/oauth2/auth` endpoint, an `OAUTH_DISCOVERABLE` on Google) is refused from this release on, and so are its integrations. Inventory before deploying. Settings without a Google endpoint (an API key or a bearer token used against `googleapis.com`) are not affected.

1. Inventory settings, overlays and integration types without exporting secrets.
2. Add server-owned name and base-UUID bindings and exact endpoint/resource ceilings.
3. Reconnect broad or unknown grants; narrow overlay scopes and remove shadow consumers.
4. Exercise tools against intercepted synthetic transports, including direct invocation.
5. Set STRICT and restart all instances. Keep the config outside namespace/user filesystem configuration.

No database/schema or public DTO migration is needed. Deploy/rebuild SDK-dependent plugins together: the new ToolContext capability changes the compiled SDK contract, and a plugin that wants to report a policy refusal must throw (or let through) `ConnectionPolicyDeniedException` rather than an `IllegalStateException` with the `CONNECTION_POLICY_DENIED` prefix, which is no longer recognised.

## Trusted-runtime limits

This is a cooperative in-process authorization boundary, not a hostile-plugin sandbox or universal network firewall. It does not block anonymous independent token exchange, tokens copied into HTTP headers, proxy services, BASH curl, browser traffic or malicious plugins opening their own sockets. A token already leaked cannot be recalled by an endpoint allowlist. Compatibility permits wholly unclassified aliases. The future strong broker must retain secrets, bind each credential to destination/purpose, and exclusively own egress (including process/browser routes), with runtime isolation and network denial outside the broker. Do not describe this release as full exfiltration prevention.
