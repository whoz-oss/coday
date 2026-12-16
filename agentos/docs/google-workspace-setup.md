# Google Workspace: setup guide for administrators and security

The step-by-step setup of the `GOOGLE_WORKSPACE` integration, in the order it is done: Google Cloud console, Google
Admin console, AgentOS server, AgentOS configuration, verification. Each step says what to check and the error you see
when it is missing. The last parts answer the usual security questions and give the revocation and incident procedures.

The security model itself (what the plugin allows, refuses and audits, and its limits) is in
[google-workspace-governance.md](google-workspace-governance.md); the server policy in
[connection-policies.md](connection-policies.md). This guide does not repeat them.

Google renames and translates its menus often: the paths below are those of the English interface at the time of
writing. When a label does not match, look for the setting by its name in the search bar of the console.

## 0. Before you start

| Who | Needs | For |
|---|---|---|
| Google Cloud admin | Owner or Editor of a Google Cloud project of the organization | Part A |
| Google Workspace admin | Super administrator, or the Security and Services privileges | Part B |
| AgentOS operator | Access to the deployment (environment variables, `application.yml`, restart) | Part C |
| AgentOS platform or namespace admin | Rights to create Auth Settings and integrations | Part D |

Decide first, because the steps depend on it:

1. **Which services and which writes.** Read-only (Drive, Calendar, Gmail), and/or the opt-in writes (Gmail drafts,
   Calendar events, Drive uploads). Each write needs its own scope and, in practice, its own Auth Setting.
2. **Who connects.** Only accounts of the organization (consent screen **Internal**, simplest, no Google
   verification) or also outside accounts (**External**, verification needed for restricted scopes).
3. **Which users and agents.** A Google group or organizational unit of the AgentOS users is needed in Part B.
4. **Prompt-injection screening of MCP traffic** (Model Armor or your own solution): Google requires one, see A.6.
5. **Which LLM provider** receives the content read in Google, see Part F.

## A. Google Cloud console

Use one dedicated project for AgentOS: its OAuth client is the identity Google sees, and disabling it cuts every access
at once (Part G).

### A.1 Enable the APIs

**APIs & Services > Library**, enable:

| API | Service name | Needed by |
|---|---|---|
| Google Drive API | `drive.googleapis.com` | Drive uploads (always REST), Drive reads when Drive is on REST |
| Google Calendar API | `calendar-json.googleapis.com` | Calendar events (REST in the shipped policy) |
| Gmail API | `gmail.googleapis.com` | the account check of `gmailDrafts.connectedAccountDomains`, Gmail on REST |
| Drive MCP | `drivemcp.googleapis.com` | Drive reads (MCP in the shipped policy) |
| Calendar MCP | `calendarmcp.googleapis.com` | Calendar reads (MCP) |
| Gmail MCP | `gmailmcp.googleapis.com` | Gmail reads and drafts (MCP) |

Enable all six even if some service is not used yet: the shipped policy can move a service between REST and MCP
without a release (`service-endpoints`), and a disabled API only shows up when a call fails.

- **Missing:** the tool answers `UPSTREAM_ERROR (HTTP 403)`.

### A.2 Consent screen (Google Auth Platform > Branding and Audience)

- **Audience:** **Internal** if only accounts of the organization connect. No Google verification, no token expiry
  issue. **External** otherwise: see A.4.
- **Branding:** application name (for example "AgentOS"), support email, authorized domain of the AgentOS URL.

### A.3 Data access (scopes)

**Google Auth Platform > Data access > Add or remove scopes**, add only the scopes of the services you decided on:

| Scope | AgentOS service | Google class |
|---|---|---|
| `https://www.googleapis.com/auth/drive.readonly` | `DRIVE` | restricted |
| `https://www.googleapis.com/auth/calendar.readonly` | `CALENDAR` | sensitive |
| `https://www.googleapis.com/auth/gmail.readonly` | `GMAIL` | restricted |
| `https://www.googleapis.com/auth/gmail.compose` | `GMAIL_DRAFTS` | restricted |
| `https://www.googleapis.com/auth/calendar.events` | `CALENDAR_WRITE` | sensitive |
| `https://www.googleapis.com/auth/drive.file` | `DRIVE_WRITE` | non-sensitive |

These are the only scopes the shipped AgentOS policy allows: a broader one (`drive`, `gmail.modify`, `mail.google.com`)
is refused by AgentOS even if Google grants it.

### A.4 External audience only

- Submit the restricted and sensitive scopes for verification. Restricted scopes may require a security assessment
  by Google; plan for it.
- Until verified, do not keep the **Testing** publishing status in use: its refresh tokens expire after 7 days and users
  must reconnect every week.
- Alternative for accounts of your domain only: mark the client as trusted in the Admin console (B.1). It removes the
  verification need for those accounts, not for outside ones.

### A.5 OAuth client

**Google Auth Platform > Clients > Create client**:

1. Application type: **Web application**.
2. **Authorized redirect URI:** exactly the value of `AGENTOS_OAUTH_REDIRECT_URI` of the AgentOS deployment (the OAuth
   callback page of the AgentOS frontend, for example `https://agentos.example.com/oauth/callback`). Same scheme, host,
   port and path, no trailing slash difference.
3. Tick **Use this client for an AI-powered agent**. It is what lets the MCP servers accept the tokens.
4. Copy the **client ID** and **client secret**: they go into the AgentOS Auth Setting (D.1), nowhere else. Store the
   secret in your vault; never in an integration parameter, a ticket or a chat.

- **Redirect URI wrong:** Google shows `redirect_uri_mismatch` on the consent page.
- **AI-powered agent box not ticked:** MCP calls fail with `UPSTREAM_ERROR (HTTP 401)` while REST calls work. After
  ticking it, every user must reconnect in AgentOS (D.4) so the token is issued anew.

### A.6 Prompt-injection screening (Model Armor)

Google requires MCP traffic of Workspace to be screened against prompt injection, with Model Armor or a documented
solution of your own. The plugin does not do it: it is a deployment decision, to take and to document before production.
If you choose Model Armor, enable the Model Armor API in the same project and configure it following the current Google
documentation for Workspace MCP servers. Record the decision and its owner in Part F.

## B. Google Admin console

### B.1 Trust the AgentOS client, block the others

**Security > Access and data control > API controls > App access control > Manage third-party app access**:

1. **Configure new app**, search by the **client ID** of A.5, select it.
2. Scope: the organizational unit or group of the AgentOS users (or the whole organization).
3. Access: **Trusted**.

Then, recommended: under **Settings** of API controls, block access to unconfigured third-party apps for the same users
(or at least for Google services holding sensitive data). This is what closes the "OAuth relay" gap described in
[Bypass limits](google-workspace-governance.md#bypass-limits): another application, even one copying the AgentOS
authorization URL, cannot obtain Google tokens for your users.

- **Not trusted, External audience, unverified:** users see an "unverified app" warning, or the consent is blocked by
  an admin policy.

### B.2 User review for external agents

**Agents > Agent access management > Settings > View settings > User review for external agents**. Google sorts the
actions of external agents (AgentOS, but also Claude, Gemini CLI... connected by your users) into four categories:

| Category | Covers | Recommended | Why |
|---|---|---|---|
| Internal data access | reading data of the organization | **Allow** (default) | the AgentOS reads need it |
| External data access | reading data owned or shared by outside accounts | **Require user approval** | MCP lists leave that data out, a direct read gets `APPROVAL_REQUIRED` |
| Internal collaboration | creating, changing or sharing inside the organization | **Require user approval** (default) | Calendar events go through REST in the shipped policy: this setting does not apply to them |
| External collaboration | creating or sharing with outside accounts | **Require user approval** | a second barrier behind the domain allowlist of the plugin |

**Scope:** each line applies to an organizational unit or a configuration group. Change a line for a group of the
AgentOS users only, never for the root unit: the root setting applies to every external agent of every user.

If one day Calendar events move to MCP (`CALENDAR_WRITE` in `service-endpoints`), **Internal collaboration** must be set
to **Allow** for that group, otherwise every creation is refused `APPROVAL_REQUIRED` (MCP `-32021`).

### B.3 Groups and sharing

- **Groups:** an address of a group of an allowed attendee domain passes the plugin, and Google invites every member,
  external members included. Review who may add outside members to groups (**Apps > Google Workspace > Groups for
  Business > Sharing settings**).
- **Drive sharing:** the plugin never shares a file, but a file it uploads inherits the sharing of its folder or shared
  drive. Review the sharing settings of the writable shared drives.

## C. AgentOS server (operator)

### C.1 Environment

| Variable | Value | Missing or wrong |
|---|---|---|
| `AGENTOS_ENCRYPTION_KEY` | random, at least 32 characters (`openssl rand -base64 32`) | **default is `NONE`: tokens and client secrets are stored in plain text** |
| `AGENTOS_ENCRYPTION_SALT` | random hex, at least 16 characters (`openssl rand -hex 16`) | same |
| `AGENTOS_OAUTH_REDIRECT_URI` | the redirect URI of A.5 | interactive OAuth disabled: users cannot connect |
| `AGENTOS_CONNECTIONS_MODE` | `STRICT` in production | `COMPATIBILITY` (default) keeps unbound legacy settings working |

Keep the encryption key and salt in your secret store, and back them up: losing them makes every stored token and
client secret unreadable (users reconnect, Auth Settings are re-entered). Changing them has the same effect.

### C.2 Policy

The `google-workspace` policy of `application.yml` (`agentos.connections.policies.google-workspace`) is the ceiling:
scopes per service, the REST origin, the MCP endpoints. Review it once; change it only by configuration review, since
it is the security boundary. Remove a service from `service-scopes` to make it impossible on this platform.

### C.3 Deployment and audit

- Deploy together the service JAR and the `agentos-http-plugin` and `agentos-google-workspace-plugin` JARs
  (`./gradlew -p agentos deployPlugins`), then restart.
- At startup, check the log for `AUDIT event=connection.policy.loaded` and for no error of `ConnectionPolicyPluginCheck`.
- Ship the `AUDIT` logger (standard output) to an append-only store the AgentOS administrators cannot edit
  ([Audit](connection-policies.md#audit)).

## D. AgentOS configuration (platform or namespace admin)

### D.1 Auth Settings

Create them at platform or namespace scope, type **OAuth registered** (`OAUTH_REGISTERED`):

| Field | Value |
|---|---|
| Authorization URL | `https://accounts.google.com/o/oauth2/v2/auth` (exactly) |
| Token URL | `https://oauth2.googleapis.com/token` (exactly) |
| Client ID / secret | those of A.5 |
| Scopes | space-separated, only those of the services this setting serves |

One Auth Setting per level of risk, never one for everything:

| Example name | Scopes | Used by |
|---|---|---|
| `GOOGLE_READ_ONLY` | `drive.readonly calendar.readonly gmail.readonly` (or fewer) | the read-only integration |
| `GOOGLE_COMPOSE` | `gmail.compose` and/or `calendar.events` | the write integration |
| `GOOGLE_DRIVE_RW` | `drive.readonly drive.file` | the Drive upload integration |

A service is offered only when the bound setting requests all of its scopes, so a read-only setting can never receive
a write service.

- **Other URL or scope:** the setting is refused (`CONNECTION_POLICY_DENIED`, followed by the rule that refused, such as
  `the Auth Setting requests a scope the policy does not allow`).

### D.2 Integrations

Create them at platform or namespace-shared scope (never user scope: refused by default), type `GOOGLE_WORKSPACE`,
`autoGrant: false`, bound to the matching Auth Setting. Examples:
[Configuration example](google-workspace-governance.md#configuration-example-synthetic-ids-only). Tick only the
services needed, list the exact shared drive, calendar and label IDs, set `allowedAttendeeDomains` and, in production,
`connectedAccountDomains` of the write sections to your domains.

- **Invalid configuration:** saving is refused with the field and the rule (HTTP 422).
- **Enabled service not offered by the Auth Setting:** the integration fails to load, `SERVICE_UNAVAILABLE`.

### D.3 Agents

An agent given a write integration (`GOOGLE_COMPOSE`, `GOOGLE_DRIVE_RW`) must have no HTTP_API, MCP, BASH, GIT or other
network integration: the write scopes are wider than the tools (`gmail.compose` can send at Google's side). Give each
agent only the tools it needs, in its integration allowlist.

### D.4 Users connect

Each user connects their own Google account on the first use (consent page of Google, then back to AgentOS). Tokens
are per user and per Auth Setting. A user who must reconnect (client changed, scope changed): **Reset my connection** on
the Auth Setting, then use a tool again.

## E. Verification

Run these with a test account of the organization, in order. Each line gives the expected result.

| # | Action | Expected |
|---|---|---|
| 1 | `drive_list` on an allowed shared drive | the files of that drive only |
| 2 | `drive_metadata` of a file of a blocked or unlisted drive | `POLICY_DENIED` |
| 3 | `drive_read` of a Google Doc, then of a PDF (with `downloadDirectory`) | Markdown inline, then a `savedTo` path |
| 4 | `calendar_events` on `primary`, one week | the events, without attendees |
| 5 | `gmail_search`, then `gmail_read` of one message | headers, then the text |
| 6 | `gmail_draft_create` to a colleague | `sent: false`, the draft is in Gmail, not sent |
| 7 | `calendar_event_create` with an attendee of an allowed domain | the event, invitation sent |
| 8 | `calendar_event_create` with an outside attendee | `POLICY_DENIED`, nothing created |
| 9 | `drive_upload` to a writable drive, then `drive_update` of it | `fileId`, then `updated: true` |
| 10 | `drive_update` of a file written by a person | `POLICY_DENIED` |
| 11 | the AgentOS log | one `AUDIT event=connection.tool.call` per call, with `createdId` for the writes |

Common errors and their cause:

| Error | Cause | Fix |
|---|---|---|
| `redirect_uri_mismatch` (Google page) | redirect URI of A.5 differs from `AGENTOS_OAUTH_REDIRECT_URI` | A.5 |
| `UPSTREAM_ERROR (HTTP 401)` on reads | client not marked for AI-powered agents, or token issued before | A.5, then reconnect |
| `UPSTREAM_ERROR (HTTP 403)` | API not enabled, or scope missing at Google | A.1, A.3 |
| `... insufficient_scope, needs ...` | the token lacks the scope Google names | Auth Setting scopes (D.1), reconnect |
| `APPROVAL_REQUIRED` | Google asks a person to approve (B.2) | B.2, or keep the service on REST |
| `SERVICE_UNAVAILABLE` at load | the Auth Setting does not request the scopes of an enabled service | D.1 |
| `POLICY_MISSING` at load | no governed Auth Setting bound, or policy without origin | D.1, C.2 |
| `AUTH_MISSING` | not connected, or the saved grant is broader than allowed | D.4, reconnect with the narrow scopes |

## F. Security questions

The answers known from the code, and what each organization must fill in (marked **To complete**).

| Question | Answer |
|---|---|
| What can the agent do in Google? | Only the 12 curated tools, under the configuration of the integration: see [Tool catalog](google-workspace-governance.md#tool-catalog). No send, delete, move, share. |
| What can a stolen token do? | Everything its scopes allow at Google, outside the plugin: hence least-privilege Auth Settings, no other network tool for the agent, B.1 and the revocation of Part G. |
| Where are the tokens and the client secret? | In the AgentOS database (Neo4j), per user and Auth Setting, encrypted with AES-256-GCM when `AGENTOS_ENCRYPTION_KEY`/`SALT` are set (C.1). Never in integration parameters, never sent to the model, never in the logs. |
| Who holds the encryption key? | **To complete:** the secret store and the people with access to it. |
| Where does the content read in Google go? | Into the conversation, hence to the **LLM provider** of the agent, and into the case files when saved (`google-drive/` of the case exchange). **To complete:** provider, region, retention and training terms of the contract. |
| Who can read a case? | Its members (and namespace admins per the case listing setting). Content saved to the case exchange stays in the case, never in the namespace files. |
| What is logged? | AgentOS: one `AUDIT` line per call, IDs only, never content or query text ([Audit](connection-policies.md#audit)). Google: see below. |
| Is the audit tamper-proof? | Only once shipped to an append-only store outside the reach of the AgentOS admins (C.3). **To complete:** the store and its retention. |
| Prompt injection? | The policy limits what an injected instruction can do (no send, no share, allowlisted attendees). Screening of MCP traffic: **To complete** (A.6). |
| Who may change the rules? | The policy: whoever deploys the server configuration. The integrations and Auth Settings: platform and namespace admins. **To complete:** the list of these people and the review process for a change. |
| Residual risks accepted | [Bypass limits](google-workspace-governance.md#bypass-limits) and [Trusted-runtime limits](connection-policies.md#trusted-runtime-limits). **To complete:** sign-off. |

**Google logs** (Admin console, **Reporting > Audit and investigation**; availability depends on the Workspace
edition): **OAuth log events** (grants and token use, by client ID of A.5), **Drive log events**, **Calendar log events**,
**Gmail log events**. Cross them with the AgentOS `AUDIT` lines by user, time and object ID.

## G. Revocation and incident

Resetting a connection in AgentOS deletes the stored tokens but **does not revoke them at Google**. To cut an access:

| Situation | Action | Effect |
|---|---|---|
| One user leaves the perimeter | remove them from the AgentOS namespace; at Google, revoke AgentOS for that user (Admin console: the user > Security > Connected applications, or the user at myaccount.google.com/permissions); then **Reset my connection** if they stay in AgentOS | their tokens stop working |
| One integration must stop | disable or delete the integration in AgentOS; stop the running cases | no new call; a run already resolved may finish its turn |
| A write must stop at once | remove the scope from the Auth Setting and from `service-scopes` (restart), or tick the service off | the service is no longer offered, even to resolved tools (checked on every call) |
| Token or client secret leaked | in the Cloud console, **delete the OAuth client** (or reset its secret); create a new one, update the Auth Settings, users reconnect | every token of every user stops working at Google |
| Suspicious agent activity | stop the cases; read the AgentOS `AUDIT` lines and the Google logs (Part F); block the client in B.1 (**Blocked**) while investigating | no Google access through AgentOS for the targeted users |

Keep the client ID, the project and the list of the people allowed to perform these actions in the incident runbook of
the organization.
